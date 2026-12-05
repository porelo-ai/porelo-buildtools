package org.fuin.porelo.machines;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** The {@code lease} command: rents a machine and leaves it running, recording what it took. */
final class LeaseCommand {

    private LeaseCommand() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Rents a machine and leaves it running, recording what it took.
     *
     * @param args {@code lease --os <os> [--key <file>] [--write <file>] [--kind <k> | --type <t>]
     *     [--candidate <dir>] [--for <minutes>]}.
     * @param complain Where a refusal goes.
     * @param env The environment.
     * @param open How to reach the provider.
     * @return Exit code.
     * @throws IOException If a step fails.
     */
    static int run(
            String[] args,
            Consumer<String> complain,
            Map<String, String> env,
            Supplier<Machines> open)
            throws IOException {
        String os = "ubuntu";
        String key = null;
        String write = null;
        String type = null;
        Kind kind = null;
        String artifactory = "https://fuinorg.jfrog.io/artifactory";
        String candidate = null;
        String channel = null;
        Duration limit = Machines.DEFAULT_TIME_LIMIT;
        final Options options = new Options(args);
        while (options.next()) {
            switch (options.name()) {
                case "--os" -> os = options.value();
                case "--key" -> key = options.value();
                case "--for" -> {
                    final Duration given = Options.timeLimit(options.value(), complain);
                    if (given == null) {
                        return 2;
                    }
                    limit = given;
                }
                case "--write" -> write = options.value();
                case "--type" -> type = options.value();
                case "--kind" -> kind = Kind.of(options.value());
                case "--artifactory" -> artifactory = options.value();
                case "--candidate" -> candidate = options.value();
                case "--channel" -> channel = options.value();
                default -> {
                    complain.accept("unknown option: " + options.name());
                    return 2;
                }
            }
        }
        if (kind != null && type != null) {
            complain.accept("Choose --kind or the deprecated --type, not both.");
            return 2;
        }
        final String from = Options.channel(channel, env, complain);
        if (from == null) {
            return 2;
        }
        final Kind wanted =
                kind != null ? kind : type == null ? Kind.AMD64 : Spec.kindOf(List.of(type));
        final Rental.Options rental =
                new Rental.Options(
                        os,
                        wanted,
                        artifactory,
                        write == null ? null : java.nio.file.Path.of(write),
                        candidate == null ? null : java.nio.file.Path.of(candidate),
                        type == null ? List.of() : List.of(type),
                        from);
        try (Machines machines = open.get().forJobsOf(limit)) {
            Rental.run(machines, rental, Environment.credential(env, key));
        }
        return 0;
    }
}
