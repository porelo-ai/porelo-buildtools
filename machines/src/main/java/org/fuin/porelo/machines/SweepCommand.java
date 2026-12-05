package org.fuin.porelo.machines;

import java.io.IOException;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** The {@code sweep} command: deletes the servers a run left behind, or says what it would. */
final class SweepCommand {

    private SweepCommand() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Sweeps.
     *
     * @param args {@code sweep} with {@code --mine}, {@code --from <file>}, {@code --now} or {@code
     *     --including-in-use}.
     * @param complain Where a refusal goes.
     * @param env The environment.
     * @param open How to reach the provider.
     * @return An exit code.
     * @throws IOException If the provider cannot be reached.
     */
    static int run(
            String[] args,
            Consumer<String> complain,
            Map<String, String> env,
            Supplier<Machines> open)
            throws IOException {
        boolean mine = false;
        String from = null;
        boolean delete = false;
        boolean includingInUse = false;
        final Options options = new Options(args);
        while (options.next()) {
            switch (options.name()) {
                case "--mine" -> mine = true;
                case "--from" -> from = options.value();
                case "--now" -> delete = true;
                case "--including-in-use" -> includingInUse = true;
                case "--older-than" -> {
                    // Refused whatever its value, so a caller still sweeping by age fails rather
                    // than going on under a rule it did not ask for; 0 deleted every server in use.
                    complain.accept(
                            "--older-than is gone: a sweep deletes a server once its "
                                    + Machines.EXPIRES_LABEL
                                    + " has passed, or when it has none, whatever its age."
                                    + " To delete the servers still within their time as well,"
                                    + " pass --including-in-use.");
                    return 2;
                }
                default -> {
                    complain.accept("unknown option: " + options.name());
                    return 2;
                }
            }
        }

        if (mine && from == null && LocalPool.tookThePool(env)) {
            // A job told the pool and given no provider token rented nothing it could delete.
            System.out.println(
                    "deleted 0 of this run's servers: it took the host's pool ("
                            + Environment.POOL
                            + ") and holds no provider token");
            return 0;
        }
        try (Machines machines = open.get()) {
            if (mine || from != null) {
                // Always deletes, whatever else was passed: a job cleaning up after itself is not a
                // question, and age does not come into it. --from is the same act for a run whose
                // id this process could not derive, so it belongs on this side of the branch - it
                // was nested under --mine when first written, which made the usage text say
                // 'either' while the code meant 'both'.
                if (from != null) {
                    // The run id a lease wrote down, for the case its own could not be derived
                    // again: the caller has one thing to pass between two steps instead of five.
                    final String run;
                    try {
                        run = Machines.leasedRun(java.nio.file.Path.of(from));
                    } catch (IllegalArgumentException ex) {
                        complain.accept(ex.getMessage());
                        return 2;
                    }
                    System.out.println(
                            "deleted " + machines.deleteRun(run) + " server(s) of " + run);
                } else {
                    System.out.println(
                            "deleted " + machines.deleteMine() + " of this run's servers");
                }
                return 0;
            }
            final int swept = machines.sweep(includingInUse, !delete);
            System.out.println((delete ? "deleted " : "would delete ") + swept + " server(s)");
            if (swept > 0 && !delete) {
                // The same exit the script uses, so a scheduled run that finds something without
                // being allowed to remove it is visible rather than quietly green.
                System.out.println("\nnothing was deleted - pass --now");
                return 1;
            }
            return 0;
        }
    }
}
