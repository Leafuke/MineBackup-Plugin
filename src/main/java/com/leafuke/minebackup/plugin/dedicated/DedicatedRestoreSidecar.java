package com.leafuke.minebackup.plugin.dedicated;

import com.google.gson.JsonObject;
import com.leafuke.minebackup.plugin.interop.InteropFiles;
import com.leafuke.minebackup.plugin.interop.InteropSnapshot;
import com.leafuke.minebackup.plugin.interop.InteropWire.Rejection;
import com.leafuke.minebackup.plugin.interop.WorldAdmission;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.leafuke.minebackup.plugin.interop.InteropWire.call;
import static com.leafuke.minebackup.plugin.interop.InteropWire.integer;
import static com.leafuke.minebackup.plugin.interop.InteropWire.object;
import static com.leafuke.minebackup.plugin.interop.InteropWire.string;
import static com.leafuke.minebackup.plugin.interop.InteropWire.uuid;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Owns a single v3 handoff in a plain JVM after the server has exited. */
public final class DedicatedRestoreSidecar {
    private static final int QUERY_TIMEOUT_MS = 2_000;
    private static final Set<String> KNOWN_DISK = Set.of("untouched", "committed", "rolledBack");

    private DedicatedRestoreSidecar() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected a v3 handoff directory");
        Path directory = Path.of(args[0]).toAbsolutePath().normalize();
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return;
        try (var channel = FileChannel.open(directory.resolve("sidecar.lock"),
                     StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS);
                var owner = channel.tryLock()) {
            if (owner == null) return;
            // A child is started once, in a unique directory. Never replay a previously accepted handoff.
            if (Files.exists(directory.resolve("ready.json"), NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve("launch.json"), NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve("result.json"), NOFOLLOW_LINKS)) return;
            var handoff = HandoffRecord.read(directory);
            if (handoff.markerExists(directory, "aborted.json")) return;
            try {
                run(directory, handoff);
            } catch (Exception failure) {
                try {
                    if (!Files.exists(directory.resolve("result.json"), NOFOLLOW_LINKS)) {
                        handoff.writeResult(directory, "unconfirmed", message(failure));
                    }
                } finally {
                    if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static void run(Path directory, HandoffRecord handoff) throws Exception {
        long operationDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(handoff.operationTimeout());
        UUID instance = handoff.instance();
        confirmEndpoint(handoff, instance);
        long queriedAt = System.nanoTime();
        var initial = get(handoff, instance);
        var snapshot = verifiedSnapshot(handoff, initial);
        var step = snapshot.step();
        if (step == null || !step.id().equals(handoff.step()) || !step.kind().equals("saveAndExit")
                || !string(initial.getAsJsonObject("step"), "status").equals("claimed")) {
            throw new IOException("The original save-and-exit step is no longer claimed");
        }
        long stepBudget = integer(initial.getAsJsonObject("step"), "remainingMs", 1, Integer.MAX_VALUE);
        long releaseStepDeadline = queriedAt + TimeUnit.MILLISECONDS.toNanos(stepBudget);
        if (expired(releaseStepDeadline) || handoff.parentExited()) {
            throw new IOException("The save-and-exit handoff expired before ready");
        }
        handoff.writeMarker(directory, "ready.json");
        awaitRelease(directory, handoff, releaseStepDeadline);
        verifyCommitted(directory, handoff);
        if (expired(releaseStepDeadline) || expired(operationDeadline)) {
            throw new IOException("World release was not proved before the claimed step expired");
        }
        try {
            exchange(instance, "step", stepRequest(handoff, handoff.step(), "ack", "released"),
                    budget(releaseStepDeadline));
        } catch (Rejection refusal) {
            if (!Set.of("step_expired", "step_conflict", "backend_offline", "result_unknown")
                    .contains(refusal.code())) throw refusal;
        } catch (IOException | TimeoutException lost) {
            // The receipt may have been lost after the backend accepted it. Read the exact operation
            // and require an independently validated open grant rather than sending another release.
        }
        awaitOpen(directory, handoff, operationDeadline);
    }

    private static void awaitRelease(Path directory, HandoffRecord handoff, long stepDeadline) throws Exception {
        long releaseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(handoff.releaseTimeout());
        var gate = new ReleaseGate(3);
        while (!expired(releaseDeadline) && !expired(stepDeadline)) {
            if (handoff.markerExists(directory, "aborted.json")) throw new IOException("The parent abandoned the handoff");
            boolean parentExited = handoff.parentExited();
            if (parentExited) verifyCommitted(directory, handoff);
            if (gate.observe(parentExited, parentExited && WorldReleaseProbe.isReleased(handoff.evidence()))) return;
            Thread.sleep(100);
        }
        throw new IOException("Timed out waiting for the parent and all saved worlds to release");
    }

    private static void verifyCommitted(Path directory, HandoffRecord handoff) throws IOException {
        if (!handoff.parentExited() || !handoff.equals(HandoffRecord.read(directory))
                || !handoff.markerExists(directory, "ready.json")
                || !handoff.markerExists(directory, "committed.json")
                || handoff.markerExists(directory, "aborted.json")) {
            throw new IOException("The parent did not transfer this handoff");
        }
    }

    private static void awaitOpen(Path directory, HandoffRecord handoff, long deadline) throws Exception {
        UUID instance = handoff.instance();
        while (!expired(deadline)) {
            InteropSnapshot snapshot;
            try {
                snapshot = verifiedSnapshot(handoff, get(handoff, instance, budget(deadline)));
            } catch (Rejection refusal) {
                if (refusal.code().equals("backend_offline")) {
                    UUID successor = successor(handoff, instance, deadline);
                    if (successor != null) instance = successor;
                } else if (!refusal.code().equals("result_unknown")) {
                    throw refusal;
                }
                Thread.sleep(200);
                continue;
            } catch (IOException | TimeoutException unavailable) {
                Thread.sleep(200);
                continue;
            }

            if (snapshot.state().equals("unresolved")
                    || snapshot.state().equals("finished") && "blocked".equals(snapshot.reopen())) {
                throw new IOException("The restore has no safe reopen decision");
            }
            if (snapshot.state().equals("finished") && snapshot.result() != null
                    && "eligible".equals(snapshot.reopen()) && !snapshot.recoveryPending()
                    && KNOWN_DISK.contains(snapshot.disk())
                    && snapshot.step() != null && snapshot.step().kind().equals("open")) {
                startOnce(directory, handoff, instance, snapshot, deadline);
                return;
            }
            Thread.sleep(200);
        }
        throw new IOException("Timed out waiting for a verified restore result and open grant");
    }

    private static void startOnce(Path directory, HandoffRecord handoff, UUID instance,
            InteropSnapshot snapshot, long deadline) throws Exception {
        UUID step = snapshot.step().id();
        var claim = stepRequest(handoff, step, "claim", null);
        long sent = System.nanoTime();
        var grant = exchange(instance, "step", claim, budget(deadline));
        if (!uuid(grant, "stepId").equals(step) || !string(grant, "kind").equals("open")) {
            throw new IOException("The grant does not match the open step");
        }
        long expires = sent + TimeUnit.MILLISECONDS.toNanos(integer(grant, "remainingMs", 1, Integer.MAX_VALUE));
        if (expired(expires)) throw new IOException("The open grant expired");
        var loaded = handoff.evidence().stream().map(WorldReleaseProbe.Evidence::lockRoot).distinct().toList();
        String outcome = WorldAdmission.withGrant(handoff.world(), loaded, handoff.operation(), handoff.domain(),
                handoff.product(), Math.min(expires, deadline), () -> launch(directory, handoff, snapshot, step, expires, deadline));
        acknowledgeLaunch(handoff, instance, step, outcome, deadline);
    }

    private static String launch(Path directory, HandoffRecord handoff, InteropSnapshot snapshot, UUID step,
                                 long expires, long deadline) throws IOException {
        verifyCommitted(directory, handoff);
        if (expired(expires) || !WorldReleaseProbe.isReleased(handoff.evidence())) {
            throw new IOException("Could not verify the released world within the open grant");
        }
        if (handoff.markerExists(directory, "launch.json")) {
            throw new IOException("The restart script may already have been launched");
        }

        // sidecar.lock spans this proof check and transition. A lost reply never replays launch.
        var launch = handoff.proof();
        launch.addProperty("openStepId", step.toString());
        launch.addProperty("restoreOutcome", string(snapshot.result(), "outcome"));
        launch.addProperty("disk", snapshot.disk());
        launch.addProperty("decisionRevision", snapshot.rev());
        InteropFiles.writeObject(directory.resolve("launch.json"), launch);
        if (expired(expires) || expired(deadline)) throw new IOException("The open grant expired before launch");

        String outcome;
        String detail;
        try {
            new ProcessBuilder(handoff.command()).directory(handoff.workingDirectory().toFile()).inheritIO().start();
            outcome = "scriptStarted";
            detail = "Started the configured restart script";
        } catch (IOException | RuntimeException failure) {
            outcome = "failed";
            detail = message(failure);
        }
        handoff.writeResult(directory, outcome, detail);
        return outcome;
    }

    private static void acknowledgeLaunch(HandoffRecord handoff, UUID instance, UUID step,
            String outcome, long deadline) throws Exception {
        var reply = stepRequest(handoff, step, "ack", outcome);
        long followUpDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!expired(deadline) && !expired(followUpDeadline)) {
            try {
                exchange(instance, "step", reply, budget(deadline));
                return;
            } catch (Rejection rejected) {
                return;
            } catch (IOException | TimeoutException lost) {
                Thread.sleep(500);
            }
        }
    }

    private static JsonObject stepRequest(HandoffRecord handoff, UUID step, String verb, String outcome) {
        var request = object("operationId", handoff.operation(), "sessionId", handoff.session(),
                "stepId", step, "verb", verb, "handoffId", handoff.id());
        if (outcome != null) request.addProperty("outcome", outcome);
        return request;
    }

    private static UUID successor(HandoffRecord handoff, UUID previous, long deadline) throws Exception {
        try {
            var candidates = InteropFiles.endpoints(InteropFiles.root().resolve("endpoints")).stream()
                    .filter(endpoint -> endpoint.domain().equals(handoff.domain())
                            && endpoint.product().equals(handoff.product())
                            && !endpoint.instance().equals(previous)
                            && !endpoint.instance().equals(handoff.instance())).toList();
            UUID next = null;
            for (var candidate : candidates) {
                try {
                    confirmEndpoint(handoff, candidate.instance(), budget(deadline));
                } catch (Rejection rejected) {
                    if ("backend_offline".equals(rejected.code())) continue;
                    throw rejected;
                }
                if (next != null) return null;
                next = candidate.instance();
            }
            if (next == null) return null;
            // Check that the successor really owns the same persisted operation before following it.
            verifiedSnapshot(handoff, get(handoff, next, budget(deadline)));
            return next;
        } catch (IOException | TimeoutException unavailable) {
            return null;
        }
    }

    private static void confirmEndpoint(HandoffRecord handoff, UUID instance) throws Exception {
        confirmEndpoint(handoff, instance, QUERY_TIMEOUT_MS);
    }

    private static void confirmEndpoint(HandoffRecord handoff, UUID instance, int timeout) throws Exception {
        var hello = exchange(instance, "hello", object(), timeout);
        integer(hello, "protocolMajor", 3, 3);
        if (!uuid(hello, "domainId").equals(handoff.domain()) || !string(hello, "product").equals(handoff.product())) {
            throw new IOException("The backend no longer matches the handoff");
        }
    }

    private static JsonObject get(HandoffRecord handoff, UUID instance) throws Exception {
        return get(handoff, instance, QUERY_TIMEOUT_MS);
    }

    private static JsonObject get(HandoffRecord handoff, UUID instance, int timeout) throws Exception {
        return exchange(instance, "get", object("operationId", handoff.operation(), "sessionId", handoff.session()),
                timeout);
    }

    private static InteropSnapshot verifiedSnapshot(HandoffRecord handoff, JsonObject value) throws IOException {
        var snapshot = InteropSnapshot.parse(value);
        var step = snapshot.step();
        if (!snapshot.operation().equals(handoff.operation()) || !snapshot.kind().equals(handoff.kind())
                || !snapshot.target().equals(handoff.target())
                || snapshot.kind().equals("checkout")
                        && (!handoff.branch().equals(snapshot.branchId()) || !handoff.update().equals(snapshot.branchUpdateId()))
                || step != null && (!step.session().equals(handoff.session()) || !step.target().equals(handoff.target()))) {
            throw new IOException("The backend receipt belongs to another restore handoff");
        }
        return snapshot;
    }

    private static JsonObject exchange(UUID instance, String type, JsonObject request, int timeout)
            throws Exception {
        try {
            return call(instance, type, request, timeout);
        } catch (ExecutionException failure) {
            // The querier completes its future exceptionally when the connection drops.
            if (failure.getCause() instanceof IOException unavailable) throw unavailable;
            if (failure.getCause() instanceof TimeoutException elapsed) throw elapsed;
            throw failure;
        }
    }

    private static boolean expired(long deadline) {
        return deadline - System.nanoTime() <= 0;
    }

    private static int budget(long deadline) throws TimeoutException {
        long millis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (millis <= 0) throw new TimeoutException("The sidecar deadline elapsed");
        return (int) Math.min(QUERY_TIMEOUT_MS, millis);
    }

    private static String message(Exception failure) {
        return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
    }
}
