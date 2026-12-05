package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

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
}
