package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("documents")
class RepositorySnapshotFilterTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    // The repository's own settings hold the rule they set for every other.
    @Tag("documents")
    @Test
    void thisRepositoryHoldsTheShape() throws IOException {
        assertThat(
                        new CheckSnapshotFilter(new PrintStream(out), new PrintStream(err))
                                .check(Path.of("..")))
                .as("this repository: %s", err)
                .isZero();
    }
}
