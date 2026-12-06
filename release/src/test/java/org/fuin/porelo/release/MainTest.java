package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {

    @TempDir Path directory;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private final List<URI> asked = new ArrayList<>();

    private final Web nothingYet =
            (address, headers) -> {
                asked.add(address);
                return Optional.empty();
            };

    @Test
    void anUnknownCommandIsNamedWithTheOnesThisBuildKnows() {
        assertThat(run("check-pins")).isEqualTo(2);
        assertThat(stderr())
                .contains("unknown command 'check-pins'")
                .contains("compare-bills")
                .contains("older than the caller");
    }

    // Prevents a measurement from being recorded in Git once the tracker's items hold it.
    @Test
    void theRemovedStageCommandIsAnUnknownOne() {
        assertThat(run("stage", "median", "M")).isEqualTo(2);
        assertThat(stderr()).contains("unknown command 'stage'").doesNotContain(", stage,");
    }

    @Test
    void theRemovedPlanCommandIsAnUnknownOne() {
        assertThat(run("plan", "check", "plan/0.6/plan.yml")).isEqualTo(2);
        assertThat(stderr())
                .contains("unknown command 'plan'")
                .doesNotContain(", plan,")
                .contains("check-citations");
    }

    // Prevents a workflow step that still calls the removed Markdown issue and story tools from
    // passing as if it had checked something.
    @Test
    void theRemovedIssueAndStoryCommandsAreUnknownOnes() {
        assertThat(run("issues", "check", "issues")).isEqualTo(2);
        assertThat(stderr()).contains("unknown command 'issues'");
        assertThat(run("stories", "check", "stories")).isEqualTo(2);
        assertThat(stderr())
                .contains("unknown command 'stories'")
                .doesNotContain(", issues,")
                .doesNotContain(", stories,");
    }

    @Test
    void aFaultInsideACommandIsUnansweredNeverAStop() throws IOException {
        final Web broken =
                (address, headers) -> {
                    throw new IllegalStateException("a bug, not an answer");
                };

        final int code =
                Main.run(
                        new String[] {"compare-bills", built(), "https://repo.example/bom.json"},
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8),
                        broken,
                        java.util.Map.of(),
                        (tree, manifest, lockfile, work) -> lockfile);

        assertThat(code).as("exit 1 would read as 'a person must look'").isEqualTo(2);
        assertThat(stderr()).contains("internal error").contains("a bug, not an answer");
    }

    @Test
    void noCommandIsAUsageErrorAndNotAStop() {
        assertThat(run()).isEqualTo(2);
    }

    /** Prevents dispatch from dropping the CPU baseline option before validation. */
    @Test
    void readsMarchFromTheCommandLine() {
        assertThat(
                        run(
                                "check-linkage",
                                "--declare",
                                "libc.so.6=GLIBC:2.34",
                                "--march",
                                "unknown",
                                "missing"))
                .as("an unknown baseline is usage before any binary is read")
                .isEqualTo(2);
        assertThat(stderr())
                .as("the command advertises the CPU baseline option")
                .contains("usage: check-linkage", "--march x86-64");
    }

    @Test
    void checkPackageNoticesIsDispatchedAndReadsTheDirectoryItIsGiven() {
        // An empty directory: the goal ran, and found no package rather than an unknown command.
        assertThat(run("check-package-notices", "porelo-agent-claude", directory.toString()))
                .isEqualTo(Stop.UNANSWERED);
        assertThat(stderr()).contains("no porelo-agent-claude .deb and .rpm in");
    }

    @Test
    void checkCommitsWithoutOneRangeIsAUsageErrorAndNotAPass() {
        // A workflow that lost its range must not read as a range with nothing wrong in it.
        assertThat(run("check-commits")).isEqualTo(2);
        assertThat(run("check-commits", "a..b", "c..d")).isEqualTo(2);
        assertThat(run("check-commits", "a..b", "--outsider")).isEqualTo(2);
        assertThat(stderr()).contains("usage: check-commits RANGE [--outside]");
    }

    @Test
    void checkCitationsTakesNoDirectoryOfOtherRepositories() {
        // A directory of other checkouts would make one repository's result depend on another's.
        assertThat(run("check-citations", "--checkouts", directory.toString(), "."))
                .as("the option is a usage error, not read: %s", stderr())
                .isEqualTo(2);
        assertThat(run("check-citations", "--checkouts=" + directory))
                .as("an option alone is no root to check: %s", stderr())
                .isEqualTo(2);
        assertThat(stderr()).contains("usage: check-citations [REPOSITORY ROOT, default .]");
    }

    @Test
    void compareBillsWithAMissingArgumentIsUnansweredNotAStop() {
        assertThat(run("compare-bills", "built.json")).isEqualTo(CompareBills.UNANSWERED);
        assertThat(asked).as("nothing may be fetched for a call that is not understood").isEmpty();
    }

    @Test
    void anUnknownOptionIsUnansweredRatherThanIgnored() throws IOException {
        assertThat(
                        run(
                                "compare-bills",
                                built(),
                                "http://example.invalid/b.json",
                                "--expect-move",
                                "x"))
                .isEqualTo(CompareBills.UNANSWERED);
        assertThat(stderr()).contains("'--expect-move'");
    }

    @Test
    void readsThePublishedBillFromTheAddressGiven() throws IOException {
        assertThat(run("compare-bills", built(), "https://repo.example/agent/1.0/bom.json"))
                .isEqualTo(0);
        assertThat(asked).containsExactly(URI.create("https://repo.example/agent/1.0/bom.json"));
    }

    @Test
    void takesExpectedMovesInBothSpellings() throws IOException {
        final String built = built();

        assertThat(
                        run(
                                "compare-bills",
                                "--expect-moved",
                                "a",
                                built,
                                "http://x.invalid/b",
                                "--expect-moved=b"))
                .isEqualTo(0);
        assertThat(asked).hasSize(1);
    }

    @Test
    void passesThePinAndTheAgeThrough() throws IOException {
        final java.util.Map<String, String> properties = new java.util.LinkedHashMap<>();
        properties.put("pin.fd.version", "10.5.0");
        properties.put("porelo.release.pin.fd.property", "pin.fd.version");
        properties.put(
                "porelo.release.pin.fd.upstream",
                "github-latest https://api.github.com/repos/fd/releases/latest");
        final String pom =
                Files.writeString(
                                directory.resolve("pom.xml"),
                                AgentRepository.pom(
                                        "porelo-agent-pi", "1.0.0-SNAPSHOT", "0.85.0", properties))
                        .toString();

        // The age is read, and an unreadable one stops the question before upstream is asked
        // anything.
        assertThat(run("upstream-version", "--pom", pom, "--pin", "fd", "--min-age", "soon"))
                .isEqualTo(2);
        assertThat(stderr()).contains("3d or 72h");
        assertThat(asked).isEmpty();
        // Asked of the pin's own upstream.
        assertThat(run("upstream-version", "--pom", pom, "--pin", "fd", "--min-age", "3d"))
                .isEqualTo(2);
        assertThat(asked)
                .containsExactly(URI.create("https://api.github.com/repos/fd/releases/latest"));
        assertThat(run("update", "11.0.0", "--pin=fd", "--dry-run", "--pom", pom)).isEqualTo(0);
        assertThat(out.toString(StandardCharsets.UTF_8))
                .contains("fd            10.5.0 -> 11.0.0")
                .contains("--dry-run: nothing written");
    }

    /** Prevents the command entry point from accepting a wait below the release age floor. */
    @Test
    void upstreamVersionRefusesAnAgeBelowThreeDays() {
        final AgentRepository claude =
                AgentRepository.claude(directory, "2.1.236", "1.0.0-SNAPSHOT");

        assertThat(run("upstream-version", "--pom", claude.pom().toString(), "--min-age", "2d"))
                .as("the command reports a refused age: %s", stderr())
                .isEqualTo(Stop.REFUSED);
        assertThat(stdout()).as("a refused command has no answer").isEmpty();
        assertThat(stderr())
                .as("the command identifies the age, the floor and the option")
                .contains("2d", "3d", "--min-age");
        assertThat(asked).as("a refused age never asks upstream anything").isEmpty();
    }

    @Test
    void addFetchedCliRecordsTheArtifactTheNamedPinsDigestNames() throws IOException {
        final String helper = "e".repeat(64);
        final AgentRepository codex =
                AgentRepository.codex(directory.resolve("codex"), "1.2.3", "d".repeat(64), helper);
        final String definition = codex.filteredTwo("1.2.3", "d".repeat(64), helper).toString();
        final String bill = built();

        assertThat(
                        run(
                                "add-fetched-cli",
                                bill,
                                definition,
                                "codex-code-mode-host",
                                "--pin",
                                "helper",
                                "--pom",
                                codex.pom().toString()))
                .as(stderr())
                .isEqualTo(0);
        assertThat(Files.readString(Path.of(bill)))
                .as("the helper's artifact, chosen by agent.helper.sha256")
                .contains("helper-x86_64.tar.gz")
                .contains(helper)
                .doesNotContain("codex-x86_64.tar.gz");
        assertThat(
                        run(
                                "add-fetched-cli",
                                bill,
                                definition,
                                "codex-code-mode-host",
                                "--pin",
                                "nope",
                                "--pom",
                                codex.pom().toString()))
                .as("a pin the pom does not declare is refused")
                .isEqualTo(1);
        assertThat(stderr()).contains("porelo.release.pin.nope.property");
    }

    @Test
    void addFetchedCliRefusesAPinItWasNotToldAboutAndChangesNothing() throws IOException {
        final AgentRepository codex =
                AgentRepository.codex(
                        directory.resolve("codex"), "1.2.3", "d".repeat(64), "e".repeat(64));
        final String definition =
                codex.filteredTwo("1.2.3", "d".repeat(64), "e".repeat(64)).toString();
        final String bill = built();
        final String before = Files.readString(Path.of(bill));

        assertThat(
                        run(
                                "add-fetched-cli",
                                bill,
                                definition,
                                "codex",
                                "--pin",
                                "nope",
                                "--pom",
                                codex.pom().toString()))
                .isEqualTo(1);
        assertThat(Files.readString(Path.of(bill)))
                .as("a refused pin writes nothing")
                .isEqualTo(before);
    }

    @Test
    void addFetchedCliRefusesAPomWithoutAPinRatherThanIgnoringIt() throws IOException {
        final String bill = built();

        assertThat(run("add-fetched-cli", bill, "agent.yaml", "codex", "--pom", "pom.xml"))
                .as("--pom alone would be read as if it chose an artifact")
                .isEqualTo(2);
        assertThat(stderr()).contains("--pom").contains("--pin");
    }

    private String built() throws IOException {
        return Files.writeString(directory.resolve("built.json"), CompareBillsTest.bill())
                .toString();
    }

    // The command reads a repository's settings and pom and answers by exit code.
    @Test
    void checksUpstreamSnapshotsByExitCode() throws IOException {
        final String settings =
                """
                <settings><servers><server><id>porelo-forge</id></server>
                <server><id>central-sonatype</id></server></servers><profiles>
                <profile><id>forge</id><repositories><repository><id>porelo-forge</id>
                <url>${env.MAVEN_SNAPSHOTS_URL}</url></repository></repositories>
                <pluginRepositories><pluginRepository><id>porelo-forge</id>
                <url>${env.MAVEN_SNAPSHOTS_URL}</url></pluginRepository></pluginRepositories></profile>
                <profile><id>upstream</id><repositories><repository><id>porelo-upstream-snapshots</id>
                <url>${env.MAVEN_UPSTREAM_SNAPSHOTS_URL}</url></repository></repositories>
                <pluginRepositories><pluginRepository><id>porelo-upstream-snapshots</id>
                <url>${env.MAVEN_UPSTREAM_SNAPSHOTS_URL}</url></pluginRepository></pluginRepositories>
                </profile>
                <profile><id>standard</id><repositories><repository><id>central</id>
                <url>https://example.org/</url></repository></repositories></profile>
                </profiles></settings>
                """;
        final Path root = Files.createDirectories(directory.resolve("repository"));
        assertThat(run("check-upstream-snapshots", root.toString())).isEqualTo(2);
        Files.writeString(root.resolve("settings.xml"), settings);
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        assertThat(run("check-upstream-snapshots", root.toString())).isEqualTo(0);
        Files.writeString(
                root.resolve("pom.xml"),
                "<project><repositories><repository><id>any</id></repository></repositories>"
                        + "</project>");
        assertThat(run("check-upstream-snapshots", root.toString())).isEqualTo(1);
        assertThat(run("check-upstream-snapshots", "a", "b")).isEqualTo(2);
        assertThat(stderr()).contains("check-upstream-snapshots [REPOSITORY ROOT, default .]");
    }

    private int run(String... args) {
        return Main.run(
                args,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                nothingYet,
                java.util.Map.of(),
                (tree, manifest, lockfile, work) -> lockfile);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private String stdout() {
        return out.toString(StandardCharsets.UTF_8);
    }
}
