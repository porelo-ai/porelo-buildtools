package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link Main}'s choice of command, and for what the commands share when they are reached
 * through it.
 *
 * <p><strong>Nothing here can reach the API, by construction.</strong> An earlier version of this
 * test called the real entry point and asserted that it refused for want of a token. It passed
 * here, where nothing sets one, and on CI - where the workflow does - it authenticated against the
 * real project, ran {@code sweep --mine}, and deleted the server the build was running on. So the
 * way in is a {@link Supplier} the test controls, and every test below hands over one that fails
 * the test if anything asks it for a connection.
 */
class MainTest {

    /** A sink a test can read, so nothing reaches a job's annotations. */
    private static final Consumer<String> QUIET = message -> {};

    /** Fails the test rather than opening anything, so a parsing test cannot become a sweep. */
    private static final Supplier<Machines> NEVER =
            () -> {
                throw new AssertionError(
                        "the arguments were accepted and something tried to connect");
            };

    @Test
    void saysHowToUseItWhenAskedForNothing() throws IOException {
        assertThat(Main.run(new String[0], QUIET, NEVER)).isEqualTo(2);
    }

    @Test
    void refusesATimeLimitThatIsNoneOrLongerThanAJobMayRun() throws IOException {
        // Too long keeps a forgotten server from the sweep for as long; none would have the sweep
        // take the machine while its job is still running.
        for (final String command : List.of("lease", "acceptance", "snapshot")) {
            for (final String minutes : List.of("0", "361", "soon", "-5")) {
                final List<String> said = new ArrayList<>();
                assertThat(
                                Main.run(
                                        new String[] {command, "--os", "ubuntu", "--for", minutes},
                                        said::add,
                                        NEVER))
                        .as("%s --for %s", command, minutes)
                        .isEqualTo(2);
                assertThat(said).as("%s --for %s", command, minutes).isNotEmpty();
            }
        }
    }

    @Test
    void eachRentingCommandPassesItsKindToTheMachineSource() {
        // A lost kind rents the wrong capacity and may change the snapshot's disk floor.
        for (final String command : List.of("snapshot", "acceptance", "lease")) {
            for (final Kind kind :
                    command.equals("snapshot")
                            ? List.of(Kind.AMD64_SNAPSHOT)
                            : List.of(Kind.values())) {
                final RecordingMachines source = new RecordingMachines();
                final List<String> args =
                        new ArrayList<>(
                                List.of(
                                        command,
                                        "--os",
                                        "ubuntu",
                                        "--kind",
                                        kind.toString(),
                                        "--for",
                                        "42"));
                if (command.equals("acceptance")) {
                    args.addAll(List.of("--package", "porelo-agent", "--cucumber", "."));
                }
                assertThatThrownBy(
                                () ->
                                        Main.run(
                                                args.toArray(String[]::new),
                                                QUIET,
                                                Map.of(Environment.SSH_KEY, "test key"),
                                                () -> source))
                        .as("%s reaches acquisition with %s", command, kind)
                        .isInstanceOf(IOException.class)
                        .hasMessage("acquisition recorded");
                assertThat(source.requested).as("%s rents once", command).hasSize(1);
                assertThat(source.requested.getFirst().kind())
                        .as("%s preserves the requested kind", command)
                        .isEqualTo(kind);
                assertThat(source.requested.getFirst().providerOverride())
                        .as("a request by kind has no type override")
                        .isEmpty();
                assertThat(source.limit)
                        .as("%s preserves its cleanup deadline", command)
                        .isEqualTo(Duration.ofMinutes(42));
                assertThat(source.closed)
                        .as("%s closes its source after failure", command)
                        .isTrue();
            }
        }
    }

    @Test
    void defaultsDistinguishSingleAccountsBuildsAndSnapshots() throws IOException {
        for (final String command : List.of("snapshot", "acceptance", "lease")) {
            final RecordingMachines source = new RecordingMachines();
            final List<String> args = new ArrayList<>(List.of(command, "--os", "ubuntu"));
            if (command.equals("acceptance")) {
                args.addAll(List.of("--package", "porelo-agent", "--cucumber", "."));
            }
            assertThatThrownBy(
                            () ->
                                    Main.run(
                                            args.toArray(String[]::new),
                                            QUIET,
                                            Map.of(Environment.SSH_KEY, "test key"),
                                            () -> source))
                    .as("%s reaches acquisition", command)
                    .hasMessage("acquisition recorded");
            assertThat(source.requested.getFirst().kind())
                    .as("%s default capacity", command)
                    .isEqualTo(command.equals("snapshot") ? Kind.AMD64_SNAPSHOT : Kind.AMD64);
        }
        final RecordingMachines source = new RecordingMachines();
        final List<AgentLeg.Options> seen = new ArrayList<>();
        AcceptanceCommand.run(
                new String[] {
                    "acceptance",
                    "--package",
                    "porelo-agent",
                    "--cucumber",
                    ".",
                    "--accounts",
                    "4",
                    "--for",
                    "45"
                },
                QUIET,
                Map.of(Environment.SSH_KEY, "test key"),
                () -> source,
                (machines, options, key) -> seen.add(options));
        assertThat(seen.getFirst().kind())
                .as("several accounts need build capacity")
                .isEqualTo(Kind.AMD64_BUILD);
        assertThat(seen.getFirst().accounts()).as("the account count reaches the leg").isEqualTo(4);
        assertThat(seen.getFirst().limit())
                .as("the time limit reaches the leg, which counts it")
                .isEqualTo(Duration.ofMinutes(45));
    }

    @Test
    void unknownOrConflictingKindsNeverStartRenting() throws IOException {
        for (final String command : List.of("snapshot", "acceptance", "lease")) {
            assertThatThrownBy(
                            () ->
                                    Main.run(
                                            new String[] {command, "--kind", "unknown"},
                                            QUIET,
                                            NEVER))
                    .as("%s refuses an unknown kind before opening a source", command)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("unknown");
            if (command.equals("snapshot")) {
                for (final Kind reusable : List.of(Kind.AMD64, Kind.AMD64_BUILD)) {
                    final List<String> refused = new ArrayList<>();
                    assertThat(
                                    Main.run(
                                            new String[] {
                                                command,
                                                "--os",
                                                "ubuntu",
                                                "--kind",
                                                reusable.toString()
                                            },
                                            refused::add,
                                            NEVER))
                            .as("snapshot provisioning never opens a source for a reusable kind")
                            .isEqualTo(2);
                    assertThat(refused)
                            .as("the refusal names the required lifecycle")
                            .anySatisfy(
                                    message ->
                                            assertThat(message)
                                                    .as("required kind")
                                                    .contains("amd64-snapshot"));
                }
            }
            final List<String> said = new ArrayList<>();
            final List<String> args =
                    new ArrayList<>(
                            List.of(
                                    command, "--os", "ubuntu", "--kind", "amd64", "--type",
                                    "legacy"));
            if (command.equals("acceptance")) {
                args.addAll(List.of("--package", "porelo-agent", "--cucumber", "."));
            }
            assertThat(Main.run(args.toArray(String[]::new), said::add, NEVER))
                    .as("%s refuses two capacity selections", command)
                    .isEqualTo(2);
            assertThat(said)
                    .as("the refusal names both selections")
                    .anySatisfy(
                            message ->
                                    assertThat(message)
                                            .as("both options")
                                            .contains("--kind", "--type"));
        }
    }
}
