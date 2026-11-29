package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Prevents a sweep's cleanup deleting servers that are not the run a lease file names. */
class MachinesLeasedRunTest {

    @Test
    void aLeaseFileWithoutARunIsRefused(@TempDir Path dir) throws IOException {
        final Path lease =
                Files.writeString(dir.resolve("lease.properties"), "host=1.2.3.4\nrun= \n");
        assertThatThrownBy(() -> Machines.leasedRun(lease))
                .as("no run to match on, so nothing may be deleted")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("names no run");
    }

    @Test
    void aLeaseFileNamesTheRunItsCleanupDeletes(@TempDir Path dir) throws IOException {
        final Path lease = Files.writeString(dir.resolve("lease.properties"), "run=run-7\n");
        assertThat(Machines.leasedRun(lease)).as("only the leased run").isEqualTo("run-7");
    }
}
