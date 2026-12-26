package org.fuin.porelo.release;

import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** The commands that talk to Artifactory, with the arguments each takes. */
final class ArtifactoryRegistryCommands {

    private static final String PRUNE_FOLDERS_USAGE = "prune-folders [--delete]";

    private static final String PRUNE_USAGE = "prune-snapshots --probe NAME [--delete]";

    private ArtifactoryRegistryCommands() {
        throw new UnsupportedOperationException("Utility class");
    }

    static int pruneFolders(List<String> rest, Invocation call) {
        final Options options = Options.parse(rest, Set.of(), Set.of("--delete"));
        if (options == null || !options.positional().isEmpty()) {
            return Usage.print(call.err(), PRUNE_FOLDERS_USAGE);
        }
        final Artifactory artifactory = artifactoryOf("prune-folders", call.env(), call.err());
        if (artifactory == null) {
            return Stop.UNANSWERED;
        }
        return new PruneFolders(artifactory, call.out(), call.err())
                .run(options.flag("--delete"), java.time.Instant.now());
    }

    static int pruneSnapshots(List<String> rest, Invocation call) {
        final Options options = Options.parse(rest, Set.of("--probe"), Set.of("--delete"));
        final String probe = options == null ? null : options.value("--probe");
        if (options == null
                || !options.positional().isEmpty()
                || probe == null
                || !probe.matches("[A-Za-z0-9][A-Za-z0-9.-]*")) {
            return Usage.print(call.err(), PRUNE_USAGE);
        }
        final Artifactory artifactory = artifactoryOf("prune-snapshots", call.env(), call.err());
        if (artifactory == null) {
            return Stop.UNANSWERED;
        }
        return new PruneSnapshots(
                        artifactory, call.out(), call.err(), duration -> Thread.sleep(duration))
                .run(options.flag("--delete"), java.time.Instant.now(), probe);
    }

    /**
     * Artifactory as the job's {@code JF_URL} and {@code JF_ACCESS_TOKEN} name it.
     *
     * @param command whose call, for what is said
     * @param env the job's environment
     * @param err where a refusal goes, never with the token
     * @return the client, or {@code null} when the two are missing or not of their form
     */
    static Artifactory.@Nullable Http artifactoryOf(
            String command, Map<String, String> env, PrintStream err) {
        final String url = platformOf(command, env, err);
        final String token = env.getOrDefault("JF_ACCESS_TOKEN", "");
        if (url == null) {
            return null;
        }
        if (token.isBlank()) {
            err.println(command + ": JF_ACCESS_TOKEN is not set");
            return null;
        }
        // The JDK names a header value it refuses in its exception, the token with it.
        if (!token.matches("[\\x21-\\x7e]+")) {
            err.println(command + ": JF_ACCESS_TOKEN holds a character a header cannot carry");
            return null;
        }
        return (Artifactory.Http) Artifactory.overHttp(URI.create(url), token);
    }

    /** The job's {@code JF_URL}, or {@code null}, said, when it is not of its form. */
    private static @Nullable String platformOf(
            String command, Map<String, String> env, PrintStream err) {
        final String url = env.getOrDefault("JF_URL", "");
        if (!plainPlatform(url)) {
            // The address is not repeated when it may carry a password.
            err.println(
                    command
                            + ": JF_URL must be the platform's https address, without /artifactory;"
                            + (url.contains("@") ? "" : " it is '" + url + "'"));
            return null;
        }
        return url;
    }

    /** An https address with a host name, and no user, query or fragment, outside /artifactory. */
    private static boolean plainPlatform(String url) {
        if (!url.startsWith("https://") || url.replaceAll("/+$", "").endsWith("/artifactory")) {
            return false;
        }
        try {
            final URI address = new URI(url);
            return address.getHost() != null
                    && address.getRawUserInfo() == null
                    && address.getRawQuery() == null
                    && address.getRawFragment() == null;
        } catch (java.net.URISyntaxException ex) {
            return false;
        }
    }

    static int artifactory(List<String> rest, Invocation call) {
        if (!ArtifactoryCommand.fits(rest)) {
            return Usage.print(call.err(), ArtifactoryCommand.USAGE);
        }
        if (rest.getFirst().equals(ArtifactoryCommand.UNRELEASED)) {
            // Asked without the token, even where one is in reach: everybody may read the index.
            final String url = platformOf("artifactory", call.env(), call.err());
            if (url == null) {
                return Stop.UNANSWERED;
            }
            return new ArtifactoryCommand(
                            Artifactory.overHttp(URI.create(url), ""),
                            call.out(),
                            call.err(),
                            Thread::sleep)
                    .run(rest);
        }
        final Artifactory artifactory = artifactoryOf("artifactory", call.env(), call.err());
        if (artifactory == null) {
            return Stop.UNANSWERED;
        }
        return new ArtifactoryCommand(artifactory, call.out(), call.err(), Thread::sleep).run(rest);
    }

    static int pinnedMirror(List<String> rest, Invocation call) {
        final PrintStream out = call.out();
        final PrintStream err = call.err();
        final Map<String, String> env = call.env();
        if (rest.size() > 1 || (rest.size() == 1 && rest.getFirst().startsWith("--"))) {
            return Usage.print(err, PinnedMirror.USAGE);
        }
        final Path root = Path.of(rest.isEmpty() ? "." : rest.getFirst());
        final Downloads.Pins pins;
        try {
            pins = PinnedMirror.collect(root);
        } catch (Stop ex) {
            err.println("::error::pinned-mirror: " + ex.getMessage());
            return ex.code();
        }
        final Artifactory artifactory = artifactoryOf("pinned-mirror", env, err);
        if (artifactory == null) {
            return Stop.UNANSWERED;
        }
        return Downloads.copy(
                pins,
                PinnedMirror.of(
                        artifactory,
                        call.web().askedAgain(Thread::sleep, err::println),
                        out,
                        err,
                        Thread::sleep),
                new RegistryMirror(
                        URI.create(env.getOrDefault("JF_URL", "")),
                        env.getOrDefault("JF_ACCESS_TOKEN", ""),
                        RegistryMirror.script(root),
                        env,
                        scratch(env),
                        new ArtifactoryCommand(artifactory, out, err, Thread::sleep),
                        out,
                        err));
    }

    /** Where an image is unpacked: the runner's temporary folder, which has the room, when set. */
    private static java.nio.file.@Nullable Path scratch(Map<String, String> env) {
        final String temp = env.getOrDefault("RUNNER_TEMP", "");
        return temp.isBlank() ? null : Path.of(temp);
    }
}
