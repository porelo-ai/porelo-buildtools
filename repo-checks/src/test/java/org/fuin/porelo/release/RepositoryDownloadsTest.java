package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("documents")
class RepositoryDownloadsTest {

    // Prevents this repository's own file from drifting from the form or from where its pins live.
    @Tag("documents")
    @Test
    void readsThisRepositorysOwnFile() throws Stop {
        final Path root = Path.of("..");

        final Downloads downloads = Downloads.read(root);
        final Downloads.Pins pins = downloads.resolve(root);

        assertThat(downloads.hosts()).isNotEmpty();
        assertThat(pins.files())
                .extracting(PinnedMirror.Pin::name)
                .contains("apache-maven-3.9.15-bin.zip", "public");
        assertThat(pins.images())
                .as("the machine images are the pom's, which collect adds, not this file's")
                .isEmpty();
    }
}
