package com.leafuke.minebackup.plugin.dedicated;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.leafuke.minebackup.plugin.interop.InteropWire;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.jar.JarFile;

/** Builds a classpath the child JVM can use without the Bukkit plugin loader. */
final class SidecarClasspath {
    private SidecarClasspath() {}

    static String resolve() throws IOException {
        Path plugin = physicalOrigin(DedicatedRestoreSidecar.class);
        verifyClasses(plugin, List.of(DedicatedRestoreSidecar.class, InteropWire.class));
        Path gson = physicalOrigin(Gson.class);
        verifyClasses(gson, List.of(Gson.class, JsonObject.class, JsonReader.class));
        return plugin.equals(gson) ? plugin.toString() : plugin + File.pathSeparator + gson;
    }

    private static Path physicalOrigin(Class<?> type) throws IOException {
        var source = type.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null
                || !source.getLocation().getProtocol().equalsIgnoreCase("file")) {
            throw new IOException("Missing physical sidecar classpath entry for " + type.getName());
        }
        try {
            Path path = Path.of(source.getLocation().toURI()).toRealPath();
            if (path.toString().indexOf(File.pathSeparatorChar) >= 0) {
                throw new IOException("Sidecar classpath contains a path separator");
            }
            return path;
        } catch (URISyntaxException | IllegalArgumentException failure) {
            throw new IOException("Invalid sidecar classpath", failure);
        }
    }

    private static void verifyClasses(Path origin, List<Class<?>> types) throws IOException {
        try (var archive = Files.isDirectory(origin) ? null
                : new JarFile(origin.toFile(), false, JarFile.OPEN_READ, Runtime.version())) {
            for (Class<?> type : types) {
                String entry = type.getName().replace('.', '/') + ".class";
                try (var loaded = type.getResourceAsStream("/" + entry);
                        var physical = openClass(origin, archive, entry)) {
                    if (loaded == null || physical == null
                            || !Arrays.equals(loaded.readAllBytes(), physical.readAllBytes())) {
                        throw new IOException("Sidecar classpath entry does not contain " + type.getName());
                    }
                }
            }
        }
    }

    private static InputStream openClass(Path origin, JarFile archive, String name) throws IOException {
        if (archive != null) {
            var entry = archive.getJarEntry(name);
            return entry == null ? null : archive.getInputStream(entry);
        }
        Path file = origin.resolve(name);
        return Files.isRegularFile(file) ? Files.newInputStream(file) : null;
    }
}
