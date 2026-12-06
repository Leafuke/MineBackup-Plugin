package com.leafuke.minebackup.plugin.interop;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static com.leafuke.minebackup.plugin.interop.InteropClient.Selection.*;
import static com.leafuke.minebackup.plugin.interop.InteropWire.*;
import static org.junit.jupiter.api.Assertions.*;

class InteropClientTest {
    @TempDir Path root;
    private final UUID primary = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final UUID stale = UUID.randomUUID();
    private final UUID domain = UUID.randomUUID();
    private final UUID otherDomain = UUID.randomUUID();
    private final UUID handoff = UUID.randomUUID();
    private final AtomicInteger binds = new AtomicInteger();
    private final AtomicInteger reads = new AtomicInteger();
    private volatile boolean primaryOnline = true;
    private volatile boolean secondOnline;
    private volatile boolean timedOut;
    private volatile boolean duplicate;
    private volatile boolean validProof = true;
    private volatile boolean leaveTimeout;
    private InteropClient client;
    private Path world;

    @BeforeEach
    void setup() throws Exception {
        world = Files.createDirectory(root.resolve("world"));
        endpoint(primary, domain);
        endpoint(stale, domain);
        endpoint(second, otherDomain);
        client = new InteropClient(root.resolve("endpoints"), root.resolve("state"), this::exchange,
                (endpoint, session, messages, disconnected) -> new InteropClient.Subscription() {
                    public boolean connected() { return true; }
                    public void close() {}
                }, null);
    }

    private void endpoint(UUID instance, UUID owner) throws Exception {
        InteropFiles.writeObject(root.resolve("endpoints").resolve(instance + ".json"),
                object("format", 1, "protocolMajor", 3, "product", "folderrewind",
                        "instanceId", instance, "domainId", owner, "label", "FolderRewind"));
    }

    private JsonObject exchange(UUID instance, String type, JsonObject request, int timeout) throws Exception {
        if (instance.equals(stale) && timedOut) throw new TimeoutException();
        if (type.equals("leave") && leaveTimeout) throw new TimeoutException();
        if (instance.equals(stale) && !duplicate || instance.equals(primary) && !primaryOnline
                || instance.equals(second) && !secondOnline) throw new Rejection("backend_offline");
        UUID owner = instance.equals(second) ? otherDomain : domain;
        return switch (type) {
            case "hello" -> object("product", "folderrewind", "domainId", owner, "protocolMajor", 3,
                    "minecraftInterop", "ready", "capabilities", new JsonArray());
            case "match" -> {
                var targets = new JsonArray();
                targets.add(object("targetRef", "project", "scope", "world", "label", "World"));
                yield object("targets", targets);
            }
            case "bind" -> {
                binds.incrementAndGet();
                assertEquals("project", string(request, "targetRef"));
                var reply = object("bindingId", UUID.randomUUID(), "targetRef", "project");
                if (request.has("handoffId")) {
                    assertEquals(primary, instance);
                    assertEquals(handoff, uuid(request, "handoffId"));
                    reply.addProperty("handoffId", (validProof ? handoff : UUID.randomUUID()).toString());
                }
                yield reply;
            }
            case "sync" -> object("operations", new JsonArray());
            case "leave" -> object();
            case "get" -> {
                reads.incrementAndGet();
                yield object("operationId", uuid(request, "operationId"), "kind", "cloudUpload",
                        "targetRef", "project", "rev", 1, "state", "running");
            }
            default -> throw new AssertionError("Unexpected request: " + type);
        };
    }

    private InteropClient.Status refresh() throws Exception {
        return client.refresh().get(5, TimeUnit.SECONDS);
    }

    private String fix(UUID owner) throws Exception {
        return client.choose(client.world(), FIX, "folderrewind/" + owner + "/project", "world", () -> true)
                .get(5, TimeUnit.SECONDS).code();
    }

    @AfterEach
    void close() {
        client.close();
    }

    @Test
    void uniqueMatchIsTemporaryAndTwoLiveMatchesRequireSelection() throws Exception {
        client.enter(world, true);
        assertEquals("connected", refresh().code());
        assertEquals(primary, client.binding().endpoint().instance());
        assertFalse(client.preference().fixed());
        secondOnline = true;
        var status = refresh();
        assertEquals("target_selection_required", status.code());
        assertEquals(2, status.choices().size());
        assertNull(client.binding());
        assertEquals("connected", fix(domain));
        assertTrue(client.preference().fixed());
        assertEquals("permission_denied", client.choose(client.world(), ASK, "", () -> false).get().code());
        assertTrue(client.preference().fixed());
        assertEquals("target_selection_required", client.choose(client.world(), ASK, "", () -> true).get().code());
        assertFalse(client.preference().fixed());
        secondOnline = false;
        assertEquals("connected", refresh().code());
        assertFalse(client.preference().fixed());
    }

    @Test
    void offlinePinCannotFallBackButCanBeReplacedOrCleared() throws Exception {
        client.enter(world, true);
        refresh();
        assertEquals("connected", fix(domain));
        primaryOnline = false;
        assertEquals("preferred_unavailable", refresh().code());
        secondOnline = true;
        assertEquals("preferred_unavailable", refresh().code());
        assertNull(client.binding());
        assertEquals("connected", fix(otherDomain));
        assertEquals(second, client.binding().endpoint().instance());
        client.enter(world, true);
        assertEquals("connected", refresh().code());
        assertTrue(client.preference().fixed());
        assertEquals("connected", client.choose(client.world(), ASK, "", () -> true).get().code());
        assertFalse(client.preference().fixed());
    }

    @Test
    void unresolvedLeaveAndBusyOperationsPreventSwitching() throws Exception {
        client.enter(world, true);
        refresh();
        secondOnline = true;
        client.checkOperationBusy(() -> true);
        assertEquals("busy", fix(otherDomain));
        client.checkOperationBusy(() -> false);
        leaveTimeout = true;
        assertEquals("release_unconfirmed", fix(otherDomain));
        assertNull(client.binding());
        assertEquals(1, binds.get());
        leaveTimeout = false;
        assertEquals("connected", fix(otherDomain));
    }

    @Test
    void timeoutAndDuplicateDomainCannotBeTreatedAsOffline() throws Exception {
        timedOut = true;
        client.enter(world, true);
        assertEquals("response_timeout", refresh().code());
        assertEquals("response_timeout", fix(domain));
        timedOut = false;
        duplicate = true;
        assertEquals("duplicate_domain", refresh().code());
        assertNull(client.binding());
        assertEquals(0, binds.get());
    }

    @Test
    void malformedRecordsBlockAutomaticAndManualSelectionUntilVerified() throws Exception {
        var damaged = root.resolve("endpoints/invalid.json");
        Files.writeString(damaged, "{}");
        client.enter(world, true);
        assertEquals("unverified", refresh().code());
        assertEquals("unverified", fix(domain));
        assertEquals(0, binds.get());
        Files.delete(damaged);
        assertEquals("connected", refresh().code());
    }

    @Test
    void cloudLookupRequiresOneVerifiedLiveOwner() throws Exception {
        var operation = UUID.randomUUID();
        assertEquals(operation, client.observe(domain, operation).get().operation());
        duplicate = true;
        var failure = assertThrows(ExecutionException.class, () -> client.observe(domain, operation).get());
        assertEquals("duplicate_domain", ((Rejection) failure.getCause()).code());
        assertEquals(1, reads.get());
    }

    @Test
    void restartBindsOnlyWithTheOriginalProofEvenWithStaleDescriptors() throws Exception {
        Path dir = root.resolve("restart/v3/test");
        InteropFiles.writeObject(dir.resolve("handoff.json"), object("handoffId", handoff,
                "world", world.toString(), "product", "folderrewind", "domainId", domain, "targetRef", "project"));
        for (String file : new String[]{"launch.json", "committed.json"}) {
            InteropFiles.writeObject(dir.resolve(file), object("handoffId", handoff));
        }
        validProof = false;
        secondOnline = true;
        client.enter(world, true);
        assertEquals("recovery_required", refresh().code());
        assertFalse(Files.exists(dir.resolve("bound.json")));
        assertNull(client.binding());
        validProof = true;
        refresh();
        assertEquals(handoff, uuid(InteropFiles.readObject(dir.resolve("bound.json")), "handoffId"));
        assertEquals("target_selection_required", refresh().code());
        assertNull(client.binding());
        secondOnline = false;
        assertEquals("connected", refresh().code());
        assertEquals(primary, client.binding().endpoint().instance());
    }
}
