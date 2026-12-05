package org.fuin.porelo.machines;

import java.io.IOException;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The {@code jdk} command: installs the pinned GraalVM, for a build job that is not on one of the
 * snapshots.
 */
final class JdkCommand {

    private JdkCommand() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Installs the pinned GraalVM, for a build job that is not on one of the snapshots.
     *
     * @param args The command line.
     * @param complain Where a refusal goes.
     * @param env The environment: {@code RUNNER_TEMP}, {@code GITHUB_ENV}, {@code GITHUB_PATH}.
     * @param download Where the archive is fetched from.
     * @return An exit code.
     * @throws IOException If it cannot be installed.
     */
    static int run(
            String[] args,
            Consumer<String> complain,
            Map<String, String> env,
            PinnedDownload.Download download)
            throws IOException {
        return run(args, complain, env, download, download);
    }

    /**
     * Installs the pinned GraalVM, fetching the mirror its own way.
     *
     * @param args The command line.
     * @param complain Where a refusal goes.
     * @param env The environment: {@code RUNNER_TEMP}, {@code GITHUB_ENV}, {@code GITHUB_PATH},
     *     {@code PORELO_PINNED_MIRROR}.
     * @param download Where the archive is fetched from at its pinned address.
     * @param mirror How the mirror is fetched from.
     * @return An exit code.
     * @throws IOException If it cannot be installed.
     */
    static int run(
            String[] args,
            Consumer<String> complain,
            Map<String, String> env,
            PinnedDownload.Download download,
            PinnedDownload.Download mirror)
            throws IOException {
        final PinnedJdk.Platform platform;
        try {
            platform = PinnedJdk.Platform.running();
        } catch (IOException ex) {
            complain.accept(ex.getMessage());
            return 2;
        }
        return run(args, complain, env, download, mirror, platform);
    }

    /**
     * Installs the pinned GraalVM of a given system.
     *
     * @param args The command line.
     * @param complain Where a refusal goes.
     * @param env The environment: {@code RUNNER_TEMP}, {@code GITHUB_ENV}, {@code GITHUB_PATH}.
     * @param download Where the archive is fetched from.
     * @param platform The system whose archive is installed.
     * @return An exit code.
     * @throws IOException If it cannot be installed.
     */
    static int run(
            String[] args,
            Consumer<String> complain,
            Map<String, String> env,
            PinnedDownload.Download download,
            PinnedJdk.Platform platform)
            throws IOException {
        return run(args, complain, env, download, download, platform);
    }

    /**
     * Installs the pinned GraalVM of a given system, fetching the mirror its own way.
     *
     * @param args The command line.
     * @param complain Where a refusal goes.
     * @param env The environment: {@code RUNNER_TEMP}, {@code GITHUB_ENV}, {@code GITHUB_PATH},
     *     {@code PORELO_PINNED_MIRROR}.
     * @param download Where the archive is fetched from at its pinned address.
     * @param mirrorDownload How the mirror is fetched from.
     * @param platform The system whose archive is installed.
     * @return An exit code.
     * @throws IOException If it cannot be installed.
     */
    static int run(
            String[] args,
            Consumer<String> complain,
            Map<String, String> env,
            PinnedDownload.Download download,
            PinnedDownload.Download mirrorDownload,
            PinnedJdk.Platform platform)
            throws IOException {
        String into = null;
        String cache = null;
        boolean github = false;
        boolean digest = false;
        final Options options = new Options(args);
        while (options.next()) {
            switch (options.name()) {
                case "--into" -> into = options.value();
                case "--cache" -> {
                    // A blank one would be the working directory, and the archive would land in the
                    // tree.
                    final String next = options.peek();
                    if (next == null || next.isBlank() || next.startsWith("--")) {
                        complain.accept("--cache needs the directory the archive is kept in");
                        return 2;
                    }
                    cache = options.value();
                }
                case "--github" -> github = true;
                // The key a CI cache keeps the archive under, before anything is fetched.
                case "--print-sha256" -> digest = true;
                default -> {
                    complain.accept("unknown option: " + options.name());
                    return 2;
                }
            }
        }
        final SnapshotRecipe.Contents contents = SnapshotRecipe.Contents.pinned();
        if (digest) {
            System.out.println(platform.sha256(contents));
            return 0;
        }
        if (into == null) {
            final String temp = env.get("RUNNER_TEMP");
            if (temp == null || temp.isBlank()) {
                complain.accept(
                        "jdk needs --into <dir> outside a GitHub job, which has no RUNNER_TEMP");
                return 2;
            }
            into =
                    java.nio.file.Path.of(temp, "porelo-graalvm-" + contents.graalvmVersion())
                            .toString();
        }
        final String envFile = env.get("GITHUB_ENV");
        final String pathFile = env.get("GITHUB_PATH");
        if (github && (envFile == null || pathFile == null)) {
            // Refused before the download: a JDK installed and then not exported is a job that goes
            // on with whatever java the runner had, which is the thing this exists to end.
            complain.accept(
                    "--github needs GITHUB_ENV and GITHUB_PATH, which only a GitHub job sets");
            return 2;
        }
        final java.net.URI mirror;
        try {
            mirror = PinnedJdk.mirror(env);
        } catch (IOException ex) {
            complain.accept(ex.getMessage());
            return 2;
        }
        final PinnedJdk.Installed installed =
                PinnedJdk.install(
                        contents,
                        platform,
                        java.nio.file.Path.of(into),
                        download,
                        mirror == null ? null : new PinnedJdk.Mirror(mirror, mirrorDownload),
                        cache == null ? null : java.nio.file.Path.of(cache),
                        Thread::sleep,
                        System.err::println);
        if (github) {
            PinnedJdk.exportTo(
                    installed, java.nio.file.Path.of(envFile), java.nio.file.Path.of(pathFile));
        }
        System.out.println(
                "GraalVM "
                        + installed.version()
                        + " in "
                        + installed.home()
                        + ", from "
                        + installed.source()
                        + ", checked against "
                        + platform.sha256(contents)
                        + (github ? "; JAVA_HOME and PATH set for the rest of the job" : ""));
        return 0;
    }
}
