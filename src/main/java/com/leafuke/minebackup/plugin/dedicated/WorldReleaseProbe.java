package com.leafuke.minebackup.plugin.dedicated;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class WorldReleaseProbe {
    private static final Set<String> STORAGE = Set.of("region", "entities", "poi");

    private WorldReleaseProbe() {}

    record Evidence(Path directory, Path lockRoot) {}

    static List<Evidence> capture(List<Path> worlds) throws IOException {
        if (worlds.isEmpty()) throw new IOException("No saved world directories were provided");
        var evidence = new LinkedHashSet<Evidence>();
        for (Path path : worlds) {
            Path directory = path.toRealPath();
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw new IOException("Missing saved world: " + directory);
            Path owner = findLockRoot(directory);
            if (owner == null || !hasLockAndLevel(owner)) throw new IOException("Missing world lock or level.dat: " + directory);
            evidence.add(new Evidence(directory, owner));
        }
        return List.copyOf(evidence);
    }

    private static Path findLockRoot(Path directory) {
        if (!Files.notExists(directory.resolve("session.lock"), NOFOLLOW_LINKS)
                || !Files.notExists(directory.resolve("level.dat"), NOFOLLOW_LINKS)) {
            return directory;
        }
        Path parent = directory.getParent();
        if (parent != null && Set.of("DIM-1", "DIM1").contains(directory.getFileName().toString())) {
            return parent;
        }
        // 26.1+ Bukkit worlds can point at <world>/dimensions/<namespace>/<path>.
        for (Path ancestor = parent; ancestor != null && ancestor.getParent() != null; ancestor = ancestor.getParent()) {
            if (ancestor.getFileName().toString().equals("dimensions")
                    && ancestor.relativize(directory).getNameCount() >= 2
                    && hasLockAndLevel(ancestor.getParent())) {
                return ancestor.getParent();
            }
        }
        return null;
    }

    public static boolean isReleased(Path root) {
        try {
            return isReleased(capture(List.of(root)));
        } catch (IOException | SecurityException failure) {
            return false;
        }
    }

    static boolean isReleased(List<Evidence> evidence) {
        if (evidence.isEmpty()) return false;
        var held = new ArrayList<FileChannel>();
        var owners = new LinkedHashSet<Path>();
        try {
            for (Evidence world : evidence) {
                if (!isSamePhysicalDirectory(world.directory()) || !isSamePhysicalDirectory(world.lockRoot())
                        || !world.directory().startsWith(world.lockRoot())) return false;
                owners.add(world.lockRoot());
            }
            // Hold every owning session.lock in the same sample. Never create a missing lock.
            for (Path owner : owners) {
                if (!hasLockAndLevel(owner)) return false;
                FileChannel channel = FileChannel.open(owner.resolve("session.lock"),
                        StandardOpenOption.WRITE, NOFOLLOW_LINKS);
                held.add(channel);
                if (channel.tryLock() == null) return false;
            }
            for (Path owner : owners) {
                if (!canWrite(owner.resolve("level.dat")) || !optionalFile(owner.resolve("level.dat_old"))
                        || !storageReleased(owner)
                        || !optionalDimension(owner.resolve("DIM-1"))
                        || !optionalDimension(owner.resolve("DIM1"))
                        || !dimensionTreeReleased(owner.resolve("dimensions"))) return false;
            }
            return true;
        } catch (IOException | DirectoryIteratorException | OverlappingFileLockException | SecurityException failure) {
            return false;
        } finally {
            for (FileChannel channel : held) {
                try { channel.close(); } catch (IOException ignored) {}
            }
        }
    }

    private static boolean hasLockAndLevel(Path root) {
        return Files.isRegularFile(root.resolve("session.lock"), NOFOLLOW_LINKS)
                && Files.isRegularFile(root.resolve("level.dat"), NOFOLLOW_LINKS);
    }

    private static boolean isSamePhysicalDirectory(Path path) throws IOException {
        return Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath().equals(path);
    }

    private static boolean optionalDimension(Path path) throws IOException {
        return Files.notExists(path, NOFOLLOW_LINKS) || Files.isDirectory(path, NOFOLLOW_LINKS) && storageReleased(path);
    }

    private static boolean storageReleased(Path dimension) throws IOException {
        for (String name : STORAGE) {
            if (!storageSample(dimension.resolve(name))) return false;
        }
        return true;
    }

    private static boolean dimensionTreeReleased(Path path) throws IOException {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return true;
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) return false;
        try (var children = Files.newDirectoryStream(path)) {
            for (Path child : children) {
                String name = child.getFileName().toString();
                if (STORAGE.contains(name)) {
                    if (!storageSample(child)) return false;
                } else if (!name.equals("data") && Files.isDirectory(child, NOFOLLOW_LINKS)) {
                    if (!dimensionTreeReleased(child)) return false;
                } else if (Files.isSymbolicLink(child)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean storageSample(Path directory) throws IOException {
        if (Files.notExists(directory, NOFOLLOW_LINKS)) return true;
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return false;
        try (var files = Files.newDirectoryStream(directory, "*.mca")) {
            var candidates = files.iterator();
            return !candidates.hasNext() || canWrite(candidates.next());
        }
    }

    private static boolean optionalFile(Path file) throws IOException {
        return Files.notExists(file, NOFOLLOW_LINKS) || canWrite(file);
    }

    private static boolean canWrite(Path path) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return false;
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE, NOFOLLOW_LINKS);
                var probe = channel.tryLock()) {
            return probe != null;
        }
    }
}
