package org.fuin.porelo.release;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The state the shared files had before their last change, which a repository may still hold while
 * the copies move: whole, every file by its SHA-256, never mixed with the state porelo-release
 * carries.
 *
 * <p>The check reaches every repository with a snapshot, and the copies follow one repository at a
 * time, so no order of the pushes is free of a red check without it. It goes once every repository
 * holds the new state.
 */
final class SharedBefore {

    /** Every file of {@link CheckShared#FETCH}, with its SHA-256. */
    static final Map<String, String> FETCH =
            Map.ofEntries(
                    Map.entry(
                            "image/action.yml",
                            "9722aa7b9aba0f8e8d06eb28c4e882801fbb99579170f8d3bc00324403e3589f"),
                    Map.entry(
                            "mirrors/debian-security.list",
                            "f0e7111673a400087c9a40a9325732109322e0aa97eb628048fef332f70ee70f"),
                    Map.entry(
                            "mirrors/debian.list",
                            "5dc7b72b3654fcc279d64e0b9eb1937488c8e09aff8337bc0d7d421dc292c9b8"),
                    Map.entry(
                            "mirrors/fedora.list",
                            "e692b727aab68dd5b8435745e81bed6c66731a6ba20979779d400fab464ca195"),
                    Map.entry(
                            "mirrors/ubuntu-arm64.list",
                            "408cfaae4fa251b1860e6f37b60f8eba0a22b3b7f3a5bca5a350d992d1d34c06"),
                    Map.entry(
                            "mirrors/ubuntu.list",
                            "92632e9f00aa3a998fc2f815225ec5e32418fb9c5d69e1ae89e44fa22b9f53ab"),
                    Map.entry(
                            "packages/action.yml",
                            "6da3521c09a200e7de9cd31d09af58b412b2a832dd0362733ca4094da8a26fee"),
                    Map.entry(
                            "pinned.sh",
                            "74c365e03858ce3666f0d92f93f637c881850ef450dd6bcf6ab50c239a79f837"),
                    Map.entry(
                            "porelo-image.sh",
                            "5472e87b9c1ab10ad34a2bcfe2511f6fd71524e159ec1a2b101bad2b046d2263"),
                    Map.entry(
                            "porelo-packages.sh",
                            "f9cf108136e1c3140a61f0aa2da91e0b6b45bcf85bfcb1651757277d034b10ae"),
                    Map.entry(
                            "wrapper-dist.sh",
                            "0fab1322114fc330f183673742ae8ea277470f274657faa6e2f824a8661634c1"));

    private SharedBefore() {}

    /**
     * Whether a folder is the whole {@link CheckShared#FETCH} of the state before: each file there
     * with its digest, nothing else, no link.
     *
     * @param folder the folder
     * @return whether it is; false too when it cannot be read, which the check against the state
     *     carried then says
     */
    static boolean holdsFetch(Path folder) {
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        final Set<String> found = new HashSet<>();
        try (Stream<Path> held = Files.walk(folder)) {
            for (final Path path : held.filter(each -> !each.equals(folder)).toList()) {
                final String name = folder.relativize(path).toString().replace('\\', '/');
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    if (FETCH.keySet().stream().noneMatch(file -> file.startsWith(name + "/"))) {
                        return false;
                    }
                } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && sha256(Files.readAllBytes(path)).equals(FETCH.get(name))) {
                    found.add(name);
                } else {
                    return false;
                }
            }
        } catch (IOException | java.io.UncheckedIOException ex) {
            return false;
        }
        return found.equals(FETCH.keySet());
    }

    /**
     * The line that names what is still to be copied.
     *
     * @param held the folder or file in the state before
     * @param shared what porelo-buildtools calls it
     * @return the line
     */
    static String line(Path held, Object shared) {
        return "OLD   "
                + held
                + " is the shared "
                + shared
                + " before its last change; still to be copied from porelo-buildtools";
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("every Java has SHA-256", ex);
        }
    }
}
