package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Tests for the package installation scripts of an acceptance leg. */
class LegInstallTest {

    @Test
    void installsTheAgentInTheSameCommandAsPorelo() {
        // Neither 'dpkg -i' nor 'rpm -i' resolves a dependency, and installing porelo separately by
        // hand would prove less than an operator's own package manager does.
        assertThat(LegInstall.install("ubuntu", "https://x/artifactory", "porelo-agent-claude"))
                .contains("apt-get install -y -qq porelo porelo-agent-claude");
        assertThat(LegInstall.install("fedora", "https://x/artifactory", "porelo-agent-omp"))
                .contains("dnf install -y -q porelo porelo-agent-omp");
    }

    // Prevents one stalled mirror from holding a leg for its whole timeout, and a leg from failing
    // on its first package call: it boots a stock image, which holds no shared scripts.
    @Test
    void bringsTheRuleToAStockMachineAndRunsEachPackageCallUnderIt() {
        for (final String os : List.of("ubuntu", "fedora")) {
            final String script =
                    LegInstall.install(os, "https://x/artifactory", "porelo-agent-pi");

            assertThat(script)
                    .as(os)
                    .contains(". /usr/local/lib/porelo-fetch/pinned.sh && pinned_retry")
                    .contains("cat > /usr/local/lib/porelo-fetch/pinned.sh")
                    .doesNotContain("/root/porelo-pinned.sh");
            assertThat(script.indexOf("cat > /usr/local/lib/porelo-fetch/pinned.sh"))
                    .as(os + ": there before the first package call")
                    .isLessThan(script.indexOf(". /usr/local/lib/porelo-fetch/pinned.sh"));
            assertThat(
                            script.replace(SnapshotRecipe.fetchTools(), "")
                                    .lines()
                                    .filter(
                                            line ->
                                                    line.contains("-get install")
                                                            || line.contains("dnf install")
                                                            || line.contains("apt-get update")))
                    .as(os)
                    .isNotEmpty()
                    .allSatisfy(line -> assertThat(line).contains("pinned_retry"));
        }
    }

    @Test
    void keepsThePoreloRepositoryItsOwnSourceUnderTheSameLimits() {
        assertThat(LegInstall.install("ubuntu", "https://x/artifactory", "p"))
                .contains(
                        "echo \"deb [signed-by=/usr/share/keyrings/porelo.gpg] https://x/artifactory/porelo-dist-deb snapshots main\"")
                .contains("> /etc/apt/sources.list.d/porelo.list");
        assertThat(LegInstall.install("fedora", "https://x/artifactory", "p"))
                .contains("baseurl=https://x/artifactory/porelo-dist-rpm/snapshots")
                .contains("timeout=30")
                .contains("minrate=1024")
                .contains("retries=2");
    }

    @Test
    void installsACandidateByPathInThatSameCommand() {
        // A package built in the run and published nowhere still goes in beside porelo, so the
        // repository, the index and 'Depends: porelo' are all still exercised.
        assertThat(LegInstall.install("ubuntu", "https://x/artifactory", "/root/candidate/*.deb"))
                .contains("install -y -qq porelo /root/candidate/*.deb");
    }

    @Test
    void installsTheFilterAsAPreparedMachineHasIt() {
        // Measured on an agent repository's lease on 2026-09-29: with porelo alone, 'talk pass'
        // passed nothing and 'talk held' listed nothing, while the same scenario held on a prepared
        // machine.
        for (final String os : new String[] {"ubuntu", "fedora"}) {
            final String script = LegInstall.install(os, "https://x", "porelo-agent-pi");
            assertThat(script)
                    .contains("for p in porelo-message-sluice-filter; do")
                    .as("the local transport is retired")
                    .doesNotContain("porelo-message-transport-local");
            // After the command that installs porelo and any candidate, so a candidate filter wins.
            assertThat(script.indexOf("for p in")).isGreaterThan(script.indexOf("install -y -q"));
        }
        assertThat(LegInstall.install("ubuntu", "https://x", "p"))
                .contains("dpkg -s \"$p\" >/dev/null 2>&1 && continue");
        assertThat(LegInstall.install("fedora", "https://x", "p"))
                .contains("rpm -q \"$p\" >/dev/null 2>&1 && continue");
    }

    @Test
    void takesTheRepositoryAndItsKeyFromWhereThePackagesArePublished() {
        final String script =
                LegInstall.install(
                        "ubuntu", "https://fuinorg.jfrog.io/artifactory", "porelo-agent-pi");
        assertThat(script)
                .contains("https://fuinorg.jfrog.io/artifactory/porelo-dist-deb snapshots main");
        assertThat(script).contains("/api/security/keypair/porelo-packages/public");
        assertThat(
                        LegInstall.install(
                                "fedora",
                                "https://fuinorg.jfrog.io/artifactory",
                                "porelo-agent-pi"))
                .contains("https://fuinorg.jfrog.io/artifactory/porelo-dist-rpm/snapshots");
    }

    @Test
    void usesEachDistributionsOwnRepositoryFormat() {
        assertThat(LegInstall.install("fedora", "https://x", "p"))
                .contains("/etc/yum.repos.d/porelo.repo");
        assertThat(LegInstall.install("ubuntu", "https://x", "p"))
                .contains("/etc/apt/sources.list.d/porelo.list");
    }

    @Test
    void leavesNoPlaceholderUnreplaced() {
        assertThat(LegInstall.install("ubuntu", "https://x", "p"))
                .doesNotContainPattern("@[A-Z_0-9]+@");
        assertThat(LegInstall.install("fedora", "https://x", "p"))
                .doesNotContainPattern("@[A-Z_0-9]+@");
    }

    @Test
    void aReleaseLegInstallsFromTheReleasesChannel() {
        // The 0.4.0 tag legs installed from the snapshots the release had emptied, and stopped at
        // "Unable to locate package porelo".
        assertThat(LegInstall.install("ubuntu", "https://x/artifactory", AgentLeg.RELEASES, "p"))
                .contains("https://x/artifactory/porelo-dist-deb releases main")
                .doesNotContain("snapshots");
        assertThat(LegInstall.install("fedora", "https://x/artifactory", AgentLeg.RELEASES, "p"))
                .contains("baseurl=https://x/artifactory/porelo-dist-rpm/releases")
                .doesNotContain("snapshots");
        assertThat(LegInstall.install("ubuntu", "https://x/artifactory", "p"))
                .as("a leg that names no channel installs the snapshots, as before")
                .contains("porelo-dist-deb snapshots main");
        assertThatThrownBy(() -> LegInstall.install("ubuntu", "https://x", "nightly", "p"))
                .hasMessageContaining("neither snapshots nor releases");
    }

    @Test
    void aCandidateNeedsNoPackageName() throws IOException {
        // 'acceptance --candidate' documents that it needs no name, and 0.4.0 refused it with
        // "--package '' is not a package name".
        final AgentLeg.Options options =
                new AgentLeg.Options(
                        "ubuntu",
                        Kind.AMD64,
                        "https://packages.invalid",
                        "",
                        null,
                        Path.of("packages"),
                        false,
                        null,
                        1);
        assertThat(LegInstall.installs(options, candidate -> "'/root/candidate/a.deb'"))
                .isEqualTo("'/root/candidate/a.deb'");
        final AgentLeg.Options named =
                new AgentLeg.Options(
                        "ubuntu",
                        Kind.AMD64,
                        "https://packages.invalid",
                        "",
                        null,
                        null,
                        false,
                        null,
                        1);
        assertThatThrownBy(() -> LegInstall.installs(named, candidate -> "never"))
                .as("without a candidate the name is still checked")
                .hasMessageContaining("is not a package name");
    }
}
