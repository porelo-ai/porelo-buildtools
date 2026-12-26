package org.fuin.porelo.release;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.pinned.PinnedRetry;

/**
 * The uploads and calls of a Publish job, the one helper every repository takes in place of a copy
 * of {@code artifactory.sh}: {@code put}, {@code api}, {@code ping}, {@code unreleased} and {@code
 * left}.
 *
 * <p>The token comes from the job's environment into this process and goes only into the {@code
 * Authorization} header of calls to the platform: never on a command line, into a file or into a
 * log; {@code unreleased} and {@code left} need none. What did not answer, or answered a 5xx, is
 * asked again by {@link PinnedRetry}'s pauses and deadline; an upload sends the same bytes each
 * time, so asking again changes nothing twice. Anything else fails at once.
 */
final class ArtifactoryCommand {

    static final String USAGE =
            "artifactory put FILE REPOSITORY/PATH[/] [KEY=VALUE[;KEY=VALUE...]]"
                    + " | artifactory api GET|PUT|POST|DELETE|PATCH /PATH | artifactory ping | artifactory unreleased FILE..."
                    + " | artifactory left FILE REPOSITORY/PATH[/] [FILE REPOSITORY/PATH[/]]...";

    private static final String UNRELEASED = "unreleased";

    private static final String LEFT = "left";

    /** The calls that read what everybody may, and so need no token. */
    static final Set<String> TOKENLESS = Set.of(UNRELEASED, LEFT);

    private static final Set<String> METHODS = Set.of("GET", "PUT", "POST", "DELETE", "PATCH");

    private static final String NAME = "[A-Za-z0-9][A-Za-z0-9._-]*";

    /** A segment of a target: what a file name holds, never a character a URI must escape. */
    private static final String SEGMENT = "[A-Za-z0-9._+~@,=-]+";

    private static final String PROPERTY = "[A-Za-z0-9._-]+=[A-Za-z0-9._+~:@,-]+";

    /** A segment of a REST path, percent escapes allowed but none of a dot or a slash. */
    private static final String API_SEGMENT =
            "(?:[A-Za-z0-9._~!$'()*+,:@=-]|%(?![2][EeFf])[0-9A-Fa-f]{2})+";

    private static final String API_QUERY = "(?:[A-Za-z0-9._~!$'()*+,:@=/?&-]|%[0-9A-Fa-f]{2})*";

    /** How a wait between attempts is spent, and the clock the deadline is kept by. */
    interface Pause {

        /**
         * Waits.
         *
         * @param time how long
         * @throws InterruptedException if interrupted
         */
        void of(Duration time) throws InterruptedException;

        /**
         * The time now, on a clock that only counts up.
         *
         * @return a point on it; only the time between two counts
         */
        default Instant now() {
            return Instant.EPOCH.plusNanos(System.nanoTime());
        }
    }

    /** A call that may be asked again. */
    interface Call<T> {

        /**
         * Makes the call once.
         *
         * @return its answer
         * @throws IOException when it failed
         */
        T run() throws IOException;
    }

    private final Artifactory artifactory;

    private final PrintStream out;

    private final PrintStream err;

    private final Pause pause;

    /** The facts of a package file. */
    @FunctionalInterface
    interface Fields {

        /**
         * One field of a package's control file.
         *
         * @param deb the package
         * @param field its name
         * @return its value
         * @throws IOException when the file is no package
         */
        String of(Path deb, String field) throws IOException;
    }

    private final Fields fields;

    ArtifactoryCommand(Artifactory artifactory, PrintStream out, PrintStream err, Pause pause) {
        this(
                artifactory,
                out,
                err,
                pause,
                (deb, field) -> Tools.run("dpkg-deb", "-f", deb.toString(), field));
    }

    ArtifactoryCommand(
            Artifactory artifactory, PrintStream out, PrintStream err, Pause pause, Fields fields) {
        this.artifactory = artifactory;
        this.out = out;
        this.err = err;
        this.pause = pause;
        this.fields = fields;
    }

    /**
     * Whether the arguments are one of the calls, before anything is asked.
     *
     * @param args the arguments after {@code artifactory}
     * @return whether they fit {@link #USAGE}
     */
    static boolean fits(List<String> args) {
        if (args.isEmpty()) {
            return false;
        }
        return switch (args.getFirst()) {
            case "put" ->
                    (args.size() == 3 || args.size() == 4)
                            && isTarget(args.get(2))
                            && (args.size() == 3
                                    || args.get(3).matches(PROPERTY + "(;" + PROPERTY + ")*"));
            case "api" ->
                    args.size() == 3 && METHODS.contains(args.get(1)) && isApiPath(args.get(2));
            case "ping" -> args.size() == 1;
            case UNRELEASED -> args.size() > 1;
            case LEFT -> args.size() > 1 && args.size() % 2 == 1;
            default -> false;
        };
    }

    /**
     * Whether a REST path stays under {@code /artifactory}: segments without {@code .} or {@code
     * ..}, no empty one, nothing a URI must escape, a query at the end.
     */
    private static boolean isApiPath(String path) {
        final int query = path.indexOf('?');
        final String segments = query < 0 ? path : path.substring(0, query);
        if (!segments.matches("(/" + API_SEGMENT + ")+/?")
                || (query >= 0 && !path.substring(query + 1).matches(API_QUERY))) {
            return false;
        }
        return noDotSegment(segments.substring(1));
    }

    /**
     * Whether a target names a file in a repository: segments of a file name's characters, no
     * {@code .} or {@code ..}, a trailing {@code /} for the file's own name.
     */
    static boolean isTarget(String target) {
        return target.matches(NAME + "(/" + SEGMENT + ")+/?") && noDotSegment(target);
    }

    private static boolean noDotSegment(String path) {
        for (String segment : path.split("/", -1)) {
            if (segment.equals("..") || segment.equals(".")) {
                return false;
            }
        }
        return true;
    }

    /**
     * Runs one call.
     *
     * @param args arguments that {@link #fits}
     * @return 0 when it was done; {@link Stop#REFUSED} when Artifactory refused it, a file is
     *     missing, a package is released already or a published file has other bytes; {@link
     *     Stop#UNANSWERED} when Artifactory did not answer within the rule, or an index or a
     *     published file stays unread
     */
    int run(List<String> args) {
        try {
            switch (args.getFirst()) {
                case "put" -> put(args);
                case UNRELEASED -> {
                    return unreleased(args.subList(1, args.size()));
                }
                case LEFT -> {
                    return left(args.subList(1, args.size()));
                }
                case "api" -> {
                    final byte[] body =
                            retried(
                                    args.get(1) + " " + args.get(2),
                                    () -> artifactory.call(args.get(1), args.get(2)));
                    out.write(body);
                    out.flush();
                }
                default -> {
                    final String answer =
                            new String(
                                            retried(
                                                    "ping",
                                                    () ->
                                                            artifactory.call(
                                                                    "GET", "/api/system/ping")),
                                            StandardCharsets.UTF_8)
                                    .strip();
                    if (!answer.equals("OK")) {
                        err.println(
                                "::error::Artifactory's ping answered '" + answer + "', not OK");
                        return Stop.REFUSED;
                    }
                    out.println("  OK    Artifactory answers, and the token is accepted");
                }
            }
            return 0;
        } catch (Stop ex) {
            err.println("::error::" + ex.getMessage());
            return ex.code();
        } catch (Artifactory.Unanswered ex) {
            err.println("::error::" + ex.getMessage());
            return Stop.UNANSWERED;
        } catch (IOException ex) {
            err.println("::error::" + ex.getMessage());
            // Stopped from outside, not refused by Artifactory.
            return Thread.currentThread().isInterrupted() ? Stop.UNANSWERED : Stop.REFUSED;
        }
    }

    /** Whether none of the packages is in the releases index of its architecture. */
    private int unreleased(List<String> files) throws Stop, IOException {
        // By architecture, since two architectures' packages may bear one file name.
        final Map<String, List<String>> listedBy = new LinkedHashMap<>();
        for (String file : files) {
            final Path deb = Path.of(file);
            final String architecture = fields.of(deb, "Architecture").strip();
            if (!DebianReleases.ARCHITECTURES.contains(architecture)) {
                throw Stop.refused(
                        file + " is for '" + architecture + "', none of amd64, arm64 and all");
            }
            final String name = fields.of(deb, "Package").strip();
            if (!name.matches("[a-z0-9][a-z0-9+.-]+")) {
                throw Stop.refused(file + " names no package: '" + name + "'");
            }
            listedBy.computeIfAbsent(DebianReleases.indexOf(architecture), key -> new ArrayList<>())
                    .add(PruneSnapshots.POOL + "/" + name + "/" + deb.getFileName());
        }
        final DebianReleases releases =
                new DebianReleases(
                        architecture -> {
                            try {
                                return retried(
                                        "the releases index",
                                        () ->
                                                artifactory.debianPackages(
                                                        PruneSnapshots.DEB,
                                                        PruneSnapshots.RELEASES,
                                                        architecture));
                            } catch (IOException ex) {
                                throw Stop.unanswered(
                                        "the releases index of "
                                                + architecture
                                                + " stays unread: "
                                                + ex.getMessage(),
                                        ex);
                            }
                        });
        // Always amd64's too: it is always there, so a wrong address never reads as "no arm64 yet".
        if (releases.of("amd64").isEmpty()) {
            throw Stop.unanswered("the releases index of amd64 is empty");
        }
        int released = 0;
        for (Map.Entry<String, List<String>> of : listedBy.entrySet()) {
            for (String file : of.getValue()) {
                if (releases.of(of.getKey()).contains(file)) {
                    err.println("::error::" + file + " is released already for " + of.getKey());
                    released++;
                }
            }
        }
        if (released > 0) {
            return Stop.REFUSED;
        }
        out.println("  OK    not released yet: " + String.join(" ", files));
        return 0;
    }

    /** Prints the files of a release that are not published yet, all of them asked first. */
    private int left(List<String> pairs) throws Stop, IOException {
        final List<String> targets = new ArrayList<>();
        for (int i = 0; i < pairs.size(); i += 2) {
            if (!isTarget(pairs.get(i + 1))) {
                throw Stop.refused("'" + pairs.get(i + 1) + "' is no target");
            }
            final Path file = Path.of(pairs.get(i));
            final String target = targetOf(file, pairs.get(i + 1));
            if (targets.contains(target)) {
                throw Stop.refused(
                        target + " is named twice, so one file would replace the other there");
            }
            if (Files.size(file) == 0) {
                throw Stop.refused("'" + file + "' is empty");
            }
            targets.add(target);
        }
        final List<String> left = new ArrayList<>();
        int others = 0;
        for (int i = 0; i < targets.size(); i++) {
            final String file = pairs.get(2 * i);
            final String target = targets.get(i);
            final Optional<String> published = published(target);
            if (published.isEmpty()) {
                left.add(file);
            } else if (Artifactory.Http.digest(Path.of(file), "SHA-256").equals(published.get())) {
                err.println("  OK    published already with the same bytes: " + target);
            } else {
                err.println(
                        "::error::"
                                + target
                                + " is published already with other bytes than "
                                + file);
                others++;
            }
        }
        if (others > 0) {
            throw Stop.refused(
                    "nothing published is replaced. A release that broke off is finished by"
                            + " 'Re-run failed jobs' of its own run, which uploads the packages"
                            + " that run built; 'Re-run all jobs' builds others, with other bytes");
        }
        if (left.isEmpty()) {
            throw Stop.refused("every file of this release is published already");
        }
        left.forEach(out::println);
        // A print stream swallows a full disk, and a list cut short would end as a whole release.
        if (out.checkError()) {
            throw new IOException("the list of files still to be uploaded was not written whole");
        }
        return 0;
    }

    /** The SHA-256 of what is published at a target, or empty when nothing is. */
    private Optional<String> published(String target) throws Stop {
        try {
            return retried("GET " + target, () -> artifactory.sha256(target));
        } catch (IOException ex) {
            // A 403 says as little about whether the file is there as no answer does.
            throw Stop.unanswered(
                    "whether " + target + " is published stays unknown: " + ex.getMessage(), ex);
        }
    }

    /** Where a file goes: the target given, with the file's own name after a trailing slash. */
    private static String targetOf(Path file, String given) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("no file '" + file + "' to upload");
        }
        final String target =
                given.endsWith("/") ? given + String.valueOf(file.getFileName()) : given;
        if (!isTarget(target) || target.endsWith("/")) {
            throw new IOException(
                    "'" + target + "' is no target: the file's name holds a character it cannot");
        }
        return target;
    }

    private void put(List<String> args) throws IOException {
        final Path file = Path.of(args.get(1));
        final String target = targetOf(file, args.get(2));
        final String properties = args.size() == 4 ? args.get(3) : "";
        retried(
                "PUT " + target,
                () -> {
                    artifactory.upload(target, file, properties);
                    return Boolean.TRUE;
                });
        out.println("  put   " + target);
    }

    /**
     * Makes a call, asked again by the pinned rule while Artifactory does not answer.
     *
     * @param <T> what it answers
     * @param what the call, for what is said
     * @param call the call
     * @return its answer
     * @throws IOException when it was refused, or not answered within the rule
     */
    <T> T retried(String what, Call<T> call) throws IOException {
        final Instant start = pause.now();
        for (int attempt = 1; ; attempt++) {
            try {
                return call.run();
            } catch (Artifactory.Unanswered ex) {
                final Duration elapsed = Duration.between(start, pause.now());
                final Optional<Duration> next = PinnedRetry.pauseAfter(attempt, elapsed);
                if (next.isEmpty()) {
                    throw new Artifactory.Unanswered(
                            ex.getMessage()
                                    + "; given up after "
                                    + attempt
                                    + " of at most "
                                    + PinnedRetry.attempts()
                                    + " attempts in "
                                    + Math.max(0, elapsed.toSeconds())
                                    + " s",
                            ex);
                }
                err.println(
                        "::warning::"
                                + ex.getMessage()
                                + " on attempt "
                                + attempt
                                + " of "
                                + PinnedRetry.attempts()
                                + "; trying again in "
                                + next.get().toSeconds()
                                + " s");
                try {
                    pause.of(next.get());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(
                            "interrupted while waiting to ask again: " + what, interrupted);
                }
            }
        }
    }
}
