package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("documents")
class RepositoryReadmesTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    @Tag("documents")
    void everyModuleOfThisRepositoryHasAReadmeLinkingItsSubmodules() {
        // check-readmes is this repository's own, so this test is the check.
        assertThat(
                        new CheckReadmes(
                                        new PrintStream(out, true, StandardCharsets.UTF_8),
                                        new PrintStream(err, true, StandardCharsets.UTF_8))
                                .check(Path.of("..")))
                .as(stderr())
                .isEqualTo(0);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
