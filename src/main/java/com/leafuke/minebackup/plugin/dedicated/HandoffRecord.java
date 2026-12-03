package com.leafuke.minebackup.plugin.dedicated;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.leafuke.minebackup.plugin.interop.InteropFiles;
import com.leafuke.minebackup.plugin.interop.InteropSnapshot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.leafuke.minebackup.plugin.interop.InteropWire.integer;
import static com.leafuke.minebackup.plugin.interop.InteropWire.object;
import static com.leafuke.minebackup.plugin.interop.InteropWire.string;
import static com.leafuke.minebackup.plugin.interop.InteropWire.uuid;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Persisted ownership and launch inputs shared by the parent and the standalone sidecar. */
record HandoffRecord(
        UUID id, UUID operation, String kind, String target, UUID instance, UUID domain,
        String product, UUID session, UUID step, UUID branch, UUID update, long parentPid,
        Instant parentStartedAt, Path world, List<WorldReleaseProbe.Evidence> evidence, Path workingDirectory,
        List<String> command, int operationTimeout, int releaseTimeout) {

    HandoffRecord {
        evidence = List.copyOf(evidence);
        command = List.copyOf(command);
    }

    JsonObject proof() {
        var result = object("handoffId", id, "operationId", operation, "kind", kind, "targetRef", target,
                "instanceId", instance, "domainId", domain, "product", product, "sessionId", session, "stepId", step);
        if (kind.equals("checkout")) {
            result.addProperty("branchId", branch.toString());
            result.addProperty("updateId", update.toString());
        }
        return result;
    }

    private JsonObject toJson() {
        var result = proof();
        result.addProperty("pid", parentPid);
        if (parentStartedAt != null) result.addProperty("parentStartedAt", parentStartedAt.toString());
        result.addProperty("world", world.toString());
        result.addProperty("workingDirectory", workingDirectory.toString());
        result.addProperty("timeout", operationTimeout);
        result.addProperty("releaseTimeout", releaseTimeout);
        var roots = new JsonArray();
        for (var path : evidence) {
            roots.add(object("directory", path.directory().toString(), "lockRoot", path.lockRoot().toString()));
        }
        result.add("worldEvidence", roots);
        var restart = new JsonArray();
        command.forEach(restart::add);
        result.add("command", restart);
        return result;
    }

    void write(Path directory) throws IOException {
        InteropFiles.writeObject(directory.resolve("handoff.json"), toJson());
    }

    static HandoffRecord read(Path directory) throws IOException {
        var source = InteropFiles.readObject(directory.resolve("handoff.json"));
        UUID id = uuid(source, "handoffId");
        if (!directory.getFileName().toString().equals(id.toString())) throw new IOException("Handoff directory does not match");
        String kind = string(source, "kind");
        if (!InteropSnapshot.changesWorld(kind)) throw new IOException("Invalid handoff operation");
        boolean checkout = kind.equals("checkout");
        var evidence = new ArrayList<WorldReleaseProbe.Evidence>();
        for (JsonElement entry : array(source, "worldEvidence")) {
            if (!entry.isJsonObject()) throw new IOException("Invalid world evidence");
            var path = entry.getAsJsonObject();
            evidence.add(new WorldReleaseProbe.Evidence(path(path, "directory"), path(path, "lockRoot")));
        }
        var command = new ArrayList<String>();
        for (var arg : array(source, "command")) {
            if (!arg.isJsonPrimitive() || !arg.getAsJsonPrimitive().isString() || arg.getAsString().isBlank()) {
                throw new IOException("Invalid restart command");
            }
            command.add(arg.getAsString());
        }
        if (command.isEmpty() || evidence.isEmpty()) throw new IOException("Incomplete handoff record");
        var result = new HandoffRecord(id, uuid(source, "operationId"), kind, string(source, "targetRef"),
                uuid(source, "instanceId"), uuid(source, "domainId"), string(source, "product"),
                uuid(source, "sessionId"), uuid(source, "stepId"),
                checkout ? uuid(source, "branchId") : null, checkout ? uuid(source, "updateId") : null,
                integer(source, "pid", 1, Long.MAX_VALUE),
                source.has("parentStartedAt") ? Instant.parse(string(source, "parentStartedAt")) : null,
                path(source, "world"), evidence, path(source, "workingDirectory"), command,
                (int) integer(source, "timeout", 1, 86_400), (int) integer(source, "releaseTimeout", 1, 120));
        if (!result.sameOwner(source) || !result.coversWorld()) throw new IOException("Incomplete handoff ownership");
        return result;
    }

    private static JsonArray array(JsonObject source, String name) throws IOException {
        var value = source.get(name);
        if (value == null || !value.isJsonArray()) throw new IOException("Invalid " + name);
        return value.getAsJsonArray();
    }

    private static Path path(JsonObject source, String name) throws IOException {
        Path path = Path.of(string(source, name));
        if (!path.isAbsolute() || !path.equals(path.normalize())) throw new IOException("Invalid " + name);
        return path;
    }

    boolean coversWorld() {
        return evidence.stream().anyMatch(entry -> entry.directory().startsWith(world)
                || world.startsWith(entry.directory()) || world.equals(entry.lockRoot()));
    }

    boolean sameOwner(JsonObject candidate) {
        return proof().entrySet().stream()
                .allMatch(entry -> entry.getValue().equals(candidate.get(entry.getKey())));
    }

    boolean markerExists(Path directory, String name) throws IOException {
        Path file = directory.resolve(name);
        if (Files.notExists(file, NOFOLLOW_LINKS)) return false;
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || !sameOwner(InteropFiles.readObject(file))) {
            throw new IOException("Handoff marker has another owner: " + name);
        }
        return true;
    }

    void writeMarker(Path directory, String name) throws IOException {
        InteropFiles.writeObject(directory.resolve(name), proof());
    }

    void writeResult(Path directory, String outcome, String detail) throws IOException {
        var result = proof();
        result.addProperty("outcome", outcome);
        result.addProperty("detail", detail);
        InteropFiles.writeObject(directory.resolve("result.json"), result);
    }

    boolean parentExited() {
        Optional<ProcessHandle> current = ProcessHandle.of(parentPid);
        return current.isEmpty() || !current.orElseThrow().isAlive()
                || parentStartedAt != null
                        && current.orElseThrow().info().startInstant()
                                .filter(start -> !start.equals(parentStartedAt)).isPresent();
    }

    DedicatedRestoreSession status(DedicatedRestoreSession.State state, Instant updated, String detail) {
        return new DedicatedRestoreSession(operation, product, world.toString(),
                evidence.stream().map(WorldReleaseProbe.Evidence::directory).toList(), workingDirectory,
                command, parentPid, releaseTimeout, operationTimeout, state, updated, detail);
    }
}
