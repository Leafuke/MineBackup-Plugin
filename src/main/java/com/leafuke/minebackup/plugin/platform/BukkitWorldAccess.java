package com.leafuke.minebackup.plugin.platform;

import com.leafuke.minebackup.plugin.runtime.WorldAccess;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;

public final class BukkitWorldAccess implements WorldAccess {
    private static final NamespacedKey OVERWORLD = NamespacedKey.minecraft("overworld");
    private static final Path OVERWORLD_DIMENSION = Path.of("dimensions", "minecraft", "overworld");

    private final JavaPlugin plugin;

    public BukkitWorldAccess(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void executeMain(Runnable task) {
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    @Override
    public void executeMainForSave(Runnable task) {
        if (Bukkit.isPrimaryThread()) {
            task.run();
            return;
        }
        if (!plugin.isEnabled()) {
            throw new RejectedExecutionException("The server is stopping MineBackupPlugin");
        }
        try {
            Bukkit.getScheduler().runTask(plugin, task);
        } catch (IllegalPluginAccessException stopping) {
            throw new RejectedExecutionException("The server is stopping MineBackupPlugin", stopping);
        }
    }

    @Override
    public void requireMainThread() {
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("World storage must be accessed on the Bukkit server thread");
        }
    }

    @Override
    public void savePlayers() {
        requireMainThread();
        Bukkit.savePlayers();
    }

    @Override
    public List<ManagedWorld> loadedWorlds() {
        requireMainThread();
        return Bukkit.getWorlds().stream().<ManagedWorld>map(BukkitWorld::new).toList();
    }

    @Override
    public boolean supportsHotSave() {
        // Bukkit exposes autosave settings and after-save events. A write guard
        // also has to cover explicit saves and independent player/region writes.
        return false;
    }

    /** Returns the live server's level storage root on the Bukkit server thread. */
    public Path managedWorldRoot() {
        requireMainThread();
        Path container = physicalDirectory(Bukkit.getWorldContainer().toPath());
        List<World> loaded = List.copyOf(Bukkit.getWorlds());
        Path root = reportedLevelDirectory();

        if (root == null) {
            List<World> overworlds = loaded.stream().filter(world -> OVERWORLD.equals(world.getKey())).toList();
            if (overworlds.size() != 1) {
                throw new IllegalStateException("Cannot identify a unique live overworld");
            }
            root = worldDirectory(overworlds.getFirst());
            if (!hasStorageFiles(root) && root.endsWith(OVERWORLD_DIMENSION)) {
                root = root.getParent().getParent().getParent();
            }
        }

        Path levelRoot = root;
        if (levelRoot.equals(container) || !levelRoot.startsWith(container) || !hasStorageFiles(levelRoot)) {
            throw new IllegalStateException("The live world root could not be verified: " + levelRoot);
        }
        if (loaded.stream().map(BukkitWorldAccess::worldDirectory).noneMatch(directory ->
                directory.equals(levelRoot) || directory.equals(levelRoot.resolve(OVERWORLD_DIMENSION)))) {
            throw new IllegalStateException("The reported level directory does not match a loaded world");
        }
        return levelRoot;
    }

    private static Path reportedLevelDirectory() {
        var server = Bukkit.getServer();
        try {
            // New servers expose their level directory independently of the dimension folders.
            Object value = server.getClass().getMethod("getLevelDirectory").invoke(server);
            if (value instanceof Path path) return physicalDirectory(path);
            throw new IllegalStateException("The server did not provide a level directory");
        } catch (NoSuchMethodException legacyServer) {
            return null;
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("Cannot read the live level directory", exception);
        }
    }

    private static Path worldDirectory(World world) {
        return physicalDirectory(world.getWorldFolder().toPath());
    }

    private static Path physicalDirectory(Path path) {
        try {
            Path real = path.toRealPath();
            if (Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) return real;
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot verify the world directory: " + path, exception);
        }
        throw new IllegalStateException("The world path is not a directory: " + path);
    }

    private static boolean hasStorageFiles(Path root) {
        return Files.isRegularFile(root.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(root.resolve("session.lock"), LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * 逐接收者生成文本，而不是先用命令发起者的语言渲染一次再群发。
     * 这样同服中英文客户端以及控制台都能得到自己的语言版本。
     */
    public void broadcast(Function<CommandSender, String> message) {
        executeMain(() -> {
            Bukkit.getConsoleSender().sendMessage(message.apply(Bukkit.getConsoleSender()));
            Bukkit.getOnlinePlayers().forEach(player -> player.sendMessage(message.apply(player)));
        });
    }

    public void disconnectPlayersAndShutdown(Function<Player, String> message) {
        executeMain(() -> {
            try {
                for (Player player : List.copyOf(Bukkit.getOnlinePlayers())) {
                    try {
                        player.kickPlayer(message.apply(player));
                    } catch (RuntimeException failure) {
                        plugin.getLogger().warning("Could not send the shutdown notice to " + player.getName());
                    }
                }
            } finally {
                Bukkit.shutdown();
            }
        });
    }

    private record BukkitWorld(World delegate) implements ManagedWorld {
        @Override public UUID id() { return delegate.getUID(); }
        @Override public Object identity() { return delegate; }
        @Override public String name() { return delegate.getName(); }
        @Override public Path directory() { return worldDirectory(delegate); }
        @Override public void save() { delegate.save(); }
        @Override public boolean autoSave() { return delegate.isAutoSave(); }
        @Override public void autoSave(boolean enabled) { delegate.setAutoSave(enabled); }
    }
}
