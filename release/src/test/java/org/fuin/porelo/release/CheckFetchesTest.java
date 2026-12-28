package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * {@code check-fetches}: which commands are bare fetches, which files are searched, what passes.
 */
class CheckFetchesTest {

    @TempDir Path dir;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private static List<String> rules(String text) {
        return CheckFetches.scan(text, false).stream().map(CheckFetches.Finding::rule).toList();
    }

    private void write(String name, String text) throws IOException {
        final Path file = dir.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    /** Names the listing leaves out, as git leaves out what it does not track. */
    private final Set<String> untracked = new HashSet<>();

    // What git lists, as committed() keeps it: every file and every link to a file.
    private List<Path> tracked(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(path -> !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(Files::isRegularFile)
                    .filter(path -> !untracked.contains(root.relativize(path).toString()))
                    .toList();
        }
    }

    private int check() {
        return new CheckFetches(
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8),
                        this::tracked)
                .check(dir);
    }

    private String errors() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private void repository(String downloads) throws IOException {
        write("downloads.yml", downloads);
    }

    // Prevents each refused program from being missed.
    @Test
    void refusesEveryBareFetchProgram() {
        assertThat(rules("curl -fsSL https://example.org/f")).containsExactly("curl");
        assertThat(rules("wget https://example.org/f")).containsExactly("wget");
        assertThat(rules("apt-get install -y x")).containsExactly("apt-get install");
        assertThat(rules("apt-get -o Dpkg::Options=x update")).containsExactly("apt-get update");
        assertThat(rules("dnf -y install x")).containsExactly("dnf install");
        assertThat(rules("docker pull x@sha256:1")).containsExactly("docker pull");
        assertThat(rules("podman pull x")).containsExactly("podman pull");
        assertThat(rules("podman image pull x")).containsExactly("podman image pull");
        assertThat(rules("skopeo copy docker://a docker://b")).containsExactly("skopeo copy");
    }

    // Prevents text that only looks like a heredoc from hiding every command after it.
    @Test
    void searchesOnAfterWhatIsNoHeredoc() {
        for (final String line :
                List.of(
                        "echo 'missing<<PACKAGES'",
                        "echo \"missing<<PACKAGES\"",
                        "# cat <<PACKAGES",
                        "n=$((1<<PACKAGES))",
                        "read -r x <<< PACKAGES",
                        "cat <<PACKAGES")) {
            assertThat(rules(line + "\ncurl https://example.org/f"))
                    .as(line)
                    .containsExactly("curl");
        }
        assertThat(
                        rules(
                                "run: |\n  cat <<PACKAGES\n- run: curl https://example.org/f\n- run: |\n"
                                        + "  x\n  PACKAGES\n"))
                .as("a block that ends before the word")
                .containsExactly("curl");
        assertThat(rules("cat <<'PACKAGES' > f\ncurl x\nPACKAGES\nwget y"))
                .as("a real heredoc's body is text, what follows is not")
                .containsExactly("wget");
    }

    // Prevents a command behind a variable that may hold sudo, or nothing, from passing.
    @Test
    void findsAFetchBehindAVariable() {
        for (final String line :
                List.of(
                        "$sudo apt-get update",
                        "\"$sudo\" apt-get update",
                        "${sudo} apt-get update",
                        "${sudo:+sudo} apt-get update")) {
            assertThat(rules(line)).as(line).containsExactly("apt-get update");
        }
        assertThat(rules("\"$tool\" install curl")).isEmpty();
    }

    // Prevents a pin that names nothing from being found only by the publish that copies it.
    @Test
    void refusesAPinThatNamesNothing() throws IOException {
        repository(
                """
                hosts:
                  - host: example.org
                    kind: file
                    mechanism: pinned_fetch
                    pins:
                      - file: wrapper.properties
                        url: distributionUrlX
                        sha256: distributionSha256Sum
                      - definition: agent
                """);
        write(
                "wrapper.properties",
                "distributionUrl=https://example.org/f.zip\ndistributionSha256Sum="
                        + "a".repeat(64)
                        + "\n");
        write(".github/workflows/build.yml", "jobs: {}\n");

        assertThat(check()).as(errors()).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("distributionUrlX");
    }

    // Prevents a Build from being refused over a snapshot's file, whose version holds a tilde; at
    // its start a shell would read one as somebody's home.
    @ParameterizedTest
    @CsvSource({"setup-0.5.2~snapshot.7.sh, true", "~setup.sh, false"})
    void takesATildeOnlyInsideAPinsFileName(String name, boolean taken) throws IOException {
        repository(
                """
                hosts:
                  - host: example.org
                    kind: file
                    mechanism: pinned_fetch
                    pins:
                      - file: wrapper.properties
                        url: distributionUrl
                        sha256: distributionSha256Sum
                """);
        write(
                "wrapper.properties",
                "distributionUrl=https://example.org/"
                        + name
                        + "\ndistributionSha256Sum="
                        + "a".repeat(64)
                        + "\n");
        write(".github/workflows/build.yml", "jobs: {}\n");

        assertThat(check()).as(errors()).isEqualTo(taken ? 0 : Stop.REFUSED);
    }

    // Prevents a fetch hidden behind a prefix, a path, a pipe or a substitution.
    @Test
    void findsAFetchBehindPrefixesPathsPipesAndSubstitutions() {
        for (final String line :
                List.of(
                        "sudo curl x",
                        "sudo -E -u root curl x",
                        "env A=1 curl x",
                        "sudo env A=1 wget x",
                        "FOO=1 curl x",
                        "/usr/bin/curl x",
                        "\\curl x",
                        "timeout 30 curl x",
                        "nohup curl x &",
                        "echo a | curl x",
                        "echo a && curl x",
                        "false || curl x",
                        "echo a; curl x",
                        "x=$(curl x)",
                        "echo \"$(curl x)\"",
                        "echo `curl x`",
                        "(curl x)",
                        "if curl x; then :; fi",
                        "bash -c 'curl x'",
                        "sh -ec \"wget x\"",
                        "RUN curl x",
                        "run: curl x",
                        "- run: curl x",
                        "run: \"curl x\"",
                        "RUN [\"curl\", \"x\"]")) {
            assertThat(rules(line)).as(line).hasSize(1);
        }
    }

    // Prevents an escaped blank at a line's end from hiding the command on the next line.
    @Test
    void readsTheLineAfterABackslashFollowedByBlanksAsItsOwn() {
        for (final String end : List.of("\\ ", "\\\t", "\\  \t")) {
            assertThat(CheckFetches.scan("echo hi " + end + "\ncurl http://x\n", false))
                    .as("a line ending in a backslash and blanks")
                    .extracting(CheckFetches.Finding::line)
                    .containsExactly(2);
        }
    }

    // Prevents a continued line from hiding its command, and reports where the command starts.
    @Test
    void findsAFetchAfterALineContinuationAtTheLineItStartsOn() {
        final List<CheckFetches.Finding> findings =
                CheckFetches.scan("echo start\nset -e \\\n  && curl \\\n  -fsSL x\n", false);

        assertThat(findings)
                .singleElement()
                .satisfies(
                        finding -> {
                            assertThat(finding.line()).isEqualTo(2);
                            assertThat(finding.command()).startsWith("curl -fsSL x");
                        });
    }

    // Prevents a word that only names a fetch from being refused.
    @Test
    void lettsAWordThatOnlyNamesAFetchPass() {
        for (final String line :
                List.of(
                        "# curl x",
                        "echo curl x",
                        "echo \"curl x\"",
                        "echo 'apt-get install x'",
                        "printf '%s' \"docker pull\"",
                        "pinned_fetch https://example.org/f abc file",
                        "x --curl",
                        "command -v curl",
                        "which curl",
                        "apt-get remove x",
                        "apt-get -y -qq purge curl",
                        "dnf remove curl",
                        "docker run curlimages/curl",
                        "docker images",
                        "podman load -i a.tar",
                        "skopeo inspect docker://x",
                        "name: install curl",
                        "- curl",
                        "run: |",
                        "echo x # curl y",
                        "grep -q curl file",
                        "if: ${{ a && b }}",
                        "run: echo \"${{ github.event.curl }}\"")) {
            assertThat(rules(line)).as(line).isEmpty();
        }
    }

    // Prevents a heredoc's text from being read as commands.
    @Test
    void ignoresTheBodyOfAHeredoc() {
        assertThat(rules("cat <<'EOF' > f\ncurl x\nEOF\ncurl y\n")).containsExactly("curl");
    }

    // Prevents a script fed to a shell, or a substitution an unquoted heredoc runs, from hiding a
    // fetch as if it were plain text.
    @Test
    void findsAFetchInAHeredocThatAShellRunsOrASubstitutionOfAnUnquotedOne() {
        for (final String text :
                List.of(
                        "bash <<'EOF'\ncurl -fsSL https://example.org/x\nEOF\n",
                        "sudo sh -s <<EOF\ncurl -fsSL https://example.org/x\nEOF\n",
                        "RUN <<EOF\napt-get update && apt-get install -y foo\nEOF\n",
                        "cat <<EOF\n$(curl -fsSL https://example.org/x)\nEOF\n",
                        "cat <<EOF\nhello `wget https://example.org/x`\nEOF\n")) {
            assertThat(rules(text)).as(text).isNotEmpty();
        }
        for (final String text :
                List.of(
                        "cat <<'EOF'\n$(curl -fsSL https://example.org/x)\nEOF\n",
                        "cat <<EOF\ncurl is a tool\nEOF\n")) {
            assertThat(rules(text)).as(text).isEmpty();
        }
    }

    // Prevents a comment that ends in a backslash, an escaped backslash or a split word from
    // joining the next line, which hides its fetch or invents one.
    @Test
    void joinsOnlyALineThatReallyContinues() {
        assertThat(rules("# keep C:\\\ncurl -fsSL https://example.org/x")).containsExactly("curl");
        assertThat(rules("echo foo \\\\\ncurl -fsSL https://example.org/x"))
                .containsExactly("curl");
        assertThat(rules("cu\\\nrl -fsSL https://example.org/x")).containsExactly("curl");
        assertThat(rules("echo a \\\n  && curl x")).containsExactly("curl");
    }

    // Prevents the long module names of Ansible's shell, command and raw from bypassing the check.
    @Test
    void findsAFetchInAFullyNamedAnsibleShellTask() {
        for (final String line :
                List.of(
                        "  ansible.builtin.shell: curl -fsSL https://example.org/x",
                        "- ansible.legacy.command: wget https://example.org/x",
                        "  raw: curl https://example.org/x")) {
            assertThat(rules(line)).as(line).hasSize(1);
        }
    }

    // Prevents a RUN flag or the exec form with a shell from hiding what the instruction runs.
    @Test
    void findsAFetchInARunWithFlagsOrInExecFormWithAShell() {
        for (final String line :
                List.of(
                        "RUN --network=default curl -fsSL https://example.org/x",
                        "RUN --mount=type=cache,target=/var/cache/apt apt-get update",
                        "RUN [\"sh\", \"-c\", \"apt-get install -y foo\"]",
                        "RUN [\"bash\", \"-c\", \"echo ok && curl -fsSL https://example.org/x\"]")) {
            assertThat(rules(line)).as(line).hasSize(1);
        }
    }

    // Prevents a trailing YAML comment from making the quoted command one unreadable word.
    @Test
    void findsAFetchInAQuotedRunValueWithATrailingComment() {
        assertThat(rules("- run: \"curl -fsSL https://example.org/x\" # download"))
                .containsExactly("curl");
        assertThat(rules("- run: 'wget https://example.org/x' # download")).containsExactly("wget");
    }

    // Prevents a quoted parenthesis inside a substitution from ending it early and hiding the rest.
    @Test
    void findsAFetchAfterAQuotedParenthesisInASubstitution() {
        assertThat(rules("x=$(echo \")\"; curl -fsSL https://example.org/x)"))
                .containsExactly("curl");
    }

    // Prevents a substitution inside a parameter expansion from being jumped over.
    @Test
    void findsAFetchInsideAParameterExpansion() {
        assertThat(rules("echo ${x:-$(curl -fsSL https://example.org/x)}")).containsExactly("curl");
    }

    // Prevents a redirection in front of the command from standing in for its name.
    @Test
    void findsAFetchBehindALeadingRedirection() {
        for (final String line :
                List.of(
                        "</dev/null curl -fsSL https://example.org/x",
                        ">out.tgz curl -fsSL https://example.org/x",
                        "2>&1 curl -fsSL https://example.org/x",
                        "> out.tgz curl -fsSL https://example.org/x")) {
            assertThat(rules(line)).as(line).containsExactly("curl");
        }
    }

    // Prevents an option after the program from making the whole call count as a query.
    @Test
    void findsAFetchAfterACommandBuiltinWhoseOnlyLaterOptionIsAnArgumentOfTheProgram() {
        assertThat(rules("command curl -v https://example.org/x")).containsExactly("curl");
        assertThat(rules("command -v curl")).isEmpty();
    }

    // Prevents an option with a value from hiding the verb, and a shell flag in capitals or a
    // split string from hiding the script.
    @Test
    void findsAFetchBehindOptionsWithValuesAndOtherFlagForms() {
        for (final String line :
                List.of(
                        "docker -H unix:///var/run/docker.sock pull ubuntu",
                        "podman --root /var/lib/containers pull ubuntu",
                        "skopeo --override-os linux copy docker://a oci-archive:b",
                        "dnf --enablerepo fedora install foo",
                        "apt-get --option Dpkg::Options=x install foo",
                        "env -S \"curl -fsSL https://example.org/x\"",
                        "timeout --signal TERM 30 curl -fsSL https://example.org/x",
                        "bash -Ec 'curl -fsSL https://example.org/x'")) {
            assertThat(rules(line)).as(line).hasSize(1);
        }
    }

    // Prevents the rule's own retry from being refused, and a hidden fetch from passing under it.
    @Test
    void acceptsADirectCallUnderPinnedRetryAndFindsOneInsideAFunction() {
        assertThat(rules("pinned_retry --attempt 60 'the key' curl -fsSL https://example.org/k"))
                .isEmpty();
        assertThat(rules("pinned_retry 'the list' apt-get update")).isEmpty();
        assertThat(rules("fetch_all() {\n  curl -fsSL x\n}\npinned_retry 'all' fetch_all\n"))
                .containsExactly("curl");
        assertThat(rules("pinned_retry a curl x | curl y")).containsExactly("curl");
    }

    // Prevents Ansible's fetching modules from passing in a directory that is named.
    @Test
    void refusesAnsibleFetchingModulesOnlyWhereAsked() {
        final String tasks =
                "- name: a\n  ansible.builtin.get_url:\n    url: x\n- uri:\n    url: y\n"
                        + "- name: c\n  apt:\n    name: z\n- name: d\n  ansible.builtin.apt:\n    name: z\n"
                        + "# get_url:\n- name: e\n  apt_key:\n    url: q\n";

        assertThat(CheckFetches.scan(tasks, true))
                .extracting(CheckFetches.Finding::rule)
                .containsExactly(
                        "Ansible ansible.builtin.get_url",
                        "Ansible uri",
                        "Ansible apt",
                        "Ansible ansible.builtin.apt");
        assertThat(CheckFetches.scan(tasks, false)).isEmpty();
    }

    // Prevents a planted curl in a workflow from passing, and names file, line and command.
    @Test
    void refusesAPlantedCurlInAWorkflowNamingFileLineAndCommand() throws IOException {
        repository("hosts: []\n");
        write(
                ".github/workflows/build.yml",
                "jobs:\n  b:\n    steps:\n      - run: |\n          echo ok\n          curl -fsSL https://example.org/x\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors())
                .contains(
                        ".github/workflows/build.yml:6: bare curl: curl -fsSL https://example.org/x");
    }

    // Prevents a planted get_url in a role from passing when roles is named, and from being
    // searched when it is not.
    @Test
    void refusesAPlantedGetUrlInARoleWhenRolesIsNamed() throws IOException {
        write(".github/workflows/build.yml", "jobs: {}\n");
        write(
                "roles/a/tasks/main.yml",
                "- name: x\n  ansible.builtin.get_url:\n    url: https://example.org/x\n");
        repository("hosts: []\n");

        assertThat(check()).as("not named, not searched").isZero();

        repository("hosts: []\ncheck: [roles]\n");
        err.reset();

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors())
                .contains("roles/a/tasks/main.yml:2: bare Ansible ansible.builtin.get_url");
    }

    // Prevents a directory whose only files are exempt from reading as one that holds nothing.
    @Test
    void countsADirectoryWhoseOnlyFilesAreExempt() throws IOException {
        write(".github/workflows/w.yml", "run: echo ok\n");
        write("roles/a/tasks/main.yml", "- ansible.builtin.get_url:\n    url: x\n");
        repository(
                "hosts: []\ncheck: [roles]\nexempt:\n  - {file: roles/a/tasks/main.yml, reason: a local address}\n");

        assertThat(check()).as(errors()).isZero();
    }

    // Prevents each searched place from being skipped: the four of the form.
    @Test
    void searchesWorkflowsActionsBuildContainerfilesAndPoreloYml() throws IOException {
        repository("hosts: []\n");
        for (final String file :
                List.of(
                        ".github/workflows/w.yml",
                        ".github/actions/a/action.yml",
                        "build/step.sh",
                        "images/Containerfile",
                        "other/Dockerfile.dev",
                        "porelo.yml")) {
            write(file, "run: wget x\n");
        }

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors().lines().filter(line -> line.contains("bare wget")).count())
                .isEqualTo(6);
    }

    // Prevents the shared scripts from being refused for the fetch they exist to make.
    @Test
    void letsTheSharedScriptsAndExemptFilesThrough() throws IOException {
        write(".github/actions/porelo-fetch/pinned.sh", "curl -fsSL x\n");
        write(".github/workflows/w.yml", "run: echo ok\n");
        write("porelo.yml", "image:\n  run: |\n    RUN curl x\n");
        repository("hosts: []\nexempt:\n  - {file: porelo.yml, reason: cannot COPY}\n");

        assertThat(check()).as(errors()).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8))
                .contains("1 files searched, 0 bare fetches");
    }

    // Prevents an exemption of a file that is gone from outliving it.
    @Test
    void refusesAnExemptFileThatIsGone() throws IOException {
        write(".github/workflows/w.yml", "run: echo ok\n");
        repository("hosts: []\nexempt:\n  - {file: gone.sh, reason: x}\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("exempt names gone.sh, which is no file");
    }

    // Prevents a check that reaches nothing from passing.
    @Test
    void failsWhenNothingIsSearchedOrANamedDirectoryHoldsNothing() throws IOException {
        repository("hosts: []\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("no file was searched");

        write(".github/workflows/w.yml", "run: echo ok\n");
        Files.createDirectories(dir.resolve("roles"));
        repository("hosts: []\ncheck: [roles]\n");
        err.reset();

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("roles, which holds no file to search");

        repository("hosts: []\ncheck: [missing]\n");
        err.reset();

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("missing, which is no directory");
    }

    // Prevents a repository without downloads.yml, or with a fault in it, from passing.
    @Test
    void failsClosedWithoutAReadableDownloadsFile() throws IOException {
        write(".github/workflows/w.yml", "run: echo ok\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("downloads.yml");

        repository("hosts: []\nbogus: 1\n");
        err.reset();

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("downloads.yml: bogus is no key of this form");
    }

    // Prevents a tracked link from leading the search out of the repository.
    @Test
    void refusesATrackedLinkOutOfTheRepository() throws IOException {
        final Path outside = Files.createTempDirectory("outside-");
        try {
            Files.writeString(outside.resolve("x.sh"), "echo marker\n");
            write(".github/workflows/w.yml", "run: echo ok\n");
            Files.createDirectories(dir.resolve("build"));
            Files.createSymbolicLink(dir.resolve("build/x.sh"), outside.resolve("x.sh"));
            repository("hosts: []\n");

            assertThat(check()).isEqualTo(Stop.REFUSED);
            assertThat(errors()).contains("build/x.sh is a link out of the repository");
        } finally {
            Files.deleteIfExists(outside.resolve("x.sh"));
            Files.deleteIfExists(outside);
        }
    }

    // Prevents ignored output, such as a build folder's Containerfile, from being read.
    @Test
    void doesNotReadAFileGitDoesNotTrack() throws IOException {
        write(".github/workflows/w.yml", "run: echo ok\n");
        write("target/Containerfile", "RUN curl x\n");
        write("build/generated.sh", "curl x\n");
        untracked.add("target/Containerfile");
        untracked.add("build/generated.sh");
        repository("hosts: []\n");

        assertThat(check()).as(errors()).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("1 files searched");
    }

    // Prevents the same planted fetch from passing once it is tracked.
    @Test
    void readsAFileGitTracks() throws IOException {
        write(".github/workflows/w.yml", "run: echo ok\n");
        write("build/generated.sh", "curl x\n");
        repository("hosts: []\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("build/generated.sh:1: bare curl");
    }

    // Prevents a bare fetch in an unpacked source archive, which has no .git, from going unfound.
    @Test
    void findsAFetchOutsideAGitCheckout() throws IOException {
        write(".github/workflows/w.yml", "run: curl x\n");
        repository("hosts: []\n");

        final int code =
                new CheckFetches(
                                new PrintStream(out, true, StandardCharsets.UTF_8),
                                new PrintStream(err, true, StandardCharsets.UTF_8))
                        .check(dir);

        assertThat(code).isEqualTo(Stop.REFUSED);
        assertThat(errors())
                .contains(".github/workflows/w.yml:1: bare ")
                .doesNotContain("git checkout");
    }

    // Prevents a git that fails from reading as a repository with nothing tracked.
    @Test
    void cannotAnswerWhenGitFails() throws IOException {
        write(".github/workflows/w.yml", "run: echo ok\n");
        repository("hosts: []\n");
        Files.writeString(dir.resolve(".git"), "gitdir: /nonexistent\n");

        final int code =
                new CheckFetches(
                                new PrintStream(out, true, StandardCharsets.UTF_8),
                                new PrintStream(err, true, StandardCharsets.UTF_8))
                        .check(dir);

        assertThat(code).isEqualTo(Stop.UNANSWERED);
        assertThat(errors()).contains("git ls-files");
    }

    /** Prevents a folder without .git, such as an unpacked source archive, from going unread. */
    @Test
    void readsEveryFileButBuildOutputWhereThereIsNoCheckout() throws IOException {
        write("scripts/get.sh", "echo marker\n");
        write("build/tools.sh", "echo marker\n");
        write("target/made.sh", "echo marker\n");
        write("build/target/made.sh", "echo marker\n");
        write("module/build/made.sh", "echo marker\n");
        write("node_modules/tool/run.sh", "echo marker\n");

        assertThat(CheckFetches.repositoryFiles(dir))
                .extracting(path -> dir.relativize(path).toString().replace('\\', '/'))
                .contains("scripts/get.sh", "build/tools.sh")
                .doesNotContain(
                        "target/made.sh",
                        "build/target/made.sh",
                        "module/build/made.sh",
                        "node_modules/tool/run.sh");
    }

    private static final String A = "a".repeat(64);

    private static final String B = "b".repeat(64);

    private static final String NONE = "hosts: []\n";

    /** A downloads.yml that names one pin, by the text after {@code pins:}. */
    private static String naming(String pin) {
        return "hosts:\n  - host: example.org\n    kind: file\n    mechanism: pinned_fetch\n"
                + "    pins:\n      - "
                + pin
                + "\n";
    }

    private void searchable() throws IOException {
        write("build/step.sh", "echo marker\n");
    }

    // Prevents a pinned file without a second copy from being found only by the Build its host's
    // outage breaks.
    @Test
    void refusesAPinDownloadsYmlDoesNotName() throws IOException {
        searchable();
        repository(NONE);
        write("tool/pins/x", "https://example.org/x.json " + A + "\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("tool/pins/x:1:").contains("https://example.org/x.json");

        repository(naming("file: tool/pins/x"));
        assertThat(check()).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8))
                .contains("1 pins compared, 0 not named in downloads.yml");
    }

    // Prevents a second pin in a file whose first is named from passing by the file's name.
    @Test
    void comparesEachDigestAndNotTheFile() throws IOException {
        searchable();
        write(
                "tool/pins/x",
                "https://example.org/x.json " + A + "\nhttps://example.org/y.json " + B + "\n");
        repository(naming("{url: 'https://example.org/x.json', sha256: " + A + "}"));

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("tool/pins/x:2:").doesNotContain("tool/pins/x:1:");
    }

    // Prevents a pin from passing because it is written as a mapping, a property or a constant.
    @Test
    void findsEachFormWithItsLine() throws IOException {
        searchable();
        repository(NONE);
        write(
                "tools.yml",
                "tools:\n  - name: t\n    url: https://example.org/t\n    sha256: " + A + "\n");
        write(
                "wrapper.properties",
                "distributionUrl=https\\://example.org/d.zip\ndistributionSha256Sum=" + A + "\n");
        write("ci/prepare.sh", "idea=https://example.org/i.tar.gz\nidea_sha256=" + A + "\ncd /\n");
        write(
                "corpus/tools.conf",
                "readonly TOOL_URL=\"https://example.org/t\"\nreadonly TOOL_SHA256='"
                        + A
                        + "' # x\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors())
                .contains(
                        "tools.yml:4:",
                        "wrapper.properties:2:",
                        "ci/prepare.sh:2:",
                        "corpus/tools.conf:2:");
        assertThat(errors().lines()).hasSize(4);
    }

    // Prevents the wrong architecture's address from being named beside a digest.
    @Test
    void namesTheAddressNextToADigestSetTwice() throws IOException {
        searchable();
        repository(NONE);
        write(
                "ci/get.sh",
                "case $1 in\nx)\n  tool=https://example.org/x86\n  tool_sha256="
                        + A
                        + "\n  ;;\na)\n  tool=https://example.org/arm\n  tool_sha256="
                        + B
                        + "\n  ;;\nesac\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors().lines())
                .hasSize(2)
                .anyMatch(line -> line.contains(":4:") && line.contains("example.org/x86"))
                .anyMatch(line -> line.contains(":8:") && line.contains("example.org/arm"));
    }

    // Prevents an example in a document, a test's data or an address of variables from being
    // refused.
    @Test
    void letsThroughWhatIsNoPin() throws IOException {
        searchable();
        repository(NONE);
        final String pin = "https://example.org/x.json " + A + "\n";
        write("README.md", pin);
        write("doc/pins.txt", pin);
        write("CHANGELOG", pin);
        write("module/src/test/resources/pins", pin);
        write(".github/actions/porelo-fetch/list", pin);
        write("ci/get.sh", "T_URL=https://example.org/$V/t\nT_SHA256=" + A + "\nother_sha256=" + B);

        assertThat(check()).as(errors()).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("0 pins compared");
    }

    // Prevents the reason in downloads.yml from being ignored for a pin.
    @Test
    void letsAnExemptFilesPinThrough() throws IOException {
        searchable();
        write("ci/get.sh", "idea=https://example.org/i\nidea_sha256=" + A + "\n");
        repository(NONE + "exempt:\n  - {file: ci/get.sh, reason: no second copy by decision}\n");

        assertThat(check()).as(errors()).isZero();
    }

    // Prevents a file that cannot be parsed from counting as one that holds no pin, and one without
    // an address and a digest from turning a Build red.
    @Test
    void refusesAFileOfPinsItCannotParse() throws IOException {
        searchable();
        repository(NONE);
        write("tools.yml", "sha256: [\n");
        assertThat(check()).as(errors()).isZero();

        write("tools.yml", "url: https://example.org/t\nsha256: " + A + "\nx: [\n");
        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("tools.yml");
    }

    // Prevents a pin from passing because its address is merged in or shares its digest's line.
    @Test
    void findsAMergedMappingAndTwoConstantsOnOneLine() throws IOException {
        searchable();
        repository(NONE);
        write(
                "tools.yml",
                "base: &base\n  url: https://example.org/a\ntool:\n  <<: *base\n  sha256: "
                        + A
                        + "\n");
        write("ci/get.sh", "idea=https://example.org/i; idea_sha256=" + B + "\n");
        write("ci/other.sh", "idea=https://example.org/i\nIDEA_sha256=" + B + "\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(errors()).contains("tools.yml:5:", "ci/get.sh:1:").doesNotContain("other.sh");
    }
}
