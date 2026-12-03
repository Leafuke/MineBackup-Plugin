package com.leafuke.minebackup.plugin.runtime;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

public interface WorldAccess {
    void executeMain(Runnable task);

    /** Schedules save work or throws if it cannot be scheduled. */
    default void executeMainForSave(Runnable task) {
        executeMain(task);
    }

    default void requireMainThread() {
    }

    void savePlayers();

    List<ManagedWorld> loadedWorlds();

    default List<Path> loadedWorldDirectories() {
        requireMainThread();
        List<Path> directories = loadedWorlds().stream().map(ManagedWorld::directory).distinct().toList();
        if (directories.isEmpty()) {
            throw new IllegalStateException("No worlds are loaded");
        }
        return directories;
    }

    default boolean supportsHotSave() {
        return false;
    }

    /**
     * Prevents new storage writes for the captured worlds until closed. A platform must
     * invalidate this guard on a forced save or a world-set change, including while draining.
     */
    default WriteFreeze freezeWrites(List<ManagedWorld> worlds, Runnable invalidate) {
        throw new UnsupportedOperationException("This server has no world write freeze");
    }

    interface WriteFreeze extends AutoCloseable {
        /** Waits for writes that preceded the guard without blocking the server thread. */
        CompletionStage<Void> drain();

        boolean continuous();

        @Override
        void close();
    }

    interface ManagedWorld {
        UUID id();

        /** Identifies this live world instance across repeated calls to loadedWorlds. */
        default Object identity() {
            return this;
        }

        String name();

        Path directory();

        void save();

        boolean autoSave();

        void autoSave(boolean enabled);
    }
}
