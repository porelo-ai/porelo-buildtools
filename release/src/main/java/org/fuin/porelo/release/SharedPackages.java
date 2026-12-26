package org.fuin.porelo.release;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Holds a repository's copies of the job that moves its pinned distribution packages to the master
 * in porelo-buildtools' {@code .github/shared/packages}, by their SHA-256.
 *
 * <p>A repository with a {@code packages/<distribution>.list} must hold every copy; one with
 * neither a list nor a copy is not asked. A file that carries another repository's token is copied
 * whole, so no copy is changed on its own. While the copies move, the one before the last change is
 * taken too, by {@link SharedBefore}, and named as still to be copied.
 */
final class SharedPackages {

    /** Where a repository keeps its lists, from its root. */
    static final String LISTS = "packages";

    /** Where on the class path the master is. */
    static final String SHARED = "/org/fuin/porelo/release/packages/";

    /** Each copy's place in a repository, to its place in the master. */
    static final Map<Path, String> FILES =
            Map.of(
                    Path.of(".github", "workflows", "packages.yml"), "workflows/packages.yml",
                    Path.of(".github", "scripts", "package-list.sh"), "scripts/package-list.sh");

    private SharedPackages() {}

    /**
     * Whether a repository is asked for the copies.
     *
     * @param root the repository's root
     * @return whether it holds a list or one of the copies
     * @throws IOException when its lists cannot be read
     */
    static boolean concerns(Path root) throws IOException {
        for (final Path copy : FILES.keySet()) {
            if (Files.exists(root.resolve(copy), LinkOption.NOFOLLOW_LINKS)) {
                return true;
            }
        }
        final Path lists = root.resolve(LISTS);
        if (!Files.isDirectory(lists)) {
            return false;
        }
        try (DirectoryStream<Path> held = Files.newDirectoryStream(lists, "*.list")) {
            return held.iterator().hasNext();
        }
    }

    /**
     * Compares each copy with the master, when the repository is asked for them.
     *
     * @param root the repository's root
     * @param faults takes one line per copy that is missing, a link, no file or not the master
     * @param fine takes one line per copy that is the master
     * @throws IOException when a file or the master cannot be read
     */
    static void check(Path root, List<String> faults, List<String> fine) throws IOException {
        if (!concerns(root)) {
            return;
        }
        for (final Path copy : FILES.keySet().stream().sorted().toList()) {
            final Path file = root.resolve(copy);
            final String master = ".github/shared/packages/" + FILES.get(copy);
            if (Files.isSymbolicLink(file)) {
                faults.add(file + ": a link; the repository carries a copy of " + master);
            } else if (!Files.exists(file)) {
                faults.add(
                        file
                                + ": missing; a repository with a packages/*.list carries"
                                + " porelo-buildtools' "
                                + master);
            } else if (!Files.isRegularFile(file)) {
                faults.add(file + ": no file; the repository carries a copy of " + master);
            } else {
                final String shared = sha256(master(copy));
                final String got = sha256(Files.readAllBytes(file));
                if (shared.equals(got)) {
                    fine.add("OK    " + file + " is the shared " + master);
                } else if (got.equals(SharedBefore.PACKAGES.get(copy))) {
                    fine.add(SharedBefore.line(file, master));
                } else {
                    faults.add(
                            file
                                    + ": differs from porelo-buildtools' "
                                    + master
                                    + ": shared sha256 "
                                    + shared
                                    + ", got "
                                    + got
                                    + "; the file is copied whole, never changed in one copy");
                }
            }
        }
    }

    /**
     * Returns the master of one copy, as this tool carries it.
     *
     * @param copy one of {@link #FILES}
     * @return its bytes
     * @throws IOException when it is not on the class path or cannot be read
     */
    static byte[] master(Path copy) throws IOException {
        final String resource = SHARED + FILES.get(copy);
        try (InputStream in = SharedPackages.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException(resource + " is not on the class path");
            }
            return in.readAllBytes();
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
