package org.fuin.porelo.machines;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** The {@code snapshot} command: builds a snapshot for one operating system. */
final class SnapshotCommand {

    private SnapshotCommand() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Builds a snapshot for one operating system.
     *
     * @param args The command line.
     * @param complain Where a refusal goes.
     * @param env The environment.
     * @param open Where to build it.
     * @return An exit code.
     * @throws IOException If it cannot be built.
     */
    static int run(
            String[] args,
            Consumer<String> complain,
            Map<String, String> env,
            Supplier<Machines> open)
            throws IOException {
        String os = null;
        String key = null;
        String repo = null;
        String type = null;
        Kind kind = null;
        boolean unlessCurrent = false;
        Duration limit = Machines.DEFAULT_TIME_LIMIT;
        final Options options = new Options(args);
        while (options.next()) {
            switch (options.name()) {
                case "--os" -> os = options.value();
                case "--key" -> key = options.value();
                case "--repo" -> repo = options.value();
                case "--type" -> type = options.value();
                case "--kind" -> kind = Kind.of(options.value());
                case "--unless-current" -> unlessCurrent = true;
                case "--for" -> {
                    final Duration given = Options.timeLimit(options.value(), complain);
                    if (given == null) {
                        return 2;
                    }
                    limit = given;
                }
                default -> {
                    complain.accept("unknown option: " + options.name());
                    return 2;
                }
            }
        }
        if (os == null) {
            complain.accept("snapshot needs --os");
            return 2;
        }
        if (kind != null && type != null) {
            complain.accept("Choose --kind or the deprecated --type, not both.");
            return 2;
        }
        if (kind != null && kind != Kind.AMD64_SNAPSHOT) {
            complain.accept(
                    "snapshot needs --kind amd64-snapshot; reusable kinds cannot supply a boot image.");
            return 2;
        }
        final Credential credential = Environment.credential(env, key);
        try (Machines machines = open.get().forJobsOf(limit)) {
            // Explicit legacy types retain their disk choice for callers that have not migrated.
            final Snapshots.Renewal renewal =
                    Snapshots.renew(
                            machines,
                            os,
                            type == null ? List.of() : List.of(type),
                            credential,
                            repo == null ? null : java.nio.file.Path.of(repo),
                            unlessCurrent);
            if (!renewal.built()) {
                System.out.println(
                        "the newest "
                                + os
                                + " snapshot was made from these inputs ("
                                + renewal.inputs()
                                + "), so none is built");
            }
        }
        return 0;
    }
}
