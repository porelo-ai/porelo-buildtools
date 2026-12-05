package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SweepCommand}'s arguments and refusals.
 *
 * <p><strong>Nothing here can reach the API, by construction.</strong> An earlier version of this
 * test called the real entry point and asserted that it refused for want of a token. It passed
 * here, where nothing sets one, and on CI - where the workflow does - it authenticated against the
 * real project, ran {@code sweep --mine}, and deleted the server the build was running on. So the
 * way in is a {@link Supplier} the test controls, and every test below hands over one that fails
 * the test if anything asks it for a connection.
 */
class SweepCommandTest {

    /** A sink a test can read, so nothing reaches a job's annotations. */
    private static final Consumer<String> QUIET = message -> {};

    /** Fails the test rather than opening anything, so a parsing test cannot become a sweep. */
    private static final Supplier<Machines> NEVER =
            () -> {
                throw new AssertionError(
                        "the arguments were accepted and something tried to connect");
            };

    @Test
    void saysWhatIsWrongWithoutAnnotatingAnybodysJob() throws IOException {
        // Every '::error::' line GitHub sees becomes an annotation, including one a unit test
        // caused on purpose - and gating on GITHUB_ACTIONS could not help, because the tests run
        // inside CI where it is set. So a test hands over its own sink and nothing is printed.
        final List<String> said = new ArrayList<>();
        assertThat(Main.run(new String[] {"sweep", "--nonsense"}, said::add, NEVER)).isEqualTo(2);
        assertThat(said).containsExactly("unknown option: --nonsense");
    }

    @Test
    void refusesAnOptionItDoesNotKnowRatherThanIgnoringIt() throws IOException {
        // An ignored option in a sweep means deleting on a rule nobody asked for, or not deleting
        // on one they did.
        assertThat(Main.run(new String[] {"sweep", "--nonsense"}, QUIET, NEVER)).isEqualTo(2);
    }

    @Test
    void refusesToSweepByAgeAndNamesWhatDeletesServersInUse() throws IOException {
        // '--older-than 0 --now' deleted every server in use. Refused whatever the number, so a
        // caller still sweeping by age fails rather than going on under a rule it did not ask for.
        final List<String> said = new ArrayList<>();
        assertThat(Main.run(new String[] {"sweep", "--older-than", "0", "--now"}, said::add, NEVER))
                .isEqualTo(2);
        assertThat(said)
                .as("the refusal names the option that deletes servers within their time")
                .singleElement()
                .asString()
                .contains("--including-in-use");
        assertThat(Main.run(new String[] {"sweep", "--older-than", "60", "--now"}, QUIET, NEVER))
                .as("the hourly sweep's old line is refused too, before anything connects")
                .isEqualTo(2);
    }

    @Test
    void sweepOfAJobThatTookThePoolPassesWithoutAProviderToken() throws IOException {
        assertThat(
                        Main.run(
                                new String[] {"sweep", "--mine"},
                                QUIET,
                                Map.of(Environment.POOL, "/etc/porelo-host/pool/pool.json"),
                                NEVER))
                .as("a job on the host's forge rented nothing from a provider")
                .isZero();
    }

    @Test
    void sweepOfAJobWithAProviderTokenStillSweepsBesideThePool() {
        assertThatThrownBy(
                        () ->
                                Main.run(
                                        new String[] {"sweep", "--mine"},
                                        QUIET,
                                        Map.of(
                                                Environment.POOL,
                                                "/etc/porelo-host/pool/pool.json",
                                                Environment.API_TOKEN,
                                                "token"),
                                        NEVER))
                .as("with a token the job may have rented, so its servers are looked for")
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("tried to connect");
        assertThatThrownBy(() -> Main.run(new String[] {"sweep", "--mine"}, QUIET, Map.of(), NEVER))
                .as("without the pool nothing changes")
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("tried to connect");
    }
}
