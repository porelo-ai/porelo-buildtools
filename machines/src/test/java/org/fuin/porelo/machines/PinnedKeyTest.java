package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Holds the one digest {@code downloads.yml} cannot read from Java to the constant the leg checks
 * the package key against.
 */
@Tag("documents")
class PinnedKeyTest {

    private static final Pattern KEY =
            Pattern.compile(
                    "url: https://fuinorg\\.jfrog\\.io/artifactory/api/security/keypair/porelo-packages/public\\s+"
                            + "sha256: ([0-9a-f]{64})");

    // Prevents a key pin that check-fetches and the mirror read from drifting away from the digest
    // a
    // leg really verifies the packages' key against.
    @Test
    void theKeyDigestDownloadsYmlPinsIsTheOneAgentLegChecks() throws IOException {
        final String document = Files.readString(Path.of("..", "downloads.yml"));

        final Matcher pinned = KEY.matcher(document);

        assertThat(pinned.find()).as("downloads.yml pins the package key at its address").isTrue();
        assertThat(pinned.group(1))
                .as("the digest downloads.yml pins for the key")
                .isEqualTo(AgentLeg.KEY_SHA256);
    }
}
