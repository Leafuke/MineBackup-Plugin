package com.leafuke.minebackup.plugin.dedicated;

import com.leafuke.minebackup.plugin.config.PluginConfig;
import com.leafuke.minebackup.plugin.interop.InteropClient;
import com.leafuke.minebackup.plugin.interop.InteropFiles;
import com.leafuke.minebackup.plugin.interop.InteropSnapshot;
import com.leafuke.minebackup.plugin.interop.InteropWire;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class DedicatedRestoreManager {
    private final DedicatedRestoreStore store;
    private final Executor executor;
    private final Logger logger;
    private volatile Optional<DedicatedRestoreSession> lastResult = Optional.empty();

    public DedicatedRestoreManager(Path restartDirectory, Executor executor, Logger logger) {
        store = new DedicatedRestoreStore(restartDirectory);
        this.executor = Objects.requireNonNull(executor, "executor");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    public void loadLastResult() {
        Optional<DedicatedRestoreSession> newest = Optional.empty();
        try {
            newest = store.readLastResult();
            var unfinished = store.readActive();
            if (unfinished.isPresent()) {
                var historical = unfinished.orElseThrow();
                if (ProcessHandle.of(historical.parentPid()).filter(ProcessHandle::isAlive).isEmpty()) {
                    var unresolved = new DedicatedRestoreSession(historical.requestId(), historical.callerId(),
                            historical.worldId(), historical.worldPaths(), historical.workingDirectory(),
                            historical.restartCommand(), historical.parentPid(), historical.worldReleaseTimeoutSeconds(),
                            historical.operationTimeoutSeconds(), DedicatedRestoreSession.State.UNCERTAIN,
                            historical.updatedAt(), "Unfinished restore handoff from an earlier version");
                    newest = later(newest, unresolved);
                }
            }
        } catch (Exception failure) {
            logger.log(Level.WARNING, "Failed to read previous dedicated restore state", failure);
        }

        Path root = store.directory().resolve("v3");
        if (Files.isDirectory(root, NOFOLLOW_LINKS)) {
            try (var directories = Files.newDirectoryStream(root)) {
                for (Path directory : directories) {
                    if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) continue;
                    try {
                        var result = readV3Status(directory);
                        if (result.isPresent()) newest = later(newest, result.orElseThrow());
                    } catch (Exception failure) {
                        logger.log(Level.WARNING, "Failed to read dedicated restore handoff " + directory.getFileName(),
                                failure);
                    }
                }
            } catch (IOException failure) {
                logger.log(Level.WARNING, "Failed to list dedicated restore handoffs", failure);
            }
        }
        // Startup reads history. Only each handoff's owner may update its files.
        lastResult = newest;
    }

    private static Optional<DedicatedRestoreSession> later(
            Optional<DedicatedRestoreSession> current, DedicatedRestoreSession candidate) {
        return current.isEmpty() || current.orElseThrow().updatedAt().isBefore(candidate.updatedAt())
                ? Optional.of(candidate) : current;
    }

    private static Optional<DedicatedRestoreSession> readV3Status(Path directory) throws IOException {
        Path handoffPath = directory.resolve("handoff.json");
        if (!Files.isRegularFile(handoffPath, NOFOLLOW_LINKS)) return Optional.empty();
        var record = HandoffRecord.read(directory);
        Path resultPath = directory.resolve("result.json");
        if (Files.isRegularFile(resultPath, NOFOLLOW_LINKS)) {
            var result = InteropFiles.readObject(resultPath);
            if (!record.sameOwner(result)) throw new IOException("Result belongs to another handoff");
            String outcome = InteropWire.string(result, "outcome");
            String detail = result.has("detail") ? InteropWire.string(result, "detail") : outcome;
            var state = switch (outcome) {
                case "scriptStarted" -> DedicatedRestoreSession.State.RESTART_STARTED;
                case "failed" -> DedicatedRestoreSession.State.RESTART_FAILED;
                case "prepareFailed" -> DedicatedRestoreSession.State.RESTORE_FAILED;
                case "abandoned" -> DedicatedRestoreSession.State.RESTORE_CANCELLED;
                default -> DedicatedRestoreSession.State.UNCERTAIN;
            };
            return Optional.of(record.status(state, modifiedAt(resultPath), detail));
        }
        if (record.markerExists(directory, "aborted.json")) {
            return Optional.of(record.status(DedicatedRestoreSession.State.RESTORE_CANCELLED,
                    modifiedAt(directory.resolve("aborted.json")), "Restore handoff was abandoned"));
        }
        if (record.parentExited() || record.markerExists(directory, "launch.json")) {
            return Optional.of(record.status(DedicatedRestoreSession.State.UNCERTAIN,
                    modifiedAt(handoffPath), "Restore handoff does not have a confirmed result yet"));
        }
        return Optional.empty();
    }

    private static Instant modifiedAt(Path path) throws IOException {
        return Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toInstant();
    }

    public Availability availability(PluginConfig.DedicatedRestore config, Path workingDirectory) {
        RestartScriptResolver.Resolution resolution = RestartScriptResolver.resolve(
                config, workingDirectory, System.getProperty("os.name", ""));
        if (!resolution.available()) return new Availability(false, resolution.reason(), resolution);
        try {
            Files.createDirectories(store.directory());
            if (!Files.isDirectory(store.directory()) || !Files.isWritable(store.directory())) {
                return new Availability(false, "Restart session directory is not writable", resolution);
            }
        } catch (IOException exception) {
            return new Availability(false, message(exception), resolution);
        }
        return new Availability(true, "", resolution);
    }

    public CompletableFuture<InteropHandoff> prepareV3Async(
            PluginConfig.DedicatedRestore config, Path workingDirectory, List<Path> worldPaths,
            InteropClient.Binding binding, InteropSnapshot snapshot, long deadlineNanos, BooleanSupplier live) {
        var roots = List.copyOf(worldPaths);
        try {
            return CompletableFuture.supplyAsync(() -> prepare(
                    config, workingDirectory, roots, binding, snapshot, deadlineNanos, live), executor);
        } catch (RejectedExecutionException stopping) {
            return CompletableFuture.completedFuture(InteropHandoff.failed("Restore worker is stopping"));
        }
    }

    private InteropHandoff prepare(
            PluginConfig.DedicatedRestore config, Path workingDirectory, List<Path> worldPaths,
            InteropClient.Binding binding, InteropSnapshot snapshot, long deadlineNanos, BooleanSupplier live) {
        HandoffRecord record = null;
        Path directory = null;
        Process child = null;
        try {
            if (!current(deadlineNanos, live)) return InteropHandoff.failed("Restore handoff expired");
            var step = snapshot.step();
            var choice = binding.choice();
            if (binding.id() == null || !binding.world().environment().equals("dedicated")
                    || !InteropSnapshot.changesWorld(snapshot.kind()) || step == null
                    || !step.kind().equals("saveAndExit") || !step.session().equals(binding.world().session())
                    || !step.target().equals(snapshot.target()) || !choice.target().equals(snapshot.target())
                    || snapshot.kind().equals("checkout")
                            && (snapshot.branchId() == null || snapshot.branchUpdateId() == null)) {
                return InteropHandoff.failed("Restore handoff does not match the claimed world operation");
            }
            var evidence = WorldReleaseProbe.capture(worldPaths);
            Path world = binding.world().path().toRealPath();
            Path cwd = workingDirectory.toRealPath();
            ensureOutsideWorlds(physicalDestination(store.directory()), world, evidence);

            Availability available = availability(config, cwd);
            if (!available.available()) return InteropHandoff.failed(available.reason());
            Path v3 = store.directory().resolve("v3");
            ensureOutsideWorlds(physicalDestination(v3), world, evidence);
            Files.createDirectories(v3);
            v3 = v3.toRealPath();
            ensureOutsideWorlds(v3, world, evidence);

            var parent = ProcessHandle.current();
            var endpoint = choice.endpoint();
            record = new HandoffRecord(UUID.randomUUID(), snapshot.operation(), snapshot.kind(),
                    snapshot.target(), endpoint.instance(), endpoint.domain(), endpoint.product(),
                    step.session(), step.id(), snapshot.branchId(), snapshot.branchUpdateId(), parent.pid(),
                    parent.info().startInstant().orElse(null), world, evidence, cwd,
                    available.resolution().command(), config.operationTimeoutSeconds(),
                    config.worldReleaseTimeoutSeconds());
            if (!Files.isDirectory(world) || !record.coversWorld()) {
                return InteropHandoff.failed("The bound world was not part of the server save");
            }
            directory = Files.createDirectory(v3.resolve(record.id().toString()));
            record.write(directory);
            if (!current(deadlineNanos, live)) throw new IOException("Restore handoff expired");

            child = new ProcessBuilder(sidecarCommand(directory)).directory(cwd.toFile()).inheritIO().start();
            long started = System.nanoTime();
            long readyWait = TimeUnit.SECONDS.toNanos(config.sidecarStartTimeoutSeconds());
            while (System.nanoTime() - started < readyWait && current(deadlineNanos, live)) {
                if (!child.isAlive()) throw new IOException("Sidecar exited before ready (exit " + child.exitValue() + ")");
                if (record.markerExists(directory, "ready.json")) {
                    return new InteropHandoff(true, "", directory, record, child, deadlineNanos, live, logger);
                }
                Thread.sleep(50);
            }
            throw new IOException("Timed out waiting for dedicated restore sidecar");
        } catch (Exception failure) {
            if (record != null && directory != null) {
                abort(directory, record, child, logger);
                if (child == null) {
                    try {
                        record.writeResult(directory, "prepareFailed", message(failure));
                    } catch (IOException stateFailure) {
                        logger.log(Level.WARNING, "Failed to record sidecar preparation failure", stateFailure);
                    }
                }
            }
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return InteropHandoff.failed(message(failure));
        }
    }

    private static Path physicalDestination(Path destination) throws IOException {
        Path path = destination.toAbsolutePath().normalize();
        Path ancestor = path;
        while (Files.notExists(ancestor, NOFOLLOW_LINKS)) ancestor = ancestor.getParent();
        return ancestor.toRealPath().resolve(ancestor.relativize(path)).normalize();
    }

    private static void ensureOutsideWorlds(Path directory, Path world,
            List<WorldReleaseProbe.Evidence> roots) throws IOException {
        if (directory.startsWith(world) || roots.stream().anyMatch(root -> directory.startsWith(root.lockRoot()))) {
            throw new IOException("Restart session directory must be outside every world");
        }
    }

    private static boolean current(long deadlineNanos, BooleanSupplier live) {
        return deadlineNanos - System.nanoTime() > 0 && live.getAsBoolean();
    }

    private static void abort(Path directory, HandoffRecord record, Process child, Logger logger) {
        try {
            record.writeMarker(directory, "aborted.json");
        } catch (IOException failure) {
            logger.log(Level.WARNING, "Failed to persist sidecar cancellation " + record.id(), failure);
        } finally {
            if (child != null && child.isAlive()) child.destroyForcibly();
        }
    }

    private static String message(Exception failure) {
        return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
    }

    public Optional<DedicatedRestoreSession> lastResult() {
        return lastResult;
    }

    static List<String> sidecarCommand(Path restartDirectory) throws IOException {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String executable = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java")
                .toString();
        return List.of(executable, "-cp", SidecarClasspath.resolve(),
                DedicatedRestoreSidecar.class.getName(), restartDirectory.toString());
    }

    public record Availability(boolean available, String reason, RestartScriptResolver.Resolution resolution) {}

    public static final class InteropHandoff {
        private final boolean accepted;
        private final String reason;
        private final Path directory;
        private final HandoffRecord record;
        private final Process child;
        private final long deadline;
        private final BooleanSupplier live;
        private final Logger logger;
        private boolean committed;
        private boolean aborted;

        private InteropHandoff(boolean accepted, String reason, Path directory, HandoffRecord record,
                Process child, long deadline, BooleanSupplier live, Logger logger) {
            this.accepted = accepted;
            this.reason = reason;
            this.directory = directory;
            this.record = record;
            this.child = child;
            this.deadline = deadline;
            this.live = live;
            this.logger = logger;
        }

        private static InteropHandoff failed(String reason) {
            return new InteropHandoff(false, reason, null, null, null, 0, () -> false, null);
        }

        public boolean accepted() { return accepted; }
        public String reason() { return reason; }
        public Path directory() { return directory; }
        public UUID id() { return record == null ? null : record.id(); }
        public Process child() { return child; }

        /** Call on the restore worker before scheduling the server shutdown. */
        public synchronized boolean commit() {
            if (!accepted || aborted || !child.isAlive() || !current(deadline, live)) return false;
            if (committed) return true;
            try {
                if (!record.equals(HandoffRecord.read(directory)) || !record.markerExists(directory, "ready.json")
                        || record.markerExists(directory, "aborted.json")) return false;
                record.writeMarker(directory, "committed.json");
                committed = true;
                return true;
            } catch (IOException failure) {
                logger.log(Level.WARNING, "Failed to commit sidecar handoff " + id(), failure);
                return false;
            }
        }

        /** Cancel before shutting down the parent. Call on the restore worker. */
        public synchronized void abort() {
            if (!accepted || aborted) return;
            aborted = true;
            DedicatedRestoreManager.abort(directory, record, child, logger);
        }
    }
}
