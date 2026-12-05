package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@code .github/actions/maven-cache-keep/maven-cache-keep.sh}, the steps of the one
 * action that saves a Porelo repository's Maven cache: which job status it refuses, whether the job
 * fetched, and which version directories it drops before the save. Each step runs as the action
 * runs it, with a home and a workspace of the test's own and harmless input.
 */
@Tag("integration")
class MavenCacheKeepTest {

    private static final Path SCRIPT =
            Path.of("../.github/actions/maven-cache-keep/maven-cache-keep.sh");

    @TempDir Path dir;

    private String homeName = "home";

    private Path home() throws IOException {
        return Files.createDirectories(dir.resolve(homeName));
    }

    private Path workspace() throws IOException {
        return Files.createDirectories(dir.resolve("workspace"));
    }

    // Prevents a job status that is no status of a job from being read as a failed or a
    // successful job.
    @Test
    void anUnknownJobStatusIsRefused() throws Exception {
        for (final String status : List.of("", "Success", "ok", "success\nfailure")) {
            final Result run = check(status);

            assertThat(run.exit()).as("exit for '%s'", status).isEqualTo(1);
            assertThat(run.output()).contains("job-status");
        }
    }

    // Prevents a status GitHub or Forgejo really sets from being refused, which would fail every
    // job at its last step.
    @Test
    void everyStatusOfAJobPasses() throws Exception {
        for (final String status : List.of("success", "failure", "cancelled", "skipped")) {
            final Result run = check(status);

            assertThat(run.exit()).as("exit for %s:%n%s", status, run.output()).isZero();
        }
    }

    // Prevents a misspelled step name of the action from doing nothing and passing.
    @Test
    void anUnknownStepIsRefused() throws Exception {
        final Result run = step("unknown", Map.of());

        assertThat(run.exit()).isEqualTo(1);
        assertThat(run.output()).contains("unknown").contains("none of check, fetched and drop");
    }

    // Prevents a cache from being saved when pinned-jdk restored none in this job, and the
    // repository from being touched then.
    @Test
    void nothingIsSavedWithoutTheMarkerOfThePinnedJdk() throws Exception {
        Files.createDirectories(home().resolve(".m2/repository/a"));
        Files.writeString(home().resolve(".m2/repository/a/a.jar"), "x");

        final Result run = step("fetched", Map.of());

        assertThat(run.exit()).as("exit:%n%s", run.output()).isZero();
        assertThat(output()).isEqualTo("save=false\n");
        assertThat(home().resolve(".m2/repository/a/a.jar")).exists();
    }

    // Prevents a run that fetched nothing from saving, a file that is no jar or pom from making
    // it save, and a pom fetched after the restore from not saving.
    @Test
    void aSaveFollowsAJarOrPomFetchedAfterTheRestoreAlone() throws Exception {
        final Path repository = Files.createDirectories(home().resolve(".m2/repository/g/a/1"));
        Files.writeString(repository.resolve("a-1.jar"), "old");
        pause();
        Files.writeString(home().resolve(".m2/porelo-cache-restored"), "");
        pause();

        assertThat(fetchedOutput())
                .as("nothing fetched after the restore")
                .isEqualTo("save=false\n");

        Files.writeString(repository.resolve("_remote.repositories"), "new");
        assertThat(fetchedOutput()).as("only a bookkeeping file").isEqualTo("save=false\n");

        Files.writeString(repository.resolve("a-1.pom"), "new");
        assertThat(fetchedOutput()).as("a pom fetched after the restore").isEqualTo("save=true\n");
    }

    private String fetchedOutput() throws Exception {
        Files.deleteIfExists(dir.resolve("github-output"));
        assertThat(step("fetched", Map.of()).exit()).isZero();
        return output();
    }

    private void porelo(final String... entries) throws IOException {
        final Path porelo = home().resolve(".m2/repository/org/fuin/porelo");
        for (final String entry : entries) {
            Files.createDirectories(porelo.resolve(entry));
            Files.writeString(porelo.resolve(entry).resolve("f.jar"), "x");
        }
        Files.writeString(home().resolve(".m2/porelo-cache-restored"), "");
    }

    private static String pom(final String version, final boolean withParent) {
        return "<project>\n"
                + (withParent ? "  <parent>\n    <version>9</version>\n  </parent>\n" : "")
                + "  <version>"
                + version
                + "</version>\n</project>\n";
    }

    // Prevents this repository's own modules, which every build installs anew, from being saved,
    // while porelo-parent and the libraries of other versions stay.
    @Test
    void theOwnModulesAtTheRootPomsVersionAreDropped() throws Exception {
        porelo("mod/1.2.3", "mod/1.2.2", "porelo-parent/1.2.3-x");
        Files.writeString(workspace().resolve("pom.xml"), pom("1.2.3", true));

        final Result run = step("fetched", Map.of());

        assertThat(run.exit()).as("exit:%n%s", run.output()).isZero();
        final Path porelo = home().resolve(".m2/repository/org/fuin/porelo");
        assertThat(porelo.resolve("mod/1.2.3")).doesNotExist();
        assertThat(porelo.resolve("mod/1.2.2")).exists();
        assertThat(porelo.resolve("porelo-parent/1.2.3-x")).exists();
    }

    // Prevents a version that is a path, a pattern or a dot from being handed to find and rm,
    // which would delete other folders than the root pom's own modules.
    @Test
    void aVersionThatIsNoVersionDeletesNothingAndWarns() throws Exception {
        for (final String version : List.of("..", "a/b", "*", ".", ".hidden")) {
            homeName = "home-" + Math.abs(version.hashCode());
            porelo("mod/1.2.3", "mod/a", "mod/b");
            Files.writeString(workspace().resolve("pom.xml"), pom(version, true));

            final Result run = step("fetched", Map.of());

            assertThat(run.exit()).as("exit for %s:%n%s", version, run.output()).isZero();
            assertThat(run.output()).as("warning for %s", version).contains("::warning::");
            final Path porelo = home().resolve(".m2/repository/org/fuin/porelo");
            assertThat(porelo.resolve("mod/1.2.3")).as("kept for %s", version).exists();
            assertThat(porelo.resolve("mod/a")).as("kept for %s", version).exists();
            assertThat(porelo.resolve("mod/b")).as("kept for %s", version).exists();
        }
    }

    // Prevents a repository whose pom is in build/ from keeping its own modules, and a root pom
    // from losing to build/pom.xml.
    @Test
    void theRootPomWinsAndBuildPomIsTheFallback() throws Exception {
        porelo("mod/1.2.3", "mod/1.2.2");
        Files.createDirectories(workspace().resolve("build"));
        Files.writeString(workspace().resolve("build/pom.xml"), pom("1.2.2", true));

        assertThat(step("fetched", Map.of()).exit()).isZero();
        final Path porelo = home().resolve(".m2/repository/org/fuin/porelo");
        assertThat(porelo.resolve("mod/1.2.2")).as("the fallback's version").doesNotExist();
        assertThat(porelo.resolve("mod/1.2.3")).exists();

        Files.writeString(workspace().resolve("pom.xml"), pom("1.2.3", true));
        Files.createDirectories(porelo.resolve("mod/1.2.2"));
        assertThat(step("fetched", Map.of()).exit()).isZero();
        assertThat(porelo.resolve("mod/1.2.3")).as("the root pom's version").doesNotExist();
        assertThat(porelo.resolve("mod/1.2.2")).as("build/pom.xml is not read").exists();
    }

    // Prevents a version of the parent from being taken for the repository's own when the pom
    // has no parent block to skip.
    @Test
    void aPomWithoutAParentNamesNoVersion() throws Exception {
        porelo("mod/1.2.3");
        Files.writeString(workspace().resolve("pom.xml"), pom("1.2.3", false));

        final Result run = step("fetched", Map.of());

        assertThat(run.exit()).as("exit:%n%s", run.output()).isZero();
        assertThat(run.output()).contains("::warning::");
        assertThat(home().resolve(".m2/repository/org/fuin/porelo/mod/1.2.3")).exists();
    }

    // Prevents the deletion from following a link at org, org/fuin or org/fuin/porelo into a
    // folder outside the repository.
    @Test
    void aLinkWhereTheModulesLieIsNotFollowed() throws Exception {
        for (final String level : List.of("org", "org/fuin", "org/fuin/porelo")) {
            homeName = "home-" + level.replace('/', '-');
            final Path outside = dir.resolve("outside-" + level.replace('/', '-'));
            final Path victim =
                    Files.createDirectories(outside.resolve("org/fuin/porelo/mod/1.2.3"));
            Files.writeString(victim.resolve("f.jar"), "x");
            final Path repository = home().resolve(".m2/repository");
            Files.createDirectories(repository.resolve(level).getParent());
            Files.createSymbolicLink(repository.resolve(level), outside.resolve(level));
            Files.writeString(home().resolve(".m2/porelo-cache-restored"), "");
            Files.writeString(workspace().resolve("pom.xml"), pom("1.2.3", true));

            final Result run = step("fetched", Map.of());

            assertThat(run.exit()).as("exit for %s:%n%s", level, run.output()).isZero();
            assertThat(run.output()).as("warning for %s", level).contains("::warning::");
            assertThat(victim.resolve("f.jar")).as("outside file for %s", level).exists();
        }
    }

    // Prevents a version directory in which a file was read from losing its other files, one that
    // no file was read in from being saved, and the Maven folder's other files from going.
    @Test
    void onlyTheVersionDirectoriesThatWereReadStay() throws Exception {
        assertDropKeepsWhatWasRead();
    }

    // Prevents a home whose path holds a space from breaking the step.
    @Test
    void aHomeWithASpaceWorks() throws Exception {
        homeName = "my home";

        assertDropKeepsWhatWasRead();
    }

    private void assertDropKeepsWhatWasRead() throws Exception {
        final Path repository = home().resolve(".m2/repository");
        final Path read = Files.createDirectories(repository.resolve("g/read/1"));
        final Path unread = Files.createDirectories(repository.resolve("g/unread/1"));
        Files.writeString(read.resolve("read-1.pom"), "p");
        Files.writeString(read.resolve("read-1.jar"), "j");
        Files.writeString(unread.resolve("unread-1.pom"), "p");
        Files.writeString(unread.resolve("unread-1.jar"), "j");
        final Path settings = Files.writeString(home().resolve(".m2/settings.xml"), "s");
        final Path marker = Files.writeString(home().resolve(".m2/porelo-cache-restored"), "");
        final Path outside = Files.createDirectories(dir.resolve("outside"));
        final Path outsideFile = Files.writeString(outside.resolve("o.jar"), "o");
        Files.createSymbolicLink(repository.resolve("g/link"), outside);
        final Path probe = Files.writeString(home().resolve(".m2/porelo-atime-probe"), "");
        runShell(
                "touch -a -d @0 \"$1\"/.m2/porelo-atime-probe \"$1\"/.m2/repository/g/*/1/*",
                home());
        runShell("touch -a -d @0 \"$1\"", outsideFile);
        runShell("touch -a -d @2000000 \"$1\"/.m2/repository/g/read/1/read-1.pom", home());
        runShell("cat \"$1\"/.m2/porelo-atime-probe", home());
        assumeThat(runShell("stat -c %X \"$1\"/.m2/porelo-atime-probe", home()).output().trim())
                .as("this file system records reads")
                .isNotEqualTo("0");
        runShell("touch -a -d @0 \"$1\"/.m2/porelo-atime-probe", home());

        final Result run = step("drop", Map.of("PORELO_MAVEN_CACHE_SINCE", "1000000"));

        assertThat(run.exit()).as("exit:%n%s", run.output()).isZero();
        assertThat(read.resolve("read-1.jar")).as("a sibling of a file read").exists();
        assertThat(read.resolve("read-1.pom")).exists();
        assertThat(unread.resolve("unread-1.jar")).doesNotExist();
        assertThat(unread).as("the emptied directory goes with it").doesNotExist();
        assertThat(probe).as("the probe is never saved").doesNotExist();
        assertThat(settings).as("the Maven folder's settings").exists();
        assertThat(marker).as("pinned-jdk's marker").exists();
        assertThat(outsideFile).as("a file behind a link").exists().hasContent("o");
    }

    // Prevents a repository from being emptied on a runner that records no reads, where nothing
    // reads as read.
    @Test
    void aRunnerThatRecordsNoReadsKeepsTheRepositoryWhole() throws Exception {
        final Path file = home().resolve(".m2/repository/g/a/1/a-1.jar");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "j");
        Files.writeString(home().resolve(".m2/porelo-atime-probe"), "");

        // A start time in the future: no file was read after it.
        final Result run = step("drop", Map.of("PORELO_MAVEN_CACHE_SINCE", "99999999999"));

        assertThat(run.exit()).as("exit:%n%s", run.output()).isZero();
        assertThat(run.output()).contains("records no reads");
        assertThat(file).exists();
    }

    // Prevents a start time that is no number from reaching find's time expression.
    @Test
    void aStartTimeThatIsNoNumberIsRefused() throws Exception {
        final Result run = step("drop", Map.of("PORELO_MAVEN_CACHE_SINCE", "1; echo marker"));

        assertThat(run.exit()).isEqualTo(1);
        assertThat(run.output()).contains("PORELO_MAVEN_CACHE_SINCE");
    }

    // Prevents an unset start time from failing with the shell's own words instead of the
    // refusal.
    @Test
    void anUnsetStartTimeIsRefused() throws Exception {
        final Result run = step("drop", Map.of());

        assertThat(run.exit()).isEqualTo(1);
        assertThat(run.output()).contains("PORELO_MAVEN_CACHE_SINCE").contains("not a number");
    }

    private Result check(final String status) throws Exception {
        return step("check", Map.of("JOB_STATUS", status));
    }

    private String output() throws IOException {
        return Files.readString(dir.resolve("github-output"));
    }

    private static void pause() throws InterruptedException {
        Thread.sleep(1100);
    }

    private Result step(final String name, final Map<String, String> env) throws Exception {
        return start(
                List.of(
                        "bash",
                        "--noprofile",
                        "--norc",
                        SCRIPT.toAbsolutePath().normalize().toString(),
                        name),
                env);
    }

    private Result runShell(final String script, final Path argument) throws Exception {
        return start(
                List.of("bash", "--noprofile", "--norc", "-c", script, "sh", argument.toString()),
                Map.of());
    }

    private Result start(final List<String> command, final Map<String, String> env)
            throws IOException, InterruptedException {
        final Path out = dir.resolve("step.out");
        final ProcessBuilder builder =
                new ProcessBuilder(command)
                        .directory(workspace().toFile())
                        .redirectErrorStream(true)
                        .redirectOutput(out.toFile());
        final Map<String, String> environment = new HashMap<>();
        environment.put("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
        environment.put("HOME", home().toString());
        environment.put("LC_ALL", "C");
        environment.put("GITHUB_WORKSPACE", workspace().toString());
        environment.put("GITHUB_OUTPUT", dir.resolve("github-output").toString());
        environment.putAll(env);
        builder.environment().clear();
        builder.environment().putAll(environment);
        final Process process = builder.start();
        final boolean ended = process.waitFor(60, TimeUnit.SECONDS);
        if (!ended) {
            process.destroyForcibly();
        }
        assertThat(ended).as("the step ended within 60 s").isTrue();
        final String output = Files.readString(out);
        Files.delete(out);
        return new Result(process.exitValue(), output);
    }

    private record Result(int exit, String output) {}
}
