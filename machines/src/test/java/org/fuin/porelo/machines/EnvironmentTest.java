package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Tests for what {@link Environment} reads. */
class EnvironmentTest {

    @Test
    void saysWhereTheTokenShouldComeFromWhenThereIsNone() {
        // Never an argument: /proc/<pid>/cmdline is world readable and neither supported
        // distribution mounts /proc with hidepid.
        assertThatThrownBy(() -> Environment.token((String) null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(Environment.API_TOKEN);
        assertThatThrownBy(() -> Environment.token("  ")).isInstanceOf(IllegalStateException.class);
        assertThat(Environment.token("a-token")).isEqualTo("a-token");
    }

    @Test
    void identifiesARunWellEnoughToNameAServerBy() {
        // A name built from a timestamp collides when two runs start in the same second, which is
        // what two pushes landing together produce - and the API refuses the second with "server
        // name is already used", failing a leg for a reason unrelated to the change.
        assertThat(Environment.runId("12345", "ubuntu"))
                .isNotEqualTo(Environment.runId("12346", "ubuntu"));
        assertThat(Environment.runId("12345", "ubuntu"))
                .isNotEqualTo(Environment.runId("12345", "fedora"));
    }

    @Test
    void namesTheLegSoTwoMatrixLegsAreNotOneRun() {
        // Both legs share GITHUB_RUN_ID, so the leg is what makes a server's label unique - and a
        // sweep deletes by that label. Without it each leg would delete the other's machine.
        assertThat(Environment.runId("12345", "ubuntu")).isEqualTo("12345-ubuntu");
        assertThat(Environment.runId("12345", "fedora")).isEqualTo("12345-fedora");
        assertThat(Environment.runId("12345", null)).isEqualTo("12345");
        assertThat(Environment.runId(null, null)).startsWith("local-");
        // Run by hand, the leg still has to reach the machine's name: several agents share one
        // cloud account, and a server nobody can attribute is one nobody dares delete and anybody
        // may delete by mistake. A timestamp makes it unique, not attributable.
        assertThat(Environment.runId(null, "acc-smith-claude-code-ubuntu"))
                .startsWith("local-")
                .endsWith("-acc-smith-claude-code-ubuntu");
    }

    @Test
    void keepsThePoolsLocksWhereEveryRunOfTheAccountFindsThem() {
        assertThat(Environment.poolState(java.util.Map.of("HOME", "/home/runner")))
                .isEqualTo(java.nio.file.Path.of("/home/runner/.local/state/porelo-machines/pool"));
        assertThat(Environment.poolState(java.util.Map.of("HOME", "/h", "XDG_STATE_HOME", "/s")))
                .isEqualTo(java.nio.file.Path.of("/s/porelo-machines/pool"));
    }

    @Test
    void currentEnvironmentNamesWinAndPreviousNamesRemainFallbacks() throws IOException {
        // Selecting the wrong account or key can rent a machine that cleanup cannot reach.
        assertThat(
                        Environment.apiToken(
                                Map.of(
                                        Environment.API_TOKEN,
                                        "current",
                                        Environment.OLD_API_TOKEN,
                                        "previous")))
                .as("the current token wins")
                .isEqualTo("current");
        assertThat(Environment.apiToken(Map.of(Environment.OLD_API_TOKEN, "previous")))
                .as("a previous caller still authenticates")
                .isEqualTo("previous");
        assertThat(
                        Environment.credential(
                                        Map.of(
                                                Environment.SSH_KEY,
                                                "current",
                                                Environment.OLD_SSH_KEY,
                                                "previous"),
                                        null)
                                .material())
                .as("the current key wins")
                .isEqualTo("current\n");
        assertThat(
                        Environment.credential(Map.of(Environment.OLD_SSH_KEY, "previous"), null)
                                .material())
                .as("a previous caller still connects")
                .isEqualTo("previous\n");
        for (final String blank : List.of("", " ", "\t\n")) {
            assertThat(
                            Environment.apiToken(
                                    Map.of(
                                            Environment.API_TOKEN,
                                            blank,
                                            Environment.OLD_API_TOKEN,
                                            "previous")))
                    .as("an empty or blank current token falls back to the previous name")
                    .isEqualTo("previous");
            assertThat(
                            Environment.credential(
                                            Map.of(
                                                    Environment.SSH_KEY,
                                                    blank,
                                                    Environment.OLD_SSH_KEY,
                                                    "previous"),
                                            null)
                                    .material())
                    .as("an empty or blank current key falls back to the previous name")
                    .isEqualTo("previous\n");
        }
        for (final Map<String, String> env :
                List.of(
                        Map.<String, String>of(),
                        Map.of(Environment.API_TOKEN, "", Environment.SSH_KEY, ""),
                        Map.of(Environment.API_TOKEN, " ", Environment.SSH_KEY, "\t\n"))) {
            assertThatThrownBy(() -> Environment.apiToken(env))
                    .as("no nonblank token under either name fails closed")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(Environment.API_TOKEN)
                    .hasMessageContaining(Environment.OLD_API_TOKEN);
            assertThatThrownBy(() -> Environment.credential(env, null))
                    .as("no nonblank key under either name fails closed")
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(Environment.SSH_KEY)
                    .hasMessageContaining(Environment.OLD_SSH_KEY);
        }
    }
}
