package com.leafuke.minebackup.plugin.interop;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.leafuke.minebackup.plugin.interop.InteropWire.integer;
import static com.leafuke.minebackup.plugin.interop.InteropWire.string;
import static com.leafuke.minebackup.plugin.interop.InteropWire.uuid;

/** Checks the desktop applications' shared physical-directory guards before starting a server. */
public final class WorldAdmission {
    private WorldAdmission() {}

    @FunctionalInterface
    public interface Launch<T> {
        T start() throws IOException;
    }

    public static <T> T withGrant(Path world, List<Path> loaded, UUID operation, UUID domain, String product,
                                  long deadline, Launch<T> launch) throws IOException, InterruptedException {
        Path guards = InteropFiles.root().resolve("guards");
        Path managed = world.toRealPath();
        try (var channel = FileChannel.open(guards.resolve("admission.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            while (System.nanoTime() < deadline) {
                try (var lock = channel.tryLock(0, 1, false)) {
                    if (lock != null) {
                        verifyRecords(guards, managed, loaded, operation, domain, product);
                        return launch.start();
                    }
                } catch (OverlappingFileLockException busy) {
                    // Another check holds this byte in the same process.
                }
                TimeUnit.MILLISECONDS.sleep(20);
            }
        }
        throw new IOException("open_grant_expired");
    }

    private static void verifyRecords(Path guards, Path managed, List<Path> loaded, UUID operation,
                                      UUID domain, String product) throws IOException {
        boolean found = false;
        try (var files = Files.newDirectoryStream(guards, "*.json")) {
            for (Path file : files) {
                JsonObject record = InteropFiles.readObject(file);
                integer(record, "format", 1, 1);
                UUID id = uuid(record, "operationId");
                boolean ours = id.equals(operation) && uuid(record, "domainId").equals(domain)
                        && string(record, "product").equals(product);
                JsonArray roots = record.getAsJsonArray("roots");
                if (!file.getFileName().toString().equals(id + ".json") || roots == null || roots.isEmpty())
                    throw new IOException("invalid_guard");
                for (var entry : roots) {
                    Path recorded = Path.of(entry.getAsString());
                    if (!recorded.isAbsolute()) throw new IOException("invalid_guard");
                    Path physical = Files.exists(recorded) ? recorded.toRealPath() : recorded.normalize();
                    if (ours && physical.equals(managed)) {
                        found = true;
                    } else if (loaded.stream().anyMatch(root -> root.startsWith(physical) || physical.startsWith(root))) {
                        throw new IOException("world_in_use");
                    }
                }
            }
        }
        if (!found) throw new IOException("missing_open_guard");
    }
}

