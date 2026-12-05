package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("documents")
class RepositoryProvidersTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    @Tag("documents")
    void thisRepositoryNamesNoProviderOutsideItsImplementation() {
        assertThat(checkOverGit(Path.of(".."))).as(stderr()).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8))
                .as("what git tracks was read, not an empty list")
                .doesNotContain(": 0 text file(s) read");
    }

    private int checkOverGit(Path directory) {
        out.reset();
        err.reset();
        return new CheckProviders(stream(out), stream(err)).check(directory);
    }

    private static PrintStream stream(ByteArrayOutputStream bytes) {
        return new PrintStream(bytes, true, StandardCharsets.UTF_8);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
