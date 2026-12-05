package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link LeaseCommand}'s arguments.
 *
 * <p><strong>Nothing here can reach the API, by construction.</strong> An earlier version of this
 * test called the real entry point and asserted that it refused for want of a token. It passed
 * here, where nothing sets one, and on CI - where the workflow does - it authenticated against the
 * real project, ran {@code sweep --mine}, and deleted the server the build was running on. So the
 * way in is a {@link Supplier} the test controls, and every test below hands over one that fails
 * the test if anything asks it for a connection.
 */
class LeaseCommandTest {

    /** A sink a test can read, so nothing reaches a job's annotations. */
    private static final Consumer<String> QUIET = message -> {};

    /** Fails the test rather than opening anything, so a parsing test cannot become a sweep. */
    private static final Supplier<Machines> NEVER =
            () -> {
                throw new AssertionError(
                        "the arguments were accepted and something tried to connect");
            };

    @Test
    void takesATimeLimitAndGoesOnToRent() {
        // Accepted means it went on to rent a machine - which NEVER refuses, so the test ends
        // there.
        assertThatThrownBy(
                        () ->
                                Main.run(
                                        new String[] {"lease", "--os", "ubuntu", "--for", "360"},
                                        QUIET,
                                        NEVER))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("tried to connect");
    }

    @Test
    void aLeaseTakesACandidateSoItCanRunThePoreloNobodyPushedYet() {
        assertThatThrownBy(
                        () ->
                                Main.run(
                                        new String[] {
                                            "lease", "--os", "ubuntu", "--candidate", "packages"
                                        },
                                        QUIET,
                                        NEVER))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("tried to connect");
    }
}
