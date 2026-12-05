package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Tests for the values {@link Options} reads. */
class OptionsTest {

    @Test
    void aBranchRunInstallsTheSnapshotsAndAnUnknownChannelIsRefused() {
        final List<String> said = new ArrayList<>();
        assertThat(Options.channel(null, Map.of("GITHUB_REF_TYPE", "branch"), said::add))
                .isEqualTo("snapshots");
        assertThat(Options.channel(null, Map.of(), said::add)).isEqualTo("snapshots");
        assertThat(Options.channel("nightly", Map.of(), said::add)).isNull();
        assertThat(said).singleElement().asString().contains("snapshots or releases, not nightly");
    }

    @Test
    void anOptionGivenLastWithoutAValueIsRefusedByName() {
        final Options options = new Options(new String[] {"snapshot", "--os"});
        assertThat(options.next()).isTrue();
        assertThat(options.name()).isEqualTo("--os");
        assertThatThrownBy(options::value)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("option --os needs a value");
    }

    @Test
    void aCommandGivenAnOptionLastWithoutAValueFailsBeforeAnythingConnects() {
        assertThatThrownBy(
                        () ->
                                Main.run(
                                        new String[] {"snapshot", "--os"},
                                        message -> {},
                                        Map.of(),
                                        () -> {
                                            throw new AssertionError("something tried to connect");
                                        }))
                .as("Main.main turns this into exit 1 with the message")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("option --os needs a value");
    }
}
