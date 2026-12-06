package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Tests for an agent's acceptance leg and shell quoting. */
class AgentLegTest {

    @Test
    void sendsTheSuitesCredentialOnItsInputNeverOnItsCommandLine() {
        // A command line is in the far shell's arguments for the whole suite, and in the message a
        // failed leg ends with.
        final AgentLeg.Remote suite =
                AgentLeg.acceptance(
                        Map.of(
                                "PORELO_E2E_OPENROUTER_API_KEY", "sk-or-v1-secret",
                                "PORELO_E2E_MODEL", "some/model",
                                "HOME", "/home/runner"));

        assertThat(suite.command())
                .as("the command line carries no value of the environment")
                .doesNotContain("sk-or-v1-secret")
                .doesNotContain("some/model")
                .endsWith("./acceptance.sh </dev/null");
        assertThat(suite.stdin())
                .as("each passed value, quoted for the shell, and nothing else of the environment")
                .isEqualTo(
                        "PORELO_E2E_OPENROUTER_API_KEY='sk-or-v1-secret'\n"
                                + "PORELO_E2E_MODEL='some/model'\n");
    }

    @Test
    void quotesACredentialSoAShellTakesItWhole() {
        // It travels as an environment assignment on the far shell, never as an argument: argv is
        // readable by every process on that machine.
        assertThat(AgentLeg.quote("plain")).isEqualTo("'plain'");
        assertThat(AgentLeg.quote("it's")).isEqualTo("'it'\\''s'");
        assertThat(AgentLeg.quote("a b; echo -n /marker")).isEqualTo("'a b; echo -n /marker'");
    }

    @Test
    void handsTheSuiteTheHostKeyARentedMachineWasMadeWith() {
        // Without it the suite's own connections accept whatever answers at the address.
        final String line = HostKeyPair.generate().publicLine();

        assertThat(AgentLeg.suite("192.0.2.7", HostKey.pinned(line), List.of()))
                .as("the suite's command")
                .contains(
                        "-Dporelo.acceptance.host=192.0.2.7",
                        "-Dporelo.acceptance.hostkey=" + line);
    }

    @Test
    void namesNoHostKeyForAMachineNobodyMadeOneFor() {
        // The kit then connects to the local virtual machines as it always has: the written risk.
        assertThat(AgentLeg.suite("192.0.2.10", HostKey.any("a local virtual machine"), List.of()))
                .as("the suite's command")
                .noneMatch(argument -> argument.startsWith("-Dporelo.acceptance.hostkey"));
    }

    @Test
    void theLegPassesKindAndAccountCountToItsMachineSource() {
        // Losing the count would rent one-account capacity for simultaneous scenarios.
        final RecordingMachines source = new RecordingMachines();
        final AgentLeg.Options options =
                new AgentLeg.Options(
                        "ubuntu",
                        Kind.AMD64_BUILD,
                        "https://packages.invalid",
                        "porelo-agent",
                        null,
                        null,
                        false,
                        null,
                        4);
        assertThatThrownBy(() -> AgentLeg.run(source, options, Keys.generated()))
                .as("the leg reaches the configured source")
                .hasMessage("acquisition recorded");
        final Spec request = source.requested.getFirst();
        assertThat(request.kind())
                .as("the leg preserves its requested capacity")
                .isEqualTo(Kind.AMD64_BUILD);
        assertThat(request.accounts()).as("all concurrent accounts reach the source").isEqualTo(4);
    }
}
