package com.leafuke.minebackup.plugin.runtime;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

public final class WorldSaveController implements AutoCloseable {
    private final WorldAccess worlds;
    private final ScheduledExecutorService scheduler;
    private final Set<CompletableFuture<?>> pending = ConcurrentHashMap.newKeySet();
    private volatile Duration freezeTimeout;
    private volatile Status status = new Status(null);
    private volatile boolean closed;

    // Ownership, the world snapshot and the guard are confined to the server thread.
    private Step active;
    private boolean savingLocal;

    public WorldSaveController(WorldAccess worlds, ScheduledExecutorService scheduler, Duration freezeTimeout) {
        this.worlds = Objects.requireNonNull(worlds, "worlds");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        setFreezeTimeout(freezeTimeout);
    }

    public void setFreezeTimeout(Duration value) {
        Objects.requireNonNull(value, "value");
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("freezeTimeout must be positive");
        }
        freezeTimeout = value;
    }

    public List<Path> loadedWorldDirectories() {
        return worlds.loadedWorldDirectories();
    }

    public boolean supportsHotSave() {
        return worlds.supportsHotSave();
    }

    public CompletableFuture<List<Path>> saveOnly() {
        CompletableFuture<List<Path>> result = new CompletableFuture<>();
        enqueue(result, () -> saveLocal(result));
        return result;
    }

    private void saveLocal(CompletableFuture<List<Path>> result) {
        worlds.requireMainThread();
        if (closed || savingLocal || active != null) {
            result.completeExceptionally(new IllegalStateException("A world save is active or the server is stopping"));
            return;
        }

        List<OriginalWorld> original = new ArrayList<>();
        List<Path> paths = List.of();
        Throwable failure = null;
        savingLocal = true;
        try {
            pauseLoadedWorlds(original);
            worlds.savePlayers();
            for (OriginalWorld world : original) {
                world.world().save();
            }
            if (!sameWorlds(original)) {
                throw new IllegalStateException("The loaded worlds changed while saving");
            }
            paths = directories(original);
        } catch (RuntimeException | LinkageError exception) {
            failure = exception;
        } finally {
            failure = restore(original, failure);
            savingLocal = false;
        }
        if (failure == null) {
            result.complete(paths);
        } else {
            result.completeExceptionally(failure);
        }
    }

    /** Holds the autosave flags for an existing local caller. */
    public CompletableFuture<List<Path>> saveAndFreeze(UUID operationId) {
        return begin(new Step(operationId, 0, () -> true, false));
    }

    public CompletableFuture<FreezeResult> prepareHotSave(UUID stepId, long deadlineNanos, BooleanSupplier live) {
        return begin(new Step(stepId, deadlineNanos, live, true)).handle((paths, failure) -> {
            if (failure == null) return new FreezeResult("frozen", paths);
            boolean abandoned = failure instanceof CancellationException || failure instanceof RejectedExecutionException;
            return new FreezeResult(abandoned ? "abandoned" : "failed", List.of());
        });
    }

    private CompletableFuture<List<Path>> begin(Step step) {
        enqueue(step.result, () -> start(step));
        return step.result;
    }

    private void enqueue(CompletableFuture<?> result, Runnable action) {
        pending.add(result);
        result.whenComplete((value, failure) -> pending.remove(result));
        if (closed) {
            result.completeExceptionally(abandoned());
        } else {
            dispatch(result, action);
        }
    }

    private void start(Step step) {
        worlds.requireMainThread();
        try {
            if (closed || !eligible(step)) {
                throw abandoned();
            }
            if (active != null || savingLocal) {
                throw new IllegalStateException("A world save is already active");
            }
            if (step.protectedWrite && !worlds.supportsHotSave()) {
                throw new UnsupportedOperationException("The platform cannot protect the world write queues");
            }

            active = step;
            pauseLoadedWorlds(step.original);
            worlds.savePlayers();
            for (OriginalWorld world : step.original) {
                if (active != step) return;
                world.world().save();
            }
            if (active != step) return;
            if (closed || !eligible(step) || !sameWorlds(step.original)) {
                release(step, abandoned());
                return;
            }

            step.freezeDeadline = System.nanoTime() + freezeTimeout.toNanos();
            step.paths = directories(step.original);
            if (!step.protectedWrite) {
                confirm(step);
                return;
            }

            var guard = Objects.requireNonNull(worlds.freezeWrites(
                    step.original.stream().map(OriginalWorld::world).toList(),
                    () -> dispatch(step.result, () -> release(step, abandoned()))));
            if (active != step) {
                guard.close();
                return;
            }
            step.guard = guard;
            armWatchdog(step, Math.min(remaining(step.freezeDeadline), remaining(step.actionDeadline)));
            guard.drain().whenComplete((ignored, failure) ->
                    dispatch(step.result, () -> finishDrain(step, failure)));
        } catch (RuntimeException | LinkageError exception) {
            if (active == step) {
                release(step, exception);
            } else {
                step.result.completeExceptionally(exception);
            }
        }
    }

    private void finishDrain(Step step, Throwable failure) {
        if (active != step) return;
        try {
            if (closed || !eligible(step) || remaining(step.freezeDeadline) <= 0
                    || !sameWorlds(step.original) || !step.guard.continuous()) {
                release(step, abandoned());
            } else if (failure != null) {
                release(step, failure);
            } else {
                confirm(step);
            }
        } catch (RuntimeException | LinkageError exception) {
            release(step, exception);
        }
    }

    private void confirm(Step step) {
        armWatchdog(step, remaining(step.freezeDeadline));
        if (closed || !eligible(step) || remaining(step.freezeDeadline) <= 0) {
            release(step, abandoned());
            return;
        }
        step.confirmed = true;
        status = new Status(step.id);
        step.result.complete(step.paths);
    }

    private void armWatchdog(Step step, long remaining) {
        if (step.watchdog != null) step.watchdog.cancel(false);
        step.watchdog = scheduler.schedule(
                () -> dispatch(step.result, () -> checkWatchdog(step)),
                Math.max(0, remaining), TimeUnit.NANOSECONDS);
    }

    private void checkWatchdog(Step step) {
        if (active != step) return;
        try {
            if (closed || remaining(step.freezeDeadline) <= 0 || !step.confirmed && !eligible(step)) {
                release(step, abandoned());
            }
        } catch (RuntimeException | LinkageError exception) {
            release(step, exception);
        }
    }

    /** Releases only the matching step and reports whether its write guard held continuously. */
    public ThawResult thaw(UUID releasedStep) {
        worlds.requireMainThread();
        Step step = active;
        if (step == null || step.releasing || !step.id.equals(releasedStep)) {
            return new ThawResult(false, false);
        }
        boolean continuous = false;
        Throwable failure = null;
        try {
            continuous = !closed && step.confirmed && step.guard != null && remaining(step.freezeDeadline) > 0
                    && sameWorlds(step.original) && step.guard.continuous();
        } catch (RuntimeException | LinkageError exception) {
            failure = exception;
        }
        boolean releasedCleanly = release(step, failure);
        return new ThawResult(true, continuous && releasedCleanly);
    }

    public boolean unfreeze(UUID operationId) {
        return thaw(operationId).released();
    }

    public Status status() {
        return status;
    }

    private boolean release(Step step, Throwable failure) {
        if (active != step || step.releasing) return false;
        step.releasing = true;
        if (step.watchdog != null) step.watchdog.cancel(false);

        Throwable problem = restore(step.original, failure);
        if (step.guard != null) {
            try {
                step.guard.close();
            } catch (RuntimeException | LinkageError exception) {
                problem = combine(problem, exception);
            }
        }
        active = null;
        status = new Status(null);
        step.result.completeExceptionally(problem == null ? abandoned() : problem);
        return problem == null;
    }

    private void pauseLoadedWorlds(List<OriginalWorld> original) {
        Map<UUID, WorldAccess.ManagedWorld> loaded = indexedWorlds();
        if (loaded.isEmpty()) {
            throw new IllegalStateException("No worlds are loaded");
        }
        for (var entry : loaded.entrySet()) {
            var world = entry.getValue();
            boolean autoSave = world.autoSave();
            original.add(new OriginalWorld(entry.getKey(), world, world.identity(), autoSave));
            if (autoSave) world.autoSave(false);
        }
    }

    private boolean sameWorlds(List<OriginalWorld> original) {
        Map<UUID, WorldAccess.ManagedWorld> loaded = indexedWorlds();
        return loaded.size() == original.size() && original.stream().allMatch(snapshot -> {
            var world = loaded.get(snapshot.id());
            return world != null && world.identity() == snapshot.identity() && !world.autoSave();
        });
    }

    private Throwable restore(List<OriginalWorld> original, Throwable failure) {
        if (original.isEmpty()) return failure;
        Map<UUID, WorldAccess.ManagedWorld> loaded;
        try {
            loaded = indexedWorlds();
        } catch (RuntimeException | LinkageError exception) {
            return combine(failure, exception);
        }
        for (OriginalWorld snapshot : original) {
            var world = loaded.get(snapshot.id());
            if (world != null && world.identity() == snapshot.identity()) {
                try {
                    if (world.autoSave() != snapshot.autoSave()) world.autoSave(snapshot.autoSave());
                } catch (RuntimeException | LinkageError exception) {
                    failure = combine(failure, exception);
                }
            }
        }
        return failure;
    }

    private Map<UUID, WorldAccess.ManagedWorld> indexedWorlds() {
        Map<UUID, WorldAccess.ManagedWorld> loaded = new LinkedHashMap<>();
        for (WorldAccess.ManagedWorld world : worlds.loadedWorlds()) {
            if (loaded.putIfAbsent(world.id(), world) != null) {
                throw new IllegalStateException("Two loaded worlds have the same identity");
            }
        }
        return loaded;
    }

    private static List<Path> directories(List<OriginalWorld> worlds) {
        return worlds.stream().map(OriginalWorld::world).map(WorldAccess.ManagedWorld::directory).distinct().toList();
    }

    private void dispatch(CompletableFuture<?> result, Runnable task) {
        try {
            worlds.executeMainForSave(() -> {
                try {
                    task.run();
                } catch (RuntimeException | LinkageError exception) {
                    result.completeExceptionally(exception);
                }
            });
        } catch (RuntimeException | LinkageError exception) {
            result.completeExceptionally(exception);
        }
    }

    private static boolean eligible(Step step) {
        return !step.protectedWrite || remaining(step.actionDeadline) > 0 && step.live.getAsBoolean();
    }

    private static long remaining(long deadline) {
        return deadline - System.nanoTime();
    }

    private static CancellationException abandoned() {
        return new CancellationException("The world write freeze was abandoned");
    }

    private static Throwable combine(Throwable first, Throwable next) {
        if (first == null) return next;
        if (first != next) first.addSuppressed(next);
        return first;
    }

    @Override
    public void close() {
        closed = true;
        try {
            worlds.executeMainForSave(() -> {
                if (active != null) release(active, abandoned());
                cancelPending();
            });
        } catch (RejectedExecutionException stopping) {
            // Bukkit disables the plugin on the server thread, where the guard is released.
            cancelPending();
        }
    }

    private void cancelPending() {
        for (CompletableFuture<?> request : pending) {
            request.completeExceptionally(abandoned());
        }
    }

    private record OriginalWorld(UUID id, WorldAccess.ManagedWorld world, Object identity, boolean autoSave) {}

    private static final class Step {
        private final UUID id;
        private final long actionDeadline;
        private final BooleanSupplier live;
        private final boolean protectedWrite;
        private final CompletableFuture<List<Path>> result = new CompletableFuture<>();
        private final List<OriginalWorld> original = new ArrayList<>();
        private List<Path> paths;
        private long freezeDeadline;
        private ScheduledFuture<?> watchdog;
        private WorldAccess.WriteFreeze guard;
        private boolean confirmed;
        private boolean releasing;

        private Step(UUID id, long actionDeadline, BooleanSupplier live, boolean protectedWrite) {
            this.id = Objects.requireNonNull(id, "id");
            this.actionDeadline = actionDeadline;
            this.live = Objects.requireNonNull(live, "live");
            this.protectedWrite = protectedWrite;
        }
    }

    public record FreezeResult(String outcome, List<Path> paths) {
        public FreezeResult {
            paths = List.copyOf(paths);
        }
    }

    public record ThawResult(boolean released, boolean continuous) {}

    public record Status(UUID operationId) {
        public boolean frozen() {
            return operationId != null;
        }
    }
}
