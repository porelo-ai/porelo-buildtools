package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Tests for candidate package names and paths. */
class LegCandidatesTest {

    @Test
    void readsADebianPackageNameOffItsFileName() {
        assertThat(LegCandidates.packageName("porelo_0.1.0~snapshot.151_amd64.deb", ".deb"))
                .isEqualTo("porelo");
        assertThat(
                        LegCandidates.packageName(
                                "porelo-message-sluice-filter_1.0.0_amd64.deb", ".deb"))
                .as("a name full of dashes is still one name")
                .isEqualTo("porelo-message-sluice-filter");
    }

    @Test
    void readsAnRpmPackageNameOffItsFileName() {
        assertThat(LegCandidates.packageName("porelo-0.1.0-1.x86_64.rpm", ".rpm"))
                .isEqualTo("porelo");
        assertThat(LegCandidates.packageName("porelo-agent-claude-1.2.3-1.x86_64.rpm", ".rpm"))
                .isEqualTo("porelo-agent-claude");
    }

    /**
     * Two different packages are a set to install together - an agent repository builds several,
     * and so does the messaging one. Two builds of the same package are the ambiguity that is
     * refused, and the names have to tell the cases apart before either file is on a machine.
     */
    @Test
    void tellsTwoPackagesApartFromTwoBuildsOfOne() {
        assertThat(
                        LegCandidates.packageName(
                                "porelo-message-sluice-filter_1.0.0_amd64.deb", ".deb"))
                .isNotEqualTo(
                        LegCandidates.packageName(
                                "porelo-message-transport-local_1.0.0_amd64.deb", ".deb"));
        assertThat(LegCandidates.packageName("porelo_0.1.0~snapshot.150_amd64.deb", ".deb"))
                .isEqualTo(
                        LegCandidates.packageName("porelo_0.1.0~snapshot.151_amd64.deb", ".deb"));
    }

    @Test
    void aFileWithoutThatShapeIsItsOwnPackage() {
        assertThat(LegCandidates.packageName("something.deb", ".deb")).isEqualTo("something");
    }

    @Test
    void namesEachCandidateOnTheMachineQuotedSoAShellTakesItWhole() throws Exception {
        assertThat(
                        LegCandidates.candidatePaths(
                                List.of(
                                        "porelo_0.1.0~snapshot.151_amd64.deb",
                                        "porelo-agent-claude-1.2.3-1.x86_64.rpm",
                                        "porelo+extra.deb")))
                .isEqualTo(
                        "'/root/candidate/porelo_0.1.0~snapshot.151_amd64.deb'"
                                + " '/root/candidate/porelo-agent-claude-1.2.3-1.x86_64.rpm'"
                                + " '/root/candidate/porelo+extra.deb'");
    }

    @Test
    void refusesACandidateWhoseFileNameAShellWouldReadAsMoreThanAName() {
        // The name goes into a command run as root on the machine; a working tree is not trusted to
        // hold only what a build made there.
        for (final String name :
                new String[] {"a;echo.deb", "$(id).deb", "a b.deb", "a'b.deb", "-rf.deb"}) {
            assertThatThrownBy(
                            () -> LegCandidates.candidatePaths(List.of("porelo_1_amd64.deb", name)))
                    .as(name)
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining(name)
                    .hasMessageContaining("[A-Za-z0-9._+~-]");
        }
    }

    @Test
    void quotesTheOperatorsPackageAndRefusesOneThatIsNotAName() throws Exception {
        assertThat(LegCandidates.packageArgument("porelo-agent-claude"))
                .isEqualTo("'porelo-agent-claude'");
        assertThat(
                        LegInstall.install(
                                "ubuntu",
                                "https://x",
                                LegCandidates.packageArgument("porelo-agent-pi")))
                .contains("apt-get install -y -qq porelo 'porelo-agent-pi'");
        assertThatThrownBy(() -> LegCandidates.packageArgument("porelo-agent-pi; echo harmless"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("porelo-agent-pi; echo harmless")
                .hasMessageContaining("--package");
    }
}
