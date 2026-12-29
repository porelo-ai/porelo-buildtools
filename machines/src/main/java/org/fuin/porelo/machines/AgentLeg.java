package org.fuin.porelo.machines;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * An agent's acceptance leg: install the packages as an operator would, then see what a person
 * gets.
 *
 * <p><strong>Here rather than in each agent's repository.</strong> Three repositories had three
 * copies of this and of the API helpers under it, and they had already drifted - one grew a
 * key-cleaning step the others lacked, so the same secret was cleaned in two places and passed
 * through raw in the third.
 *
 * <p><strong>Installed from the repository, not unpacked.</strong> The package comes from
 * Artifactory in the same command as {@code porelo}, so the repository, its signature, the index
 * and {@code Depends: porelo} are all exercised. A candidate package - one built in this run and
 * published nowhere - is installed by path in that same command for the same reason: neither {@code
 * dpkg -i} nor {@code rpm -i} resolves a dependency, and installing {@code porelo} separately by
 * hand would prove less than an operator's own package manager does.
 */
public final class AgentLeg {

    /** Which stock image each operating system starts from: no snapshot, this installs its own. */
    private static final Map<String, String> IMAGES =
            Map.of("ubuntu", "ubuntu-26.04", "fedora", "fedora-44");

    /** The unprivileged user a suite runs as: the shape a task runs in, rootless. */
    static final String USER = "acceptance";

    /** The channel a run installs Porelo from unless it is a release's. */
    public static final String SNAPSHOTS = "snapshots";

    /** The channel a release's run publishes to and installs from. */
    public static final String RELEASES = "releases";

    /**
     * What reaches the far shell on its standard input, and the suite as environment, rather than
     * as arguments.
     *
     * <p>{@code argv} is readable by every process on that machine, and a failed step's command
     * line is printed. {@code PORELO_E2E_EXPECT_CLI} is not a credential and rides here only
     * because it goes to the same place.
     */
    private static final List<String> PASSED =
            List.of("PORELO_E2E_OPENROUTER_API_KEY", "PORELO_E2E_MODEL", "PORELO_E2E_EXPECT_CLI");

    private AgentLeg() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * What one leg needs to know.
     *
     * @param os Which operating system.
     * @param kind The capacity and lifecycle needed.
     * @param artifactory Where the packages are published.
     * @param packageName The agent package, such as {@code porelo-agent-claude}.
     * @param script The acceptance script to run on the machine, or {@code null} for scenarios
     *     only.
     * @param candidate A directory holding a package built in this run, or {@code null} to install
     *     the published one.
     * @param keep Whether to leave the machine running.
     * @param cucumber The repository to run the Cucumber suite from, or {@code null} not to.
     * @param accounts How many accounts run the scenarios beside each other; 1 runs them in order.
     * @param providerOverride Explicit types to try in order, or empty to select by kind.
     * @param channel Which channel Porelo is installed from: {@code snapshots} or {@code releases}.
     * @param limit How long the leg may take once its machine is there; the wait for one is not
     *     counted.
     */
    public record Options(
            String os,
            Kind kind,
            String artifactory,
            String packageName,
            @Nullable String script,
            @Nullable Path candidate,
            boolean keep,
            @Nullable Path cucumber,
            int accounts,
            List<String> providerOverride,
            String channel,
            Duration limit) {

        /**
         * Refuses a channel the repository does not have.
         *
         * @throws IllegalArgumentException If the channel is neither snapshots nor releases.
         */
        public Options {
            LegInstall.channel(channel);
        }

        /**
         * Options for a leg with the time limit a job has unless it says otherwise.
         *
         * @param os The operating system.
         * @param kind The capacity and lifecycle.
         * @param artifactory The package repository.
         * @param packageName The package to install.
         * @param script The script, or null.
         * @param candidate The candidate directory, or null.
         * @param keep Whether to keep the machine.
         * @param cucumber The scenarios, or null.
         * @param accounts How many accounts run beside each other.
         * @param providerOverride Explicit types to try in order, or empty to select by kind.
         * @param channel The channel Porelo is installed from.
         */
        public Options(
                String os,
                Kind kind,
                String artifactory,
                String packageName,
                @Nullable String script,
                @Nullable Path candidate,
                boolean keep,
                @Nullable Path cucumber,
                int accounts,
                List<String> providerOverride,
                String channel) {
            this(
                    os,
                    kind,
                    artifactory,
                    packageName,
                    script,
                    candidate,
                    keep,
                    cucumber,
                    accounts,
                    providerOverride,
                    channel,
                    Machines.DEFAULT_TIME_LIMIT);
        }

        /**
         * Options installing from the snapshots, as before a leg could name its channel.
         *
         * @param os The operating system.
         * @param kind The capacity and lifecycle.
         * @param artifactory The package repository.
         * @param packageName The package to install.
         * @param script The script, or null.
         * @param candidate The candidate directory, or null.
         * @param keep Whether to keep the machine.
         * @param cucumber The scenarios, or null.
         * @param accounts How many accounts run beside each other.
         * @param providerOverride Explicit types to try in order, or empty to select by kind.
         */
        public Options(
                String os,
                Kind kind,
                String artifactory,
                String packageName,
                @Nullable String script,
                @Nullable Path candidate,
                boolean keep,
                @Nullable Path cucumber,
                int accounts,
                List<String> providerOverride) {
            this(
                    os,
                    kind,
                    artifactory,
                    packageName,
                    script,
                    candidate,
                    keep,
                    cucumber,
                    accounts,
                    providerOverride,
                    SNAPSHOTS);
        }

        /**
         * Options for a leg requested by kind.
         *
         * @param os The operating system.
         * @param kind The capacity and lifecycle.
         * @param artifactory The package repository.
         * @param packageName The package to install.
         * @param script The script, or null.
         * @param candidate The candidate directory, or null.
         * @param keep Whether to keep the machine.
         * @param cucumber The scenarios, or null.
         * @param accounts How many accounts run beside each other.
         */
        public Options(
                String os,
                Kind kind,
                String artifactory,
                String packageName,
                @Nullable String script,
                @Nullable Path candidate,
                boolean keep,
                @Nullable Path cucumber,
                int accounts) {
            this(
                    os,
                    kind,
                    artifactory,
                    packageName,
                    script,
                    candidate,
                    keep,
                    cucumber,
                    accounts,
                    List.of());
        }
    }

    /** The tag of a scenario that touches the whole machine - a restart - and so runs alone. */
    private static final String MACHINE_WIDE = "@restart";

    /**
     * Runs one acceptance leg.
     *
     * @param machines Where the machine comes from - rented, or already here.
     * @param options What to do.
     * @param credential The key to connect with.
     * @throws IOException If any step fails, saying which.
     */
    public static void run(Machines machines, Options options, Credential credential)
            throws IOException {
        run(
                machines,
                options,
                credential,
                SshDialer.SSH,
                AgentLeg::cucumber,
                System.getenv(),
                Stopping::on);
    }

    /** Starts the watch that ends a leg, once its machine is there. */
    @FunctionalInterface
    interface Watch {

        /**
         * Starts it.
         *
         * @param lease The machine to give back.
         * @param limit How long the leg may take from now.
         * @return What ends the watch.
         */
        Stopping on(Lease lease, Duration limit);
    }

    /** Runs the agent's Cucumber suite from this end against the machine. */
    @FunctionalInterface
    interface AcceptanceSuite {

        /**
         * Runs one pass of the suite.
         *
         * @param repository Where to run Maven.
         * @param lease The machine.
         * @param credential The key the suite connects with.
         * @param options What this pass adds to the command line.
         * @throws IOException If the suite fails.
         */
        void run(Path repository, Lease lease, Credential credential, List<String> options)
                throws IOException;
    }

    /**
     * Runs one acceptance leg, reaching the machine's other accounts and running the Cucumber suite
     * the ways given: SSH and Maven, or a test's fakes.
     *
     * @param machines Where the machine comes from.
     * @param options What to do.
     * @param credential The key to connect with.
     * @param dialer How the machine's accounts are reached beside the lease's own connection.
     * @param cucumber How the Cucumber suite runs.
     * @param env The environment of this end, which the suite's credentials come from.
     * @param watch What ends the leg on a cancel or once its time is up.
     * @throws IOException If any step fails, saying which.
     */
    static void run(
            Machines machines,
            Options options,
            Credential credential,
            SshDialer dialer,
            AcceptanceSuite cucumber,
            Map<String, String> env,
            Watch watch)
            throws IOException {
        final String image = IMAGES.get(options.os());
        if (image == null) {
            throw new IOException("No image for '" + options.os() + "'. Known: " + IMAGES.keySet());
        }
        final Spec spec =
                new Spec(
                        "porelo-acc-" + options.os() + "-" + machines.runId(),
                        options.os(),
                        options.kind(),
                        "root",
                        credential,
                        options.keep(),
                        options.accounts(),
                        options.providerOverride());
        try (Lease lease = machines.acquireFromStock(spec, image);
                Stopping stopping = watch.on(lease, options.limit())) {
            lease.awaitSsh();

            final String installs =
                    LegInstall.installs(
                            options,
                            candidate ->
                                    LegCandidates.sendCandidate(lease, options.os(), candidate));

            provision(lease, options, installs, lease.ssh()::run);
            final List<String> users = LegAccounts.accounts(options.accounts());
            if (users.size() > 1) {
                // Every account keeps its own image store, so without a cache each would pull every
                // base image from Docker Hub - several times the time, and several times its limit
                // for one address.
                System.out.println(
                        "\n-- the image cache, and "
                                + (users.size() - 1)
                                + " more accounts to run scenarios beside each other --");
                run(lease, SnapshotRecipe.mirror(SnapshotRecipe.Contents.pinned().registry()));
                for (final String extra : users.subList(1, users.size())) {
                    run(lease, LegAccounts.account(extra, lease.authorizedKeys()));
                    try (RemoteSession as =
                            dialer.open(lease.address(), extra, credential, lease.hostKey())) {
                        run(as, "porelo setup", null);
                    }
                }
            }

            // As USER, not as the root connection above. The suite has to run in the shape a task
            // runs in - rootless podman, one operator's own directories - and root has neither:
            // podman is rootful there and /run/user/0 does not exist.
            if (options.script() != null) {
                try (RemoteSession user =
                        dialer.open(lease.address(), USER, credential, lease.hostKey())) {
                    System.out.println("\n-- sending the suite --");
                    run(
                            user,
                            "cat > /home/"
                                    + USER
                                    + "/acceptance.sh && chmod +x /home/"
                                    + USER
                                    + "/acceptance.sh",
                            options.script());

                    System.out.println("\n-- acceptance --");
                    final Remote suite = acceptance(env);
                    run(user, suite.command(), suite.stdin());
                }
            }

            if (options.cucumber() != null) {
                // From this end rather than on the server: it drives a terminal over ssh, so what
                // is being simulated is somebody sitting here - and this is also where GITHUB_*
                // exists, so a failure lands as an annotation on the feature file.
                System.out.println("\n-- acceptance, as a person at a terminal --");
                if (users.size() == 1) {
                    cucumber.run(options.cucumber(), lease, credential, List.of());
                } else {
                    // Scenarios beside each other, one account each, and then what touches the
                    // whole machine, alone and afterwards: a restart takes every account's daemon
                    // with it. A suite that has none runs nothing in the second pass, which is not
                    // a failure.
                    cucumber.run(
                            options.cucumber(),
                            lease,
                            credential,
                            List.of(
                                    "-Dporelo.acceptance.users=" + String.join(",", users),
                                    "-Dporelo.acceptance.parallel=true",
                                    "-Dporelo.acceptance.parallelism=" + users.size(),
                                    "-Dcucumber.filter.tags=not " + MACHINE_WIDE));
                    System.out.println("\n-- what touches the whole machine, alone --");
                    cucumber.run(
                            options.cucumber(),
                            lease,
                            credential,
                            List.of("-Dcucumber.filter.tags=" + MACHINE_WIDE));
                }
            }

            System.out.println("\n-- the leg passed on " + options.os() + " at " + lease.address());
        }
    }

    /** Sends a command through SSH without requiring a machine in a unit test. */
    @FunctionalInterface
    interface Command {
        Ssh.Output run(String command, @Nullable String stdin) throws IOException;
    }

    /** Installs the packages and creates the account before any unprivileged work starts. */
    static void provision(Lease lease, Options options, String installs, Command ssh)
            throws IOException {
        System.out.println(
                "\n-- installing from " + options.artifactory() + ", as an operator would --");
        run(
                ssh,
                lease.asRoot(
                        LegInstall.install(
                                options.os(), options.artifactory(), options.channel(), installs)),
                null);
        System.out.println("\n-- creating the " + USER + " user --");
        run(ssh, lease.asRoot(LegAccounts.account(USER, lease.authorizedKeys())), null);
    }

    /**
     * Runs the agent's own Cucumber suite from here against the machine.
     *
     * @param repository Where to run Maven.
     * @param lease The machine.
     * @param credential The key the suite connects with, as material rather than a path.
     * @param options What this pass adds to the command line.
     * @throws IOException If the suite fails.
     */
    private static void cucumber(
            Path repository, Lease lease, Credential credential, List<String> options)
            throws IOException {
        final ProcessBuilder maven =
                new ProcessBuilder(suite(lease.address(), lease.hostKey(), options))
                        .directory(repository.toFile())
                        .inheritIO();
        maven.environment().put("PORELO_ACCEPTANCE_KEY", credential.material());
        final int status;
        try {
            status = maven.start().waitFor();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted running the Cucumber suite", ex);
        }
        if (status != 0) {
            throw new IOException("the Cucumber suite failed");
        }
    }

    /**
     * Returns the command that runs the suite against a machine.
     *
     * <p>The host key is public and rides on the command line; the key the suite authenticates with
     * does not, and goes in the environment.
     *
     * @param address The machine.
     * @param hostKey Which host key it may show.
     * @param options What this pass adds to the command line.
     * @return The command.
     */
    static List<String> suite(String address, HostKey hostKey, List<String> options) {
        final List<String> command =
                new ArrayList<>(
                        List.of(
                                "./mvnw",
                                "-B",
                                "-s",
                                "settings.xml",
                                "verify",
                                "-Dporelo.acceptance.host=" + address,
                                "-Dporelo.acceptance.user=" + USER));
        // A machine nobody made a key for gets no property, and the kit accepts what it shows
        // there as it always has: the risk written for the local virtual machines.
        if (hostKey instanceof HostKey.Pinned pinned) {
            command.add("-Dporelo.acceptance.hostkey=" + pinned.line());
        }
        command.addAll(options);
        return List.copyOf(command);
    }

    /**
     * A command to run on the machine and what it is fed.
     *
     * @param command The command line, which the far shell's arguments and a failure show.
     * @param stdin Its standard input, or {@code null} for none.
     */
    record Remote(String command, @Nullable String stdin) {}

    /**
     * Returns how the suite is started, with what {@link #PASSED} names that is set here.
     *
     * @param env The environment of this end.
     * @return The command and its input.
     */
    static Remote acceptance(Map<String, String> env) {
        // The far shell exports what it reads from its input; the suite itself reads nothing.
        return new Remote(
                "cd /home/"
                        + USER
                        + " && set -a && . /dev/stdin && set +a"
                        + " && XDG_RUNTIME_DIR=/run/user/$(id -u) ./acceptance.sh </dev/null",
                exported(env));
    }

    /**
     * Returns the environment a credential travels in.
     *
     * @param env The environment of this end.
     * @return One shell assignment per line, empty when nothing is set here.
     */
    private static String exported(Map<String, String> env) {
        final StringBuilder out = new StringBuilder();
        for (final String name : PASSED) {
            final String value = env.get(name);
            if (value != null && !value.isBlank()) {
                out.append(name).append('=').append(quote(value)).append('\n');
            }
        }
        return out.toString();
    }

    /**
     * Quotes a value so a shell takes it whole.
     *
     * @param value What to quote.
     * @return The value, single quoted.
     */
    public static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static void run(Lease lease, String command) throws IOException {
        run(lease.ssh(), lease.asRoot(command), null);
    }

    private static void run(Lease lease, String command, @Nullable String stdin)
            throws IOException {
        run(lease.ssh(), lease.asRoot(command), stdin);
    }

    private static void run(RemoteSession ssh, String command, @Nullable String stdin)
            throws IOException {
        run(ssh::run, command, stdin);
    }

    /**
     * Runs one command over a connection, printing what it said and failing when it failed.
     *
     * @param ssh the connection
     * @param command the command
     * @param stdin what it reads on standard input, or null for nothing
     * @throws IOException when the command cannot run or fails
     */
    static void run(Command ssh, String command, @Nullable String stdin) throws IOException {
        final Ssh.Output out = ssh.run(command, stdin);
        System.out.print(out.all());
        if (out.status() != 0) {
            throw new IOException("the leg failed at: " + command);
        }
    }
}
