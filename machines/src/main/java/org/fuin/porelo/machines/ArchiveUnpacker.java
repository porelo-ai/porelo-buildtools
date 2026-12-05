package org.fuin.porelo.machines;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Unpacks a pinned archive into a JDK's directory, without its first path component, as {@code tar
 * --strip-components=1} does: a zip here, a tar.gz by {@code tar}. A zip entry that would land
 * outside the directory is refused before anything is written.
 */
final class ArchiveUnpacker {

    private ArchiveUnpacker() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Unpacks a zip into a directory, without its first path component, as {@code tar
     * --strip-components=1} does.
     *
     * <p>Here rather than by a tool: Windows' {@code tar} is another program than Linux's, and this
     * one is tested where the build runs. Its digest was checked before, so the archive is the
     * pinned one; an entry leaving the directory is refused all the same.
     *
     * @param archive the zip
     * @param home where its contents go
     * @throws IOException if it cannot be read, or an entry would land outside {@code home}
     */
    static void unzip(Path archive, Path home) throws IOException {
        final Path root = home.toAbsolutePath().normalize();
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(archive.toFile())) {
            // Every entry judged before the first is written, so a refused archive leaves nothing.
            final List<? extends java.util.zip.ZipEntry> entries =
                    java.util.Collections.list(zip.entries());
            final Map<java.util.zip.ZipEntry, Path> targets = new java.util.LinkedHashMap<>();
            final java.util.Set<Path> files = new java.util.HashSet<>();
            for (final java.util.zip.ZipEntry entry : entries) {
                final Path target = target(archive, root, entry.getName());
                if (target == null) {
                    continue;
                }
                if (!directory(entry) && !files.add(target)) {
                    throw new IOException(
                            archive + " holds " + target + " twice; nothing was unpacked");
                }
                targets.put(entry, target);
            }
            for (final Map.Entry<java.util.zip.ZipEntry, Path> each : targets.entrySet()) {
                final java.util.zip.ZipEntry entry = each.getKey();
                final Path target = each.getValue();
                if (directory(entry)) {
                    Files.createDirectories(target);
                    continue;
                }
                Files.createDirectories(target.getParent());
                try (InputStream in = zip.getInputStream(entry)) {
                    Files.copy(in, target);
                }
            }
        }
    }

    // A directory written on Windows may end in a backslash, which ZipEntry does not count.
    private static boolean directory(java.util.zip.ZipEntry entry) {
        return entry.isDirectory() || entry.getName().endsWith("\\");
    }

    /**
     * Where an entry goes, without its first path component.
     *
     * <p>A backslash is read as the separator Windows takes it for; a drive's colon and a NUL,
     * which one system reads as a name and another does not, are refused outright.
     *
     * @return the target, or null for the top directory itself and a file beside it
     */
    private static @Nullable Path target(Path archive, Path root, String entry) throws IOException {
        final String name = entry.replace('\\', '/');
        if (name.indexOf(':') >= 0 || name.indexOf('\0') >= 0) {
            throw new IOException(archive + " holds " + entry + ", which no system reads alike");
        }
        final int slash = name.indexOf('/');
        final String stripped = slash < 0 ? "" : name.substring(slash + 1);
        if (stripped.isEmpty()) {
            return null;
        }
        final Path target = root.resolve(stripped).normalize();
        if (!target.startsWith(root) || target.equals(root)) {
            throw new IOException(archive + " holds " + entry + ", which leaves " + root);
        }
        return target;
    }

    // tar rather than a reader of our own: it is on every runner and every snapshot, and the recipe
    // the snapshots run unpacks the same archive with the same command.
    static void untar(Path archive, Path home) throws IOException {
        final Process tar =
                new ProcessBuilder(
                                "tar",
                                "-xzf",
                                archive.toString(),
                                "-C",
                                home.toString(),
                                "--strip-components=1")
                        .redirectErrorStream(true)
                        .start();
        final String said = new String(tar.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            if (tar.waitFor() != 0) {
                throw new IOException(
                        "could not unpack the JDK into " + home + ": " + said.strip());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while unpacking the JDK", ex);
        }
    }
}
