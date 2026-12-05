package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tests for {@link ArchiveUnpacker}: an entry that would land outside the directory is refused. */
class ArchiveUnpackerTest {

    @TempDir Path dir;

    @Tag("integration")
    @Test
    void aZipEntryThatLeavesTheJdksDirectoryIsRefused() throws IOException {
        final byte[] evil =
                zip(
                        "graalvm-community/bin/java.exe",
                        "graalvm-community/../../outside",
                        "graalvm-community/bin/native-image.cmd");
        final Path archive = Files.write(dir.resolve("evil.zip"), evil);

        assertThatThrownBy(() -> ArchiveUnpacker.unzip(archive, dir.resolve("home/jdk")))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("which leaves");
        assertThat(dir.resolve("outside")).as("nothing written outside").doesNotExist();
        assertThat(dir.resolve("home/outside")).as("nothing written outside").doesNotExist();
        assertThat(dir.resolve("home/jdk/bin/java.exe"))
                .as("judged whole before the first entry is written")
                .doesNotExist();
    }

    @Tag("integration")
    @Test
    void aZipEntryNamingADriveIsRefusedOnEverySystem() throws IOException {
        // On Windows 'C:/x' is another drive; on Linux it would pass as a name.
        final byte[] drive =
                zip(
                        "graalvm-community/bin/java.exe",
                        "graalvm-community/C:/outside",
                        "graalvm-community/bin/native-image.cmd");
        final Path archive = Files.write(dir.resolve("drive.zip"), drive);
        Files.createDirectories(dir.resolve("jdk"));

        assertThatThrownBy(() -> ArchiveUnpacker.unzip(archive, dir.resolve("jdk")))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("which no system reads alike");
        try (var left = Files.list(dir.resolve("jdk"))) {
            assertThat(left).as("nothing unpacked").isEmpty();
        }
    }

    @Tag("integration")
    @Test
    void aZipNamingOneFileTwiceIsRefusedBeforeAnythingIsWritten() throws IOException {
        // The second would fail half way and leave a JDK of two minds behind.
        final byte[] twice =
                zip(
                        "graalvm-community/bin/java.exe",
                        "graalvm-community/bin/native-image.cmd",
                        "other/bin/java.exe");
        final Path archive = Files.write(dir.resolve("twice.zip"), twice);
        Files.createDirectories(dir.resolve("jdk"));

        assertThatThrownBy(() -> ArchiveUnpacker.unzip(archive, dir.resolve("jdk")))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("twice; nothing was unpacked");
        try (var left = Files.list(dir.resolve("jdk"))) {
            assertThat(left).as("nothing unpacked").isEmpty();
        }
    }

    /** A zip shaped like GraalVM's for Windows, its entries named as given, each a small file. */
    static byte[] zip(String... entries) throws IOException {
        final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (final String entry : entries) {
                zip.putNextEntry(new java.util.zip.ZipEntry(entry));
                zip.write(entry.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
