package org.fuin.porelo.machines;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code musl} command: installs the musl toolchain the hooks link against, or prints the
 * digests it pins.
 */
final class MuslCommand {

    private MuslCommand() {
        throw new UnsupportedOperationException("Utility class");
    }

    /** Runs an installer's text. */
    @FunctionalInterface
    interface Installer {

        /**
         * Runs it.
         *
         * @param script The installer.
         * @return Its exit code.
         * @throws IOException If it cannot be run.
         */
        int run(String script) throws IOException;
    }

    /**
     * Installs the musl toolchain the hooks link against, with the installer this build carries, or
     * prints the two digests it pins.
     *
     * <p>The one installer for every repository that builds the hooks, and the same one a snapshot
     * runs: a checkout that kept a copy of its own let the two drift. Where it installs is the
     * installer's own {@code MUSL_PREFIX}.
     *
     * @param args {@code musl}, or {@code musl --pins}.
     * @param complain Where a refusal goes.
     * @param say Where the digests go, one line each.
     * @param run Runs the installer's text with bash and returns its exit code.
     * @return The installer's exit code, 0 once the digests are printed, or 2 for an option it does
     *     not take.
     * @throws IOException If the installer cannot be run.
     */
    static int run(String[] args, Consumer<String> complain, Consumer<String> say, Installer run)
            throws IOException {
        if (args.length == 2 && "--pins".equals(args[1])) {
            pins(SnapshotRecipe.muslInstaller()).forEach(say);
            return 0;
        }
        if (args.length > 1) {
            complain.accept(
                    "musl takes only --pins, not "
                            + String.join(" ", List.of(args).subList(1, args.length))
                            + "; where it installs is MUSL_PREFIX in the"
                            + " environment (default ~/.local/opt)");
            return 2;
        }
        return run.run(SnapshotRecipe.muslInstaller());
    }

    /**
     * The two digests a musl installer pins, as the lines {@code musl --pins} prints.
     *
     * @param installer The installer's text.
     * @return {@code MUSL_SHA256=<hex>}, then {@code ZLIB_SHA256=<hex>}.
     * @throws IllegalStateException When the installer pins either not exactly once.
     */
    static List<String> pins(String installer) {
        final List<String> lines = new ArrayList<>();
        for (final String name : List.of("MUSL_SHA256", "ZLIB_SHA256")) {
            final Matcher found =
                    Pattern.compile("(?m)^" + name + "=([0-9a-f]{64})$").matcher(installer);
            if (!found.find()) {
                throw new IllegalStateException(
                        "the musl installer pins no " + name + "=<64 hex digits>");
            }
            final String digest = found.group(1);
            if (found.find()) {
                // The installer checks against the last one, a cache key would take the first.
                throw new IllegalStateException("the musl installer pins " + name + " twice");
            }
            lines.add(name + "=" + digest);
        }
        return List.copyOf(lines);
    }

    /**
     * Runs an installer's text with bash.
     *
     * @param script The installer.
     * @return Its exit code.
     * @throws IOException If it cannot be run.
     */
    static int runInBash(String script) throws IOException {
        // On standard input, so nothing is written to a file another account could swap before it
        // runs.
        final Process bash =
                new ProcessBuilder("bash", "-s")
                        .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
        try (java.io.OutputStream in = bash.getOutputStream()) {
            in.write(script.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        try {
            return bash.waitFor();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            bash.destroy();
            throw new IOException("interrupted while installing musl", ex);
        }
    }
}
