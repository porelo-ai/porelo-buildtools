package org.fuin.porelo.release;

import java.io.IOException;
import java.io.PrintStream;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.fuin.porelo.release.Pin.PinDigest;
import org.jspecify.annotations.Nullable;

/**
 * Checks that everything naming the pinned version says the same thing.
 *
 * <p>Read from the filtered definition, the file the agent answers {@code describe} with - checking
 * the source template would prove nothing about the build. The digest is the one fact typed by
 * hand, and the one that needs the network.
 */
public final class CheckPin {

    /** Every pinned fact agrees. */
    public static final int AGREE = 0;

    private final PrintStream out;

    private final PrintStream err;

    private final Web web;

    private final Map<String, String> env;

    /**
     * A check that reports on two streams.
     *
     * @param out where each fact is reported
     * @param err where an unanswered check is explained
     * @param web where the published digest and license are read
     * @param env the environment, for a token
     */
    public CheckPin(PrintStream out, PrintStream err, Web web, Map<String, String> env) {
        this.out = Objects.requireNonNull(out, "out");
        this.err = Objects.requireNonNull(err, "err");
        this.web = Objects.requireNonNull(web, "web");
        this.env = Map.copyOf(env);
    }

    /**
     * Checks.
     *
     * @param pomFile the module's pom
     * @param definition the filtered definition, or null for where the build puts it
     * @param offline whether to skip the published digest
     * @return {@link #AGREE}, {@link Stop#REFUSED} when they disagree, {@link Stop#UNANSWERED} when
     *     it could not be checked
     */
    public int check(Path pomFile, @Nullable Path definition, boolean offline) {
        return check(pomFile, definition, offline, null);
    }

    /**
     * Checks the artifacts of one pin among several: the one whose digest the named pin's {@code
     * sha256} property holds and one for each further build under {@code also}, against that pin's
     * version and each one's own published digest.
     *
     * @param pomFile the module's pom
     * @param definition the filtered definition, or null for where the build puts it
     * @param offline whether to skip the published digest
     * @param pinName the pin, as {@code porelo.release.pin.<name>} declares it, or null for a
     *     definition with one artifact
     * @return {@link #AGREE}, {@link Stop#REFUSED} when they disagree, {@link Stop#UNANSWERED} when
     *     it could not be checked
     */
    public int check(
            Path pomFile, @Nullable Path definition, boolean offline, @Nullable String pinName) {
        final Report report = new Report(out);
        // With a named pin, only that pin and where the definition lies are read: an agent's own
        // release configuration set only to satisfy the reader would weaken the check beside it.
        final Pom pom;
        final @Nullable Release release;
        final String label;
        final Path filtered;
        final Release.@Nullable LicenseSource licenses;
        try {
            pom = Pom.read(pomFile);
            if (pinName == null) {
                release = Release.of(pom);
                label = release.agent();
                filtered = definition != null ? definition : release.filteredDefinition();
                licenses = release.licenses();
            } else {
                release = null;
                label = Pin.of(pom, pinName).label();
                filtered = definition != null ? definition : namedDefinition(pom);
                licenses = Release.licenseSource(pom);
            }
        } catch (Stop stop) {
            err.println(stop.getMessage());
            return stop.code();
        }
        if (!Files.isRegularFile(filtered)) {
            err.println(
                    filtered + " does not exist - build first, this reads what the build produced");
            return Stop.UNANSWERED;
        }
        final Pinned agent;
        try (Reader reader = Files.newBufferedReader(filtered)) {
            agent = Pinned.read(reader, filtered.toString());
        } catch (IOException | Pinned.Unreadable ex) {
            report.bad("cannot read " + filtered + ": " + ex.getMessage());
            return report.summary();
        }
        final String version = agent.version();
        final List<Selected> builds;
        try {
            builds = select(release, pom, agent, filtered, pinName);
        } catch (Stop stop) {
            report.bad(Objects.requireNonNullElse(stop.getMessage(), stop.toString()));
            return report.summary();
        }
        final Selected first = builds.getFirst();
        if (version == null || first.artifact().sha256() == null) {
            report.bad(
                    filtered
                            + " has no complete pinned artifact - version="
                            + (version != null)
                            + " artifacts="
                            + agent.artifacts().size());
            return report.summary();
        }
        out.println("== the pin, as " + filtered + " carries it ==");
        for (final Selected build : builds) {
            if (version.contains("${") || build.artifact().url().contains("${")) {
                report.bad(
                        build.name()
                                + "resource filtering did not run - the definition still reads '"
                                + version
                                + "'");
                return report.summary();
            }
        }
        report.ok("the definition installs " + label + " " + version);
        final String pinned = pom.optional(first.property());
        if (pinned == null) {
            report.bad("pom.xml declares no " + first.property());
        } else if (!pinned.equals(version)) {
            report.bad("pom.xml pins " + pinned + ", the definition installs " + version);
        } else {
            report.ok("pom.xml pins the same version");
        }
        for (final Selected build : builds) {
            if (!answered(report, build, version, offline, licenses)) {
                return Stop.UNANSWERED;
            }
        }
        return report.summary();
    }

    // Checks one build's address, digest and license; false when one of them could not be read.
    private boolean answered(
            Report report,
            Selected selected,
            String version,
            boolean offline,
            Release.@Nullable LicenseSource licenses) {
        final Pinned.Artifact artifact = selected.artifact();
        // A tag may carry a leading 'v', or the prefix the pin's tagged releases name ('rust-v'),
        // so '/18.1.13/' is not in the address and '/v18.1.13/' is.
        if (selected.tagPrefixes().stream()
                .anyMatch(prefix -> artifact.url().contains("/" + prefix + version + "/"))) {
            report.ok(selected.name() + "the download URL names it: " + artifact.url());
        } else {
            report.bad(
                    selected.name()
                            + "the download URL does not name "
                            + version
                            + ": "
                            + artifact.url());
        }

        if (offline) {
            out.println("  SKIP  the digest, --offline");
        } else {
            final Optional<String> published;
            try {
                published = selected.published().read(web, version, env);
            } catch (Stop stop) {
                if (stop.code() == Stop.UNANSWERED) {
                    out.println("  UNKNOWN  " + stop.getMessage());
                    err.println("Could not check the digest. This is not the same as 'it agrees'.");
                    return false;
                }
                report.bad(
                        selected.name()
                                + java.util.Objects.requireNonNullElse(
                                        stop.getMessage(), stop.toString()));
                return true;
            }
            if (published.isEmpty()) {
                out.println("  SKIP  the digest - this agent pins none that is published");
            } else if (!published.get().equals(artifact.sha256())) {
                report.bad(
                        selected.name()
                                + "the digest is not the one published for "
                                + version
                                + "\n          definition "
                                + artifact.sha256()
                                + "\n          published  "
                                + published.get());
            } else {
                report.ok(
                        selected.name()
                                + "the digest is the published one ("
                                + selected.source()
                                + ")");
            }
        }
        if (licenses != null && !offline) {
            final String declared;
            try {
                declared = licenses.license(web, version, env);
            } catch (Stop stop) {
                if (stop.code() == Stop.UNANSWERED) {
                    out.println("  UNKNOWN  " + stop.getMessage());
                    err.println(
                            "Could not check the license. This is not the same as 'it agrees'.");
                    return false;
                }
                report.bad(
                        selected.name()
                                + java.util.Objects.requireNonNullElse(
                                        stop.getMessage(), stop.toString()));
                return true;
            }
            if (artifact.license() == null) {
                report.bad(
                        selected.name()
                                + "the definition records no license; "
                                + version
                                + " declares '"
                                + declared
                                + "'");
            } else if (!artifact.license().equals(declared)) {
                report.bad(
                        selected.name()
                                + "the definition records '"
                                + artifact.license()
                                + "', "
                                + version
                                + " declares '"
                                + declared
                                + "'");
            } else {
                report.ok(
                        selected.name()
                                + "the license is the declared one: "
                                + declared
                                + " ("
                                + licenses.describe()
                                + ")");
            }
        }
        return true;
    }

    /** Where the published digest of the selected artifact is read. */
    @FunctionalInterface
    private interface Published {

        Optional<String> read(Web web, String version, Map<String, String> env) throws Stop;
    }

    /**
     * The artifact checked, the pom property holding its version, and where its digest is read.
     *
     * @param name what each finding opens with: nothing for the pin's first build, else its name
     * @param artifact the artifact
     * @param property the version's property
     * @param published where the published digest is read
     * @param source what the report calls that
     * @param tagPrefixes what a release's tag may carry before its version in the address
     */
    private record Selected(
            String name,
            Pinned.Artifact artifact,
            String property,
            Published published,
            String source,
            List<String> tagPrefixes) {}

    // One artifact is the agent's own pin; of several, the named pin's sha256 property says which.
    // Without porelo.release.definition, a module of named pins alone names its definition itself.
    private static Path namedDefinition(Pom pom) throws Stop {
        final String declared = pom.optional(Release.PREFIX + "definition");
        if (declared == null) {
            throw Stop.refused(
                    pom.file()
                            + " declares no "
                            + Release.PREFIX
                            + "definition; name the filtered definition with --definition");
        }
        return Release.filtered(pom, pom.root().resolve(declared));
    }

    private static List<Selected> select(
            @Nullable Release release,
            Pom pom,
            Pinned agent,
            Path filtered,
            @Nullable String pinName)
            throws Stop {
        if (pinName == null) {
            if (release == null) {
                throw new IllegalStateException("an agent's own pin is read through its release");
            }
            if (agent.artifacts().size() > 1) {
                throw Stop.refused(
                        filtered
                                + " pins "
                                + agent.artifacts().size()
                                + " artifacts; name the one to check with --pin, one of: "
                                + String.join(", ", pins(pom)));
            }
            if (agent.artifacts().isEmpty()) {
                throw Stop.refused(filtered + " pins no artifact");
            }
            return List.of(
                    new Selected(
                            "",
                            agent.artifacts().getFirst(),
                            Pom.PIN,
                            (web, version, env) -> release.digests().digest(web, version),
                            release.digests().describe(),
                            List.of("", "v")));
        }
        final Pin pin = Pin.of(pom, pinName);
        pin.atFloor(pin.pinned());
        final List<String> prefixes =
                pin.upstream() instanceof Release.Upstream.GithubReleases releases
                        ? List.of("", "v", releases.prefix())
                        : List.of("", "v");
        final List<Selected> builds = new ArrayList<>();
        final String called = "the pin " + pinName;
        builds.add(
                new Selected(
                        "",
                        carrying(agent, filtered, called, pin.heldDigest()),
                        pin.property(),
                        published(pin.digests()),
                        called + "'s published digest",
                        prefixes));
        for (final Pin.Also also : pin.also()) {
            final String build = called + "'s build " + also.key();
            builds.add(
                    new Selected(
                            build + ": ",
                            carrying(agent, filtered, build, pom.required(also.sha256())),
                            pin.property(),
                            published(also.digests()),
                            build + "'s published digest",
                            prefixes));
        }
        return builds;
    }

    private static Published published(PinDigest digests) {
        return (web, version, env) ->
                new PinResolver(web, env).artifact(digests, version).map(Pin.Artifact::sha256);
    }

    private static Pinned.Artifact carrying(
            Pinned agent, Path filtered, String build, String digest) throws Stop {
        final List<Pinned.Artifact> named = agent.withDigest(digest);
        if (named.size() != 1) {
            throw Stop.refused(
                    filtered
                            + " pins "
                            + named.size()
                            + " artifacts with "
                            + build
                            + "'s digest "
                            + digest
                            + "; exactly one must carry it");
        }
        return named.getFirst();
    }

    // The pins the pom declares, by name, for a refusal to offer.
    private static List<String> pins(Pom pom) {
        return pom.properties().keySet().stream()
                .map(String::valueOf)
                .filter(key -> key.startsWith(Pin.PREFIX) && key.endsWith(".property"))
                .map(key -> key.substring(Pin.PREFIX.length(), key.length() - ".property".length()))
                .sorted()
                .toList();
    }

    /** What one check found, so a checker holds no state between calls. */
    private static final class Report {

        private final PrintStream out;

        private int failures;

        Report(PrintStream out) {
            this.out = out;
        }

        void ok(String message) {
            out.println("  OK    " + message);
        }

        void bad(String message) {
            out.println("  FAIL  " + message);
            failures++;
        }

        int summary() {
            out.println();
            if (failures > 0) {
                out.println(
                        "STOP: "
                                + failures
                                + " of the pinned facts disagree. An image build would install"
                                + " something other than what this package advertises.");
                return Stop.REFUSED;
            }
            out.println("The pin agrees everywhere it is written.");
            return AGREE;
        }
    }
}
