package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What {@link OciArchive#read} refuses in a tar that is cut off or crafted. */
class OciArchiveTest {

    @TempDir Path dir;

    private static byte[] block(String name, byte[] data, char type, int declared) {
        final byte[] header = new byte[512];
        put(header, 0, name);
        put(header, 100, "0000644");
        put(header, 124, String.format("%011o", declared));
        Arrays.fill(header, 148, 156, (byte) ' ');
        header[156] = (byte) type;
        put(header, 257, "ustar");
        put(header, 263, "00");
        long sum = 0;
        for (final byte b : header) {
            sum += b & 0xff;
        }
        put(header, 148, String.format("%06o", sum));
        header[155] = ' ';
        final ByteArrayOutputStream tar = new ByteArrayOutputStream();
        tar.writeBytes(header);
        tar.writeBytes(data);
        tar.writeBytes(new byte[(512 - data.length % 512) % 512]);
        return tar.toByteArray();
    }

    private static void put(byte[] header, int at, String text) {
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(bytes, 0, header, at, bytes.length);
    }

    private Path archive(byte[]... parts) throws IOException {
        final ByteArrayOutputStream tar = new ByteArrayOutputStream();
        for (final byte[] part : parts) {
            tar.writeBytes(part);
        }
        tar.writeBytes(new byte[1024]);
        final Path file = dir.resolve("image.tar");
        Files.write(file, tar.toByteArray());
        return file;
    }

    private void refused(byte[] payload) throws IOException {
        final Path file = archive(block("PaxHeader", payload, 'x', payload.length));
        assertThatThrownBy(() -> OciArchive.read(file, Files.createDirectories(dir.resolve("w"))))
                .as("a refusal, not a crash of the whole run")
                .isInstanceOfSatisfying(
                        Stop.class, stop -> assertThat(stop.code()).isEqualTo(Stop.REFUSED));
    }

    // Prevents a pax record length near the largest number from wrapping around the bounds check
    // and crashing the read, which would skip every image still to copy.
    @Test
    void aPaxRecordLengthThatWrapsAroundTheBoundsIsRefused() throws IOException {
        refused("5 a=\n9223372036854775803 ".getBytes(StandardCharsets.US_ASCII));
        refused("7 a=\n\n\n9223372036854775807 ".getBytes(StandardCharsets.US_ASCII));
    }

    // Prevents data hidden behind a folder entry that claims a size: the reader and any other
    // reader would disagree about where the next header is.
    @Test
    void aFolderThatClaimsASizeIsRefused() throws IOException {
        final Path file = archive(block("blobs/", new byte[512], '5', 512));

        assertThatThrownBy(() -> OciArchive.read(file, Files.createDirectories(dir.resolve("w"))))
                .isInstanceOfSatisfying(
                        Stop.class, stop -> assertThat(stop.code()).isEqualTo(Stop.REFUSED))
                .hasMessageContaining("blobs/");
    }
}
