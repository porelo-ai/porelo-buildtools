package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Prevents a snapshot built and billed again, or a prune that removes the one just built, below the
 * command line.
 */
class SnapshotsRenewTest {

    private static final Credential KEY = new Credential.InMemory("key");

    /** Answers whether the newest snapshot is current, and records what is asked of it. */
    private static final class Snapshotting extends RecordingMachines {
        final boolean current;
        final List<String> done = new ArrayList<>();

        Snapshotting(boolean current) {
            this.current = current;
        }

        @Override
        public boolean snapshotCurrent(String os, String inputs) {
            done.add("current " + os);
            return current;
        }

        @Override
        public void pruneSnapshots(String os, long taken) {
            done.add("prune " + os + " keeping " + taken);
        }
    }

    private static Snapshots.Builder building(Snapshotting machines) {
        return (on, os, kind, types, credential, archive, musl) -> {
            machines.done.add("build " + os + " " + kind);
            return 42L;
        };
    }

    @Test
    void aCurrentSnapshotIsNeitherBuiltNorPruned() throws IOException {
        final Snapshotting machines = new Snapshotting(true);
        final Snapshots.Renewal renewal =
                Snapshots.renew(machines, "ubuntu", List.of(), KEY, null, true, building(machines));
        assertThat(renewal.built()).as("a current snapshot is not built again").isFalse();
        assertThat(renewal.inputs())
                .as("the inputs it was judged by")
                .isEqualTo(SnapshotRecipe.inputs("ubuntu"));
        assertThat(machines.done)
                .as("nothing rented, nothing deleted")
                .containsExactly("current ubuntu");
    }

    @Test
    void withoutUnlessCurrentOneBuildIsMadeAndThePruneKeepsIt() throws IOException {
        final Snapshotting machines = new Snapshotting(true);
        final Snapshots.Renewal renewal =
                Snapshots.renew(
                        machines, "ubuntu", List.of(), KEY, null, false, building(machines));
        assertThat(renewal.built()).as("asked to build regardless").isTrue();
        assertThat(machines.done)
                .as("one build, then a prune that keeps exactly that build")
                .containsExactly("build ubuntu " + Kind.AMD64_SNAPSHOT, "prune ubuntu keeping 42");
    }

    @Test
    void aStaleSnapshotIsBuiltAgainAndThePruneKeepsTheNewOne() throws IOException {
        final Snapshotting machines = new Snapshotting(false);
        final Snapshots.Renewal renewal =
                Snapshots.renew(machines, "fedora", List.of(), KEY, null, true, building(machines));
        assertThat(renewal.built()).as("the newest was made from other inputs").isTrue();
        assertThat(machines.done)
                .as("asked first, then one build, then a prune that keeps exactly that build")
                .containsExactly(
                        "current fedora",
                        "build fedora " + Kind.AMD64_SNAPSHOT,
                        "prune fedora keeping 42");
    }

    /** A repository with one commit, made without the caller's git configuration. */
    private static Path repository(Path dir) throws IOException, InterruptedException {
        Files.writeString(dir.resolve("file.txt"), "marker\n");
        for (final List<String> command :
                List.of(
                        List.of("git", "init", "-q"),
                        List.of("git", "add", "file.txt"),
                        List.of(
                                "git",
                                "-c",
                                "user.name=test",
                                "-c",
                                "user.email=test@example.org",
                                "commit",
                                "-q",
                                "-m",
                                "one"))) {
            final ProcessBuilder builder =
                    new ProcessBuilder(command).directory(dir.toFile()).inheritIO();
            builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
            builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
            assertThat(builder.start().waitFor()).as(String.join(" ", command)).isZero();
        }
        return dir;
    }

    /** Prevents each snapshot run from leaving the working tree's tar in the temporary folder. */
    @Test
    void theArchiveIsGoneAfterItsBuild(@TempDir Path dir) throws Exception {
        final Snapshotting machines = new Snapshotting(false);
        final List<Path> archives = new ArrayList<>();

        Snapshots.renew(
                machines,
                "ubuntu",
                List.of(),
                KEY,
                repository(dir),
                false,
                (on, os, kind, types, credential, archive, musl) -> {
                    assertThat(archive).as("the builder gets the archive").isNotNull();
                    assertThat(archive).as("the archive is there while it builds").exists();
                    archives.add(archive);
                    return 42L;
                });

        assertThat(archives).hasSize(1);
        assertThat(archives.get(0)).as("the archive is gone after the build").doesNotExist();
    }

    /** Prevents a failed build from leaving its archive behind. */
    @Test
    void aFailedBuildLeavesNoArchive(@TempDir Path dir) throws Exception {
        final Snapshotting machines = new Snapshotting(false);
        final List<Path> archives = new ArrayList<>();
        final Path repo = repository(dir);

        assertThatThrownBy(
                        () ->
                                Snapshots.renew(
                                        machines,
                                        "ubuntu",
                                        List.of(),
                                        KEY,
                                        repo,
                                        false,
                                        (on, os, kind, types, credential, archive, musl) -> {
                                            archives.add(archive);
                                            throw new IOException("the build failed");
                                        }))
                .isInstanceOf(IOException.class)
                .hasMessage("the build failed");

        assertThat(archives).hasSize(1);
        assertThat(archives.get(0)).as("a failed build removes the archive").doesNotExist();
        assertThat(machines.done)
                .as("a failed build prunes nothing")
                .doesNotContain("prune ubuntu keeping 42");
    }

    /** Prevents a current snapshot from archiving a tree it never sends. */
    @Test
    void aCurrentSnapshotMakesNoArchive(@TempDir Path dir) throws IOException {
        final Snapshotting machines = new Snapshotting(true);

        final Snapshots.Renewal renewal =
                Snapshots.renew(
                        machines,
                        "ubuntu",
                        List.of(),
                        KEY,
                        dir.resolve("no-repository"),
                        true,
                        building(machines));

        assertThat(renewal.built()).as("a current snapshot is not built").isFalse();
        assertThat(machines.done).containsExactly("current ubuntu");
    }
}
