package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link AcceptanceCommand}'s arguments, pool and refusals.
 *
 * <p><strong>Nothing here can reach the API, by construction.</strong> An earlier version of this
 * test called the real entry point and asserted that it refused for want of a token. It passed
 * here, where nothing sets one, and on CI - where the workflow does - it authenticated against the
 * real project, ran {@code sweep --mine}, and deleted the server the build was running on. So the
 * way in is a {@link Supplier} the test controls, and every test below hands over one that fails
 * the test if anything asks it for a connection.
 */
class AcceptanceCommandTest {

    /** A sink a test can read, so nothing reaches a job's annotations. */
    private static final Consumer<String> QUIET = message -> {};

    /** Fails the test rather than opening anything, so a parsing test cannot become a sweep. */
    private static final Supplier<Machines> NEVER =
            () -> {
                throw new AssertionError(
                        "the arguments were accepted and something tried to connect");
            };

    @Test
    void acceptanceRunsScenariosWithoutAScriptForAnAgentThatReplacedIt() {
        // Accepted means it went on to rent a machine - which NEVER refuses, so the test ends
        // there.
        assertThatThrownBy(
                        () ->
                                Main.run(
                                        new String[] {
                                            "acceptance",
                                            "--candidate",
                                            "packages",
                                            "--cucumber",
                                            "."
                                        },
                                        QUIET,
                                        NEVER))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("tried to connect");
    }

    @Test
    void acceptanceOnThePoolAsksNoProviderAndStopsWithoutItsFile() {
        // NEVER fails the test if a server is asked for: --pool must not rent one.
        assertThatThrownBy(
                        () ->
                                Main.run(
                                        new String[] {
                                            "acceptance",
                                            "--candidate",
                                            "packages",
                                            "--cucumber",
                                            ".",
                                            "--key",
                                            "key",
                                            "--pool",
                                            "/nonexistent/pool.json"
                                        },
                                        QUIET,
                                        NEVER))
                .as("a run asked for the pool goes to the pool, never to a provider")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("No pool file");
    }

    @Test
    void acceptanceRefusesAccountsOnThePool() throws IOException {
        final List<String> said = new ArrayList<>();
        assertThat(
                        Main.run(
                                new String[] {
                                    "acceptance",
                                    "--candidate",
                                    "packages",
                                    "--cucumber",
                                    ".",
                                    "--accounts",
                                    "2",
                                    "--pool",
                                    "pool.json"
                                },
                                said::add,
                                NEVER))
                .as("accounts made on a pool VM would outlive the run")
                .isEqualTo(2);
        assertThat(said).singleElement().asString().contains("--pool");
    }

    @Test
    void acceptanceOnThePoolWithoutAKeyFailsBeforeConnectingNamingBothWaysToGiveIt(
            @TempDir Path dir) throws IOException {
        final Path pool = writePool(dir);
        assertThatThrownBy(
                        () ->
                                AcceptanceCommand.run(
                                        new String[] {
                                            "acceptance",
                                            "--candidate",
                                            "packages",
                                            "--cucumber",
                                            ".",
                                            "--pool",
                                            pool.toString()
                                        },
                                        QUIET,
                                        Map.of(),
                                        NEVER,
                                        (machines, options, credential) -> {
                                            throw new AssertionError(
                                                    "a run without a key must stop before any connection");
                                        }))
                .as("without a run key there is nothing to authenticate to the pool VM with")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(Environment.POOL_SSH)
                .hasMessageContaining("--key");
    }

    @Test
    void acceptanceOnThePoolHandsLocalPoolTheKeyFromTheEnvironmentWhenBothAreSet(@TempDir Path dir)
            throws IOException {
        final Path pool = writePool(dir);
        final Path keyFile = dir.resolve("key");
        Files.writeString(keyFile, "from-a-file");
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"));
        final List<Credential> handed = new ArrayList<>();

        AcceptanceCommand.run(
                new String[] {
                    "acceptance",
                    "--candidate",
                    "packages",
                    "--cucumber",
                    ".",
                    "--pool",
                    pool.toString(),
                    "--key",
                    keyFile.toString()
                },
                QUIET,
                Map.of(
                        Environment.POOL_SSH,
                        "from-env",
                        "XDG_STATE_HOME",
                        dir.resolve("state").toString()),
                NEVER,
                (machines, options, credential) -> handed.add(((LocalPool) machines).credential()));

        assertThat(handed)
                .as("CI sets the environment and a checkout on it may also pass --key")
                .singleElement()
                .extracting(
                        each -> {
                            try {
                                return each.material();
                            } catch (IOException ex) {
                                throw new AssertionError(ex);
                            }
                        })
                .isEqualTo("from-env\n");
    }

    @Test
    void acceptanceTakesThePoolTheJobIsToldWhenNoPoolIsGiven(@TempDir Path dir) throws IOException {
        final Path pool = writePool(dir);
        final List<Machines> handed = new ArrayList<>();

        AcceptanceCommand.run(
                new String[] {"acceptance", "--candidate", "packages", "--cucumber", "."},
                QUIET,
                Map.of(
                        Environment.POOL,
                        pool.toString(),
                        Environment.POOL_SSH,
                        "from-env",
                        "XDG_STATE_HOME",
                        dir.resolve("state").toString()),
                NEVER,
                (machines, options, credential) -> handed.add(machines));

        assertThat(handed)
                .as("a job on the host's forge is told the pool, and the same call takes it")
                .singleElement()
                .isInstanceOf(LocalPool.class);
    }

    @Test
    void acceptanceCountsAnEmptyPoolVariableAsUnset() {
        assertThatThrownBy(
                        () ->
                                AcceptanceCommand.run(
                                        new String[] {
                                            "acceptance",
                                            "--candidate",
                                            "packages",
                                            "--cucumber",
                                            ".",
                                            "--key",
                                            "key"
                                        },
                                        QUIET,
                                        Map.of(Environment.POOL, " "),
                                        NEVER,
                                        (machines, options, credential) -> {
                                            throw new AssertionError("no leg without machines");
                                        }))
                .as("GitHub has no pool, and an empty variable rents as there")
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("tried to connect");
    }

    @Test
    void acceptanceTakesTheGivenPoolOverTheOneTheJobIsTold(@TempDir Path dir) throws IOException {
        final Path pool = writePool(dir);
        final List<Machines> handed = new ArrayList<>();

        AcceptanceCommand.run(
                new String[] {
                    "acceptance",
                    "--candidate",
                    "packages",
                    "--cucumber",
                    ".",
                    "--pool",
                    pool.toString()
                },
                QUIET,
                Map.of(
                        Environment.POOL,
                        "/nonexistent/pool.json",
                        Environment.POOL_SSH,
                        "from-env",
                        "XDG_STATE_HOME",
                        dir.resolve("state").toString()),
                NEVER,
                (machines, options, credential) -> handed.add(machines));

        assertThat(handed)
                .as("--pool wins over the variable")
                .singleElement()
                .isInstanceOf(LocalPool.class);
    }

    @Test
    void acceptanceRefusesAccountsOnThePoolTheJobIsTold() throws IOException {
        final List<String> said = new ArrayList<>();
        assertThat(
                        AcceptanceCommand.run(
                                new String[] {
                                    "acceptance",
                                    "--candidate",
                                    "packages",
                                    "--cucumber",
                                    ".",
                                    "--accounts",
                                    "2"
                                },
                                said::add,
                                Map.of(Environment.POOL, "pool.json"),
                                NEVER,
                                (machines, options, credential) -> {
                                    throw new AssertionError("refused before any leg");
                                }))
                .as("accounts made on a pool VM would outlive the run, however the pool was named")
                .isEqualTo(2);
        assertThat(said).singleElement().asString().contains(Environment.POOL);
    }

    @Test
    void acceptanceWithNeitherAScriptNorScenariosHasNothingToProve() throws IOException {
        final List<String> said = new ArrayList<>();
        assertThat(
                        Main.run(
                                new String[] {"acceptance", "--candidate", "packages"},
                                said::add,
                                NEVER))
                .isEqualTo(2);
        assertThat(said).singleElement().asString().contains("--script or --cucumber");
    }

    @Test
    void acceptanceTakesAccountsForScenariosAndRefusesThemWithoutAny() throws IOException {
        assertThatThrownBy(
                        () ->
                                Main.run(
                                        new String[] {
                                            "acceptance",
                                            "--candidate",
                                            "packages",
                                            "--cucumber",
                                            ".",
                                            "--accounts",
                                            "4"
                                        },
                                        QUIET,
                                        NEVER))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("tried to connect");
        final List<String> said = new ArrayList<>();
        assertThat(
                        Main.run(
                                new String[] {
                                    "acceptance",
                                    "--candidate",
                                    "packages",
                                    "--script",
                                    "a.sh",
                                    "--accounts",
                                    "4"
                                },
                                said::add,
                                NEVER))
                .isEqualTo(2);
        assertThat(
                        Main.run(
                                new String[] {
                                    "acceptance",
                                    "--candidate",
                                    "packages",
                                    "--cucumber",
                                    ".",
                                    "--accounts",
                                    "0"
                                },
                                said::add,
                                NEVER))
                .isEqualTo(2);
        assertThat(said).hasSize(2);
        assertThat(said.get(0)).contains("needs --cucumber");
        assertThat(said.get(1)).contains("from 1 to 99");
    }

    @Test
    void aTagRunInstallsTheReleaseUnlessItsLegNamesAChannel(@TempDir Path dir) throws IOException {
        final Path pool = writePool(dir);
        final List<String> channels = new ArrayList<>();
        for (final List<String> extra :
                List.of(List.<String>of(), List.of("--channel", "snapshots"))) {
            final List<String> args =
                    new ArrayList<>(
                            List.of(
                                    "acceptance",
                                    "--candidate",
                                    "packages",
                                    "--cucumber",
                                    ".",
                                    "--pool",
                                    pool.toString()));
            args.addAll(extra);
            AcceptanceCommand.run(
                    args.toArray(String[]::new),
                    QUIET,
                    Map.of(
                            Environment.POOL_SSH,
                            "from-env",
                            "XDG_STATE_HOME",
                            dir.resolve("state").toString(),
                            "GITHUB_REF_TYPE",
                            "tag"),
                    NEVER,
                    (machines, options, credential) -> channels.add(options.channel()));
        }
        assertThat(channels)
                .as("a tag run takes releases, and an explicit --channel wins")
                .containsExactly("releases", "snapshots");
    }

    private static Path writePool(Path dir) throws IOException {
        final Path file = dir.resolve("pool.json");
        Files.writeString(
                file,
                """
                {"format": "porelo-machines-pool/1",
                 "vms": [{"name": "pool-ubuntu", "os": "ubuntu", "address": "192.0.2.20",
                          "hostKey": "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMTK44JZFt9K/uBv2nRMfOf9qu3wDOBjfHRIj7MRTPl9",
                          "accounts": ["run1"]}]}
                """);
        return file;
    }
}
