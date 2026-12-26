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
 * A second state of the shared files, which a repository may hold beside the one porelo-release
 * carries while the copies move: whole, every file by its SHA-256, never mixed with the other. Here
 * it is the state after the files' next change.
 *
 * <p>The check reaches every repository with a snapshot, and the copies follow one repository at a
 * time, so no order of the pushes is free of a red check without it. The state is taken before the
 * files themselves change, so the change is checked by a porelo-release that knows it. It goes once
 * every repository holds the new state.
 */
final class SharedOther {

    /** Every file of {@link CheckShared#FETCH}, with its SHA-256. */
    static final Map<String, String> FETCH =
            Map.ofEntries(
                    Map.entry(
                            "image/action.yml",
                            "6ff31837c0b9caa9805017b3c6ffe849257b99f6520f4c47405aabd69ab52039"),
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
                            "7708684ac3bfbcb21fbab4ee208b6b7587137b358f11349de9cd291c704bb637"),
                    Map.entry(
                            "pinned.sh",
                            "95a23ba3f5e35fb158b1c2075308a0501081e923476166fe5638fe41e2a947fe"),
                    Map.entry(
                            "porelo-image.sh",
                            "fbaec480ba77640b6e8afa1b7dc4b916b8c19eff1309dd4ff3985169f0eacc22"),
                    Map.entry(
                            "porelo-packages.sh",
                            "51ce5ad94acc5cbc14dceafea067513ee168bc50d6a5b33ef6c9f77e92bc1916"),
                    Map.entry(
                            "wrapper-dist.sh",
                            "f083087120a1b5782b35d8b9228861c2304ebbdd1e6713ecb97fd5078804ff15"));

    private SharedOther() {}

    /**
     * Whether a folder is the whole {@link CheckShared#FETCH} of the second state: each file there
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
     * The line that says a folder already holds the next state.
     *
     * @param held the folder in that state
     * @param shared what porelo-buildtools calls it
     * @return the line
     */
    static String line(Path held, Object shared) {
        return "NEXT  " + held + " is the shared " + shared + " after its next change";
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("every Java has SHA-256", ex);
        }
    }
}
