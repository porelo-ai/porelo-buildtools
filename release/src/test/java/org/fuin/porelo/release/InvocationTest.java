package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Tests for {@link Invocation}. */
class InvocationTest {

    @Test
    void doesNotPrintTheEnvironmentItHolds() {
        final PrintStream nowhere =
                new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8);
        final Invocation call =
                new Invocation(
                        nowhere,
                        nowhere,
                        (address, headers) -> Optional.empty(),
                        Map.of("JF_ACCESS_TOKEN", "marker-value"),
                        (tree, manifest, lockfile, work) -> lockfile);

        assertThat(call.toString())
                .as("the environment holds the job's tokens, so only its size is named")
                .doesNotContain("marker-value")
                .doesNotContain("JF_ACCESS_TOKEN")
                .contains("1");
    }
}
