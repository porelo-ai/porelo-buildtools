package org.fuin.porelo.machines;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** The {@code acceptance} command: runs an agent's acceptance leg on a rented or pooled machine. */
final class AcceptanceCommand {

    private AcceptanceCommand() {
        throw new UnsupportedOperationException("Utility class");
    }

    /** Runs an acceptance leg against a source of machines. */
    @FunctionalInterface
    interface Leg {

        /**
         * Runs the leg.
         *
         * @param machines Where the machine comes from.
         * @param options What to do.
         * @param credential The key to connect with.
         * @throws IOException If the leg fails.
         */
        void run(Machines machines, AgentLeg.Options options, Credential credential)
                throws IOException;
    }

    /**
     * Runs an agent's acceptance leg.
     *
     * @param args The command line.
     * @param complain Where a refusal goes.
     * @param env The environment: {@link Environment#POOL_SSH}, {@link Environment#SSH_KEY}, {@code
     *     XDG_STATE_HOME}.
     * @param open Where to rent the machine.
     * @param leg Runs the leg against the chosen machines.
     * @return An exit code.
     * @throws IOException If the leg fails.
     */
    static int run(
            String[] args,
            Consumer<String> complain,
            Map<String, String> env,
            Supplier<Machines> open,
            Leg leg)
            throws IOException {
        String os = "ubuntu";
        String key = null;
        String pkg = null;
        String script = null;
        String candidate = null;
        String cucumber = null;
        String type = null;
        Kind kind = null;
        String artifactory = "https://fuinorg.jfrog.io/artifactory";
        boolean keep = false;
        int accounts = 1;
        String pool = null;
        String channel = null;
        Duration limit = Machines.DEFAULT_TIME_LIMIT;
        final Options options = new Options(args);
        while (options.next()) {
            switch (options.name()) {
                case "--os" -> os = options.value();
                case "--pool" -> pool = options.value();
                case "--for" -> {
                    final Duration given = Options.timeLimit(options.value(), complain);
                    if (given == null) {
                        return 2;
                    }
                    limit = given;
                }
                case "--key" -> key = options.value();
                // Scenarios beside each other, one account each; 1 runs them in order, as always.
                case "--accounts" -> {
                    final String count = options.value();
                    if (!count.matches("[1-9]\\d?")) {
                        complain.accept("--accounts needs a number from 1 to 99, not " + count);
                        return 2;
                    }
                    accounts = Integer.parseInt(count);
                }
                case "--package" -> pkg = options.value();
                case "--script" -> script = options.value();
                case "--candidate" -> candidate = options.value();
                case "--cucumber" -> cucumber = options.value();
                case "--type" -> type = options.value();
                case "--kind" -> kind = Kind.of(options.value());
                case "--artifactory" -> artifactory = options.value();
                case "--channel" -> channel = options.value();
                case "--keep" -> keep = true;
                default -> {
                    complain.accept("unknown option: " + options.name());
                    return 2;
                }
            }
        }
        if ((script == null && cucumber == null) || (pkg == null && candidate == null)) {
            // --package names what to install from the repository; --candidate installs files built
            // in this run instead, and then the name is not used for anything. Asking for both
            // would make a caller invent a name for packages it is holding in its hand. A script,
            // scenarios or both: an agent that replaced its script has nothing to pass.
            complain.accept(
                    "acceptance needs --script or --cucumber, and --package or --candidate");
            return 2;
        }
        if (accounts > 1 && cucumber == null) {
            complain.accept("--accounts runs scenarios beside each other, so it needs --cucumber");
            return 2;
        }
        if (pool == null) {
            // The host's forge runner tells every job where its pool is; GitHub tells none, so the
            // same workflow rents a server there. Empty counts as unset.
            final String told = env.get(Environment.POOL);
            pool = told == null || told.isBlank() ? null : told;
        }
        if (accounts > 1 && pool != null) {
            // Further accounts are made on the machine with sudo, and a pool account's reset
            // removes only itself: they would outlive the run on a VM others rent next.
            complain.accept(
                    "--accounts makes accounts on the machine, which a pool account's reset leaves"
                            + " behind; run one scenario at a time with --pool or "
                            + Environment.POOL);
            return 2;
        }
        if (kind != null && type != null) {
            complain.accept("Choose --kind or the deprecated --type, not both.");
            return 2;
        }
        final String from = Options.channel(channel, env, complain);
        if (from == null) {
            return 2;
        }
        final List<String> override = type == null ? List.of() : Spec.order(type);
        final Kind wanted =
                kind != null
                        ? kind
                        : type != null
                                ? Spec.kindOf(override)
                                : accounts > 1 ? Kind.AMD64_BUILD : Kind.AMD64;
        final AgentLeg.Options legOptions =
                new AgentLeg.Options(
                        os,
                        wanted,
                        artifactory,
                        pkg == null ? "" : pkg,
                        script == null
                                ? null
                                : java.nio.file.Files.readString(java.nio.file.Path.of(script)),
                        candidate == null ? null : java.nio.file.Path.of(candidate),
                        keep,
                        cucumber == null ? null : java.nio.file.Path.of(cucumber),
                        accounts,
                        override,
                        from,
                        limit);
        if (pool != null) {
            // The host's own pool: nothing is rented and no provider is asked, so no token either.
            final Credential credential =
                    Environment.poolCredential(env.get(Environment.POOL_SSH), key);
            final Pool read = Pool.read(java.nio.file.Path.of(pool));
            try (Machines local =
                    LocalPool.onThisHost(read, credential, Environment.poolState(env), limit)) {
                leg.run(local, legOptions, credential);
            }
            return 0;
        }
        try (Machines machines = open.get().forJobsOf(limit)) {
            leg.run(machines, legOptions, Environment.credential(env, key));
        }
        return 0;
    }
}
