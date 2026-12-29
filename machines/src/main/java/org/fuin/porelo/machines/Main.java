package org.fuin.porelo.machines;

import java.io.IOException;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The command line, for the parts of this a workflow calls directly.
 *
 * <p>This only picks the command; each command class reads its own options and runs.
 *
 * <p>{@code lease} is the one command that rents a machine and leaves it running, which leaves the
 * deleting to whoever remembers - the failure this whole module exists to make structural - so
 * {@code sweep --mine} deletes what it rented. Callers that need a machine for a bounded time hold
 * a {@link Lease} for as long as they need it.
 */
public final class Main {

    private Main() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Runs a command.
     *
     * @param args {@code sweep} with {@code --mine}, {@code --from <file>}, {@code --now}, {@code
     *     --including-in-use} or nothing, which lists what would go; or another command.
     */
    public static void main(String[] args) {
        try {
            System.exit(
                    run(
                            args,
                            COMPLAIN,
                            () ->
                                    Machines.setup(
                                            Environment.apiToken(System.getenv()),
                                            Environment.runId(
                                                    System.getenv("GITHUB_RUN_ID"),
                                                    System.getenv("PORELO_CI_LEG")))));
        } catch (IOException | IllegalStateException | IllegalArgumentException ex) {
            // The refusals this code makes on purpose - a missing token, an API that said no.
            // Anything else is a fault here and keeps its stack trace, because a one-line message
            // for a NullPointerException hides the only useful thing about it.
            COMPLAIN.accept(ex.getMessage());
            System.exit(1);
        }
    }

    static int run(String[] args, Consumer<String> complain, Supplier<Machines> open)
            throws IOException {
        return run(args, complain, System.getenv(), open);
    }

    static int run(
            String[] args,
            Consumer<String> complain,
            Map<String, String> env,
            Supplier<Machines> open)
            throws IOException {
        if (args.length > 0 && "snapshot".equals(args[0])) {
            return SnapshotCommand.run(args, complain, env, open);
        }
        if (args.length > 0 && "acceptance".equals(args[0])) {
            return AcceptanceCommand.run(args, complain, env, open, AgentLeg::run);
        }
        if (args.length > 0 && "lease".equals(args[0])) {
            return LeaseCommand.run(args, complain, env, open);
        }
        if (args.length > 0 && "jdk".equals(args[0])) {
            // The mirror is fetched without the job's token, whatever address it has.
            return JdkCommand.run(
                    args,
                    complain,
                    env,
                    PinnedDownload.overHttps(PinnedDownload.githubToken(env)),
                    PinnedDownload.overHttps(null));
        }
        if (args.length > 0 && "musl".equals(args[0])) {
            return MuslCommand.run(args, complain, System.out::println, MuslCommand::runInBash);
        }
        if (args.length > 0 && !"sweep".equals(args[0])) {
            // Named rather than answered with the usage text alone. A repository that resolves this
            // from a published snapshot can be handed a build older than the command it is asking
            // for, and a bare usage dump reads as a mistake in the workflow rather than as tooling
            // that has not caught up.
            complain.accept(
                    "unknown command '"
                            + args[0]
                            + "'. This build of the tooling knows"
                            + " sweep, snapshot, acceptance, lease, jdk and musl - if you expected another, it is"
                            + " older than the caller.");
        }
        if (args.length == 0 || !"sweep".equals(args[0])) {
            System.err.println(
                    """
                Usage: sweep [--mine | --from <file>] [--now] [--including-in-use]
                       snapshot --os <ubuntu|fedora> [--key <file>] [--repo <dir>] [--kind <k> | --type <t>]
                                [--unless-current] [--for <minutes>]
                       acceptance (--package <p> | --candidate <dir>) (--script <f> | --cucumber <dir>)
                                [--os <o>] [--key <file>] [--kind <k> | --type <t,t...>] [--keep] [--accounts <n>]
                                [--for <minutes>] [--pool <file>] [--channel <snapshots|releases>]
                       lease    --os <ubuntu|fedora> [--key <file>] [--write <file>] [--candidate <dir>]
                                [--kind <k> | --type <t>] [--for <minutes>] [--channel <c>] - rents a
                                machine, installs Porelo, starts the daemon as an unprivileged user,
                                and leaves it running.
                                What deletes it is 'sweep --mine'.
                       jdk      [--into <dir>] [--github] [--cache <dir>] | --print-sha256 -
                                installs the GraalVM the CI snapshots pin, checked against its
                                digest, into <dir> (default: a directory under RUNNER_TEMP): the
                                tar.gz on Linux x64 and arm64 and on macOS arm64, the zip of the
                                same release on Windows x64.
                                --github makes it JAVA_HOME and puts it on the PATH for every
                                later step of the job. --cache keeps the checked archive there as
                                <sha256>.tar.gz or <sha256>.zip and takes it from there, checked
                                again. --print-sha256 prints this system's pinned digest alone,
                                fetching nothing.
                       musl     [--pins] - installs the musl cross-toolchain and a musl-built zlib
                                that the hooks link against, both checked against their digests,
                                under MUSL_PREFIX (default ~/.local/opt). --pins prints the two
                                digests alone, MUSL_SHA256=<hex> and ZLIB_SHA256=<hex>, installing
                                nothing: the key a CI cache keeps the toolchain under.

                  --mine                 delete what this run created, whatever its expiry. What a
                                         job uses to clean up after itself - deleting by age
                                         catches another run's server when that run is slow
                  --now                  delete, rather than saying what would be deleted
                  --including-in-use     delete the servers still within their time as well;
                                         without it a sweep deletes only servers whose
                                         porelo-expires has passed, or that have none
                  (none)                 say what would be deleted, and delete nothing

                  --for <minutes>        how long the job may hold the machine (default 60, at
                                         most 360): it is labelled porelo-expires with its
                                         creation plus that plus 15 minutes, and no sweep of
                                         everyone's servers deletes it before then. 'acceptance'
                                         ends its leg that long after the machine was there; the
                                         step around it needs the wait's time as well: up to 60
                                         minutes, on a pool up to these minutes again

                  --pool <file>          take a run account of the host's local VM pool, as
                                         porelo-host's up wrote it, instead of renting a server;
                                         takes the run key from PORELO_POOL_SSH or --key, and the
                                         account is made anew when given back. Without it,
                                         PORELO_MACHINES_POOL names the file, as the host's
                                         forge tells its jobs; 'sweep --mine' with it and no
                                         provider token deletes nothing

                  --channel <c>          install Porelo from the repository's snapshots or
                                         releases; a run on a tag (GITHUB_REF_TYPE=tag) takes
                                         releases, any other run snapshots

                  --candidate <dir>      install the packages built in this run instead of
                                         published ones, from a directory holding one build of
                                         each. What a repository uses before it has published
                                         anything. Several different packages go in together, so
                                         a set that only makes sense together is proved together;
                                         two builds of the same package are refused, because the
                                         package manager would take whichever it prefers.

                The API token is read from the environment, never from an argument: everything on
                a command line is readable by every process on the machine.""");
            return 2;
        }
        return SweepCommand.run(args, complain, env, open);
    }

    /**
     * Where a complaint goes when this is run as a command.
     *
     * <p><strong>Supplied by the caller, not chosen here.</strong> The {@code ::error::} prefix is
     * a workflow command and GitHub turns any line carrying one into an annotation - including a
     * line a unit test caused while checking that a bad option is refused. Gating on {@code
     * GITHUB_ACTIONS} does not help, because the tests run inside CI too, where the variable is
     * set: it made the annotations survive and a test assert on ambient state. A test passes its
     * own sink and prints nothing.
     */
    static final Consumer<String> COMPLAIN =
            message ->
                    System.err.println(
                            System.getenv("GITHUB_ACTIONS") == null
                                    ? "porelo: " + message
                                    : "::error::" + message);
}
