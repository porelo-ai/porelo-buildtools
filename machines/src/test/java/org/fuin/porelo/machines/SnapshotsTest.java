package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Tests for {@link Snapshots}: the build asks its source for snapshot capacity and only that. */
class SnapshotsTest {

    @Test
    void theSnapshotBuilderAsksItsConfiguredSourceForSnapshotCapacity() {
        // The source must choose a snapshot disk before any provisioning starts.
        final RecordingMachines source = new RecordingMachines();
        assertThatThrownBy(
                        () ->
                                Snapshots.build(
                                        source, "ubuntu", Kind.AMD64_SNAPSHOT, Keys.generated()))
                .as("the builder reaches the configured source")
                .hasMessage("acquisition recorded");
        assertThat(source.requested.getFirst().kind())
                .as("the snapshot lifecycle reaches acquisition")
                .isEqualTo(Kind.AMD64_SNAPSHOT);
        assertThat(source.requested.getFirst().keep())
                .as("the builder must release its machine")
                .isFalse();
    }

    @Test
    void snapshotProvisioningRefusesReusableKindsBeforeAcquisition() {
        // Provisioning rewrites a disk, so a reusable local VM must never reach the recipe.
        for (final Kind kind : List.of(Kind.AMD64, Kind.AMD64_BUILD)) {
            final RecordingMachines source = new RecordingMachines();
            assertThatThrownBy(() -> Snapshots.build(source, "ubuntu", kind, Keys.generated()))
                    .as("snapshot provisioning requires its own lifecycle")
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("amd64-snapshot");
            assertThat(source.requested)
                    .as("the refusal comes before acquiring a reusable machine")
                    .isEmpty();
        }
    }
}
