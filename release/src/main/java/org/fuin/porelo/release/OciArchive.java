package org.fuin.porelo.release;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * An OCI image layout as one tar file, read strictly: every blob checked against its name before
 * anything of it is used, and the walk from an image's digest to the blobs it needs.
 *
 * <p>Only what {@code skopeo copy ... oci-archive:} writes is accepted: regular files {@code
 * index.json}, {@code oci-layout} and {@code blobs/sha256/<64 hex>}, the two folders above the
 * blobs, plain USTAR names and pax {@code path} and {@code size} records. A link, any other type or
 * name, a name that leaves the layout and a name twice end the read. Blobs are streamed to files in
 * a folder of the caller's, so an archive's size costs disk, never memory.
 */
final class OciArchive {

    /** An image manifest or an index of them, with the media types registries accept. */
    private static final Set<String> INDEXES =
            Set.of(
                    "application/vnd.oci.image.index.v1+json",
                    "application/vnd.docker.distribution.manifest.list.v2+json");

    private static final Set<String> IMAGES =
            Set.of(
                    "application/vnd.oci.image.manifest.v1+json",
                    "application/vnd.docker.distribution.manifest.v2+json");

    private static final Pattern BLOB = Pattern.compile("blobs/sha256/([0-9a-f]{64})");

    private static final Pattern DIGEST = Pattern.compile("sha256:([0-9a-f]{64})");

    private static final int BLOCK = 512;

    /** A manifest is read into memory; none of a real image comes near this. */
    private static final long MAX_MANIFEST = 4L * 1024 * 1024;

    private static final long MAX_BLOB = 64L * 1024 * 1024 * 1024;

    private static final int MAX_ENTRIES = 100_000;

    private static final int MAX_PAX = 64 * 1024;

    private static final int MAX_DEPTH = 4;

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * A file of the archive that a push needs.
     *
     * @param hex its sha256, which is also its name
     * @param file where it was streamed to
     * @param size its size
     */
    record Blob(String hex, Path file, long size) {}

    /**
     * A manifest or an index to push.
     *
     * @param hex its sha256
     * @param mediaType the type it is pushed with
     * @param file its bytes
     */
    record Manifest(String hex, String mediaType, Path file) {}

    /**
     * What one image needs, in the order it is pushed.
     *
     * @param blobs the configs and layers of every image in it, each once
     * @param manifests the manifests, every child before what holds it, the asked one last
     */
    record Plan(List<Blob> blobs, List<Manifest> manifests) {}

    private final Map<String, Blob> blobs;

    private final byte[] index;

    private OciArchive(Map<String, Blob> blobs, byte[] index) {
        this.blobs = blobs;
        this.index = index;
    }

    /**
     * Reads an archive, every blob checked against its name.
     *
     * @param archive the tar file
     * @param work a folder of the caller's to stream the blobs into
     * @return the archive
     * @throws Stop refused for anything the archive must not hold; unanswered when it cannot be
     *     read
     */
    static OciArchive read(Path archive, Path work) throws Stop {
        final Map<String, Blob> blobs = new LinkedHashMap<>();
        byte[] index = null;
        boolean layout = false;
        final Set<String> seen = new HashSet<>();
        try (InputStream in = Files.newInputStream(archive)) {
            String paxPath = null;
            long paxSize = -1;
            boolean ended = false;
            final byte[] header = new byte[BLOCK];
            for (int entries = 0; entries <= MAX_ENTRIES; ) {
                if (!fill(in, header)) {
                    break;
                }
                if (isZero(header)) {
                    ended = true;
                    break;
                }
                checksum(header);
                final char type = (char) header[156];
                final long size = number(header, 124, 12);
                if (type == 'x') {
                    if (size > MAX_PAX) {
                        throw Stop.refused("the archive holds a pax header of " + size + " bytes");
                    }
                    final byte[] records = new byte[(int) size];
                    require(in, records);
                    skip(in, padding(size));
                    final Map<String, String> pax = pax(records);
                    paxPath = pax.getOrDefault("path", paxPath);
                    if (pax.containsKey("size")) {
                        paxSize = decimal(pax.get("size"));
                    }
                    continue;
                }
                entries++;
                final String name = name(header, paxPath);
                final long length = paxSize >= 0 ? paxSize : size;
                paxPath = null;
                paxSize = -1;
                final String kind = name(name);
                if (type == '5') {
                    if (!kind.equals("folder")) {
                        throw Stop.refused("the archive holds the folder " + name);
                    }
                    if (length != 0) {
                        throw Stop.refused(
                                "the archive holds the folder "
                                        + name
                                        + " with a size of "
                                        + length);
                    }
                    continue;
                }
                if (type != '0' && type != 0) {
                    throw Stop.refused(
                            "the archive holds "
                                    + name
                                    + " as type '"
                                    + printable(type)
                                    + "', not a regular file");
                }
                if (kind.equals("folder") || length > MAX_BLOB) {
                    throw Stop.refused(
                            "the archive holds " + name + " as a file of " + length + " bytes");
                }
                if (!seen.add(kind)) {
                    throw Stop.refused("the archive holds " + name + " twice");
                }
                if (kind.equals("index.json") || kind.equals("oci-layout")) {
                    if (length > MAX_MANIFEST) {
                        throw Stop.refused("the archive's " + name + " is " + length + " bytes");
                    }
                    final byte[] content = new byte[(int) length];
                    require(in, content);
                    if (kind.equals("index.json")) {
                        index = content;
                    } else {
                        checkLayout(content);
                        layout = true;
                    }
                } else {
                    final String hex = kind;
                    final Path file = work.resolve("blob-" + hex);
                    final String got = streamed(in, length, file);
                    if (!got.equals(hex)) {
                        throw Stop.refused(
                                "the archive's blob "
                                        + name
                                        + " holds the bytes of sha256:"
                                        + got
                                        + "; nothing was uploaded");
                    }
                    blobs.put(hex, new Blob(hex, file, length));
                }
                skip(in, padding(length));
            }
            if (!ended) {
                throw Stop.refused("the archive is cut off or holds more than it should");
            }
        } catch (IOException ex) {
            throw Stop.unanswered("cannot read " + archive + ": " + ex.getMessage(), ex);
        }
        if (!layout || index == null) {
            throw Stop.refused("the archive holds no oci-layout and index.json");
        }
        return new OciArchive(blobs, index);
    }

    /**
     * What it takes to push one image, the whole of it and nothing the archive holds beyond it.
     *
     * @param hex the asked manifest or index's sha256, which the archive's index lists
     * @return the plan
     * @throws Stop refused when the archive does not hold the image whole, names a media type it
     *     does not know or a layer that may not be copied
     */
    Plan plan(String hex) throws Stop {
        final JsonNode root = parse(index, "index.json");
        String type = null;
        for (final JsonNode entry : root.path("manifests")) {
            if (("sha256:" + hex).equals(entry.path("digest").asText())) {
                type = entry.path("mediaType").asText(null);
            }
        }
        if (type == null) {
            throw Stop.refused("the archive's index.json does not list sha256:" + hex);
        }
        final Map<String, Blob> needed = new LinkedHashMap<>();
        final Map<String, Manifest> manifests = new LinkedHashMap<>();
        walk(hex, type, 0, needed, manifests);
        return new Plan(List.copyOf(needed.values()), List.copyOf(manifests.values()));
    }

    private void walk(
            String hex,
            @Nullable String declared,
            int depth,
            Map<String, Blob> needed,
            Map<String, Manifest> manifests)
            throws Stop {
        if (manifests.containsKey(hex)) {
            return;
        }
        if (depth > MAX_DEPTH) {
            throw Stop.refused("sha256:" + hex + " lies deeper than " + MAX_DEPTH + " indexes");
        }
        final Blob blob = held(hex);
        if (blob.size() > MAX_MANIFEST) {
            throw Stop.refused("sha256:" + hex + " is no manifest: " + blob.size() + " bytes");
        }
        final JsonNode manifest;
        try {
            manifest = parse(Files.readAllBytes(blob.file()), "sha256:" + hex);
        } catch (IOException ex) {
            throw Stop.unanswered("cannot read " + blob.file() + ": " + ex.getMessage(), ex);
        }
        final String own = manifest.path("mediaType").asText(null);
        final String type = declared != null ? declared : own;
        if (type == null || (own != null && !own.equals(type))) {
            throw Stop.refused(
                    "sha256:"
                            + hex
                            + " has the media type "
                            + own
                            + ", not the listed "
                            + declared);
        }
        if (INDEXES.contains(type)) {
            final JsonNode children = manifest.path("manifests");
            if (!children.isArray()) {
                throw Stop.refused("the index sha256:" + hex + " lists no manifests");
            }
            for (final JsonNode child : children) {
                final String childType = child.path("mediaType").asText(null);
                if (childType == null) {
                    throw Stop.refused("sha256:" + hex + " lists a manifest without a media type");
                }
                final Blob held = held(hexOf(child, "a manifest of sha256:" + hex));
                sized(child, held);
                refuseForeign(child);
                walk(held.hex(), childType, depth + 1, needed, manifests);
            }
        } else if (IMAGES.contains(type)) {
            addBlob(manifest.path("config"), "the config of sha256:" + hex, needed);
            final JsonNode layers = manifest.path("layers");
            if (!layers.isArray()) {
                throw Stop.refused("the manifest sha256:" + hex + " lists no layers");
            }
            for (final JsonNode layer : layers) {
                addBlob(layer, "a layer of sha256:" + hex, needed);
            }
        } else {
            throw Stop.refused(
                    "sha256:" + hex + " has the media type " + type + ", which is not copied");
        }
        manifests.put(hex, new Manifest(hex, type, blob.file()));
    }

    private void addBlob(JsonNode descriptor, String what, Map<String, Blob> needed) throws Stop {
        refuseForeign(descriptor);
        final Blob blob = held(hexOf(descriptor, what));
        sized(descriptor, blob);
        needed.put(blob.hex(), blob);
    }

    private static void refuseForeign(JsonNode descriptor) throws Stop {
        final String type = descriptor.path("mediaType").asText("");
        if (type.contains("foreign") || type.contains("nondistributable")) {
            throw Stop.refused(
                    "the layer sha256 "
                            + descriptor.path("digest").asText()
                            + " is of the type "
                            + type
                            + ", which may not be copied");
        }
        if (descriptor.path("urls").isArray() && !descriptor.path("urls").isEmpty()) {
            throw Stop.refused(
                    "the layer "
                            + descriptor.path("digest").asText()
                            + " is fetched from other addresses, which may not be copied");
        }
    }

    private static String hexOf(JsonNode descriptor, String what) throws Stop {
        final Matcher digest = DIGEST.matcher(descriptor.path("digest").asText(""));
        if (!digest.matches()) {
            throw Stop.refused(
                    what + " is named '" + descriptor.path("digest").asText("") + "', no sha256");
        }
        return digest.group(1);
    }

    private static void sized(JsonNode descriptor, Blob blob) throws Stop {
        if (descriptor.has("size") && descriptor.path("size").asLong(-1) != blob.size()) {
            throw Stop.refused(
                    "sha256:"
                            + blob.hex()
                            + " is listed with the size "
                            + descriptor.path("size").asText()
                            + " but holds "
                            + blob.size()
                            + " bytes");
        }
    }

    private Blob held(String hex) throws Stop {
        final Blob blob = blobs.get(hex);
        if (blob == null) {
            throw Stop.refused(
                    "the archive does not hold sha256:" + hex + ", which the image needs");
        }
        return blob;
    }

    private static JsonNode parse(byte[] bytes, String what) throws Stop {
        try {
            final JsonNode node = JSON.readTree(bytes);
            if (node == null || !node.isObject()) {
                throw Stop.refused(what + " is no JSON object");
            }
            return node;
        } catch (IOException ex) {
            throw Stop.refused(what + " is no JSON: " + ex.getMessage(), ex);
        }
    }

    private static void checkLayout(byte[] content) throws Stop {
        final String version = parse(content, "oci-layout").path("imageLayoutVersion").asText("");
        if (!version.startsWith("1.")) {
            throw Stop.refused("the archive's oci-layout is version '" + version + "', not 1.x");
        }
    }

    /** {@code index.json}, {@code oci-layout}, a blob's hex, or {@code folder}; refused else. */
    private static String name(String name) throws Stop {
        final String plain = name.startsWith("./") ? name.substring(2) : name;
        if (plain.equals("index.json") || plain.equals("oci-layout")) {
            return plain;
        }
        final String trimmed = plain.endsWith("/") ? plain.substring(0, plain.length() - 1) : plain;
        if (trimmed.equals("blobs") || trimmed.equals("blobs/sha256") || trimmed.equals(".")) {
            return "folder";
        }
        final Matcher blob = BLOB.matcher(plain);
        if (blob.matches()) {
            return blob.group(1);
        }
        throw Stop.refused(
                "the archive holds "
                        + printable(name)
                        + ", which is none of an OCI layout's files");
    }

    private static String name(byte[] header, @Nullable String paxPath) throws Stop {
        String name = paxPath;
        if (name == null) {
            name = text(header, 0, 100);
            final boolean ustar = text(header, 257, 5).equals("ustar");
            final String prefix = ustar ? text(header, 345, 155) : "";
            if (!prefix.isEmpty()) {
                name = prefix + "/" + name;
            }
        }
        for (final String part : name.split("/", -1)) {
            if (part.equals("..")) {
                throw Stop.refused(
                        "the archive holds " + printable(name) + ", which leaves the layout");
            }
        }
        if (name.startsWith("/") || name.contains("\\") || name.indexOf('\0') >= 0) {
            throw Stop.refused("the archive holds " + printable(name) + ", which is no plain name");
        }
        return name;
    }

    private static String printable(Object value) {
        return String.valueOf(value).replaceAll("[^\\x20-\\x7e]", "?");
    }

    private static String text(byte[] header, int from, int length) {
        int end = from;
        while (end < from + length && header[end] != 0) {
            end++;
        }
        return new String(header, from, end - from, StandardCharsets.UTF_8);
    }

    private static void checksum(byte[] header) throws Stop {
        long sum = 0;
        for (int i = 0; i < BLOCK; i++) {
            sum += i >= 148 && i < 156 ? ' ' : header[i] & 0xff;
        }
        final String stored = text(header, 148, 8).strip();
        if (!stored.matches("[0-7]+") || Long.parseLong(stored, 8) != sum) {
            throw Stop.refused("the archive holds a header whose checksum does not match");
        }
    }

    private static long number(byte[] header, int from, int length) throws Stop {
        if ((header[from] & 0x80) != 0) {
            long value = header[from] & 0x7f;
            for (int i = from + 1; i < from + length; i++) {
                if (value > (Long.MAX_VALUE >> 8)) {
                    throw Stop.refused("the archive holds a size too large to count");
                }
                value = (value << 8) | (header[i] & 0xff);
            }
            return value;
        }
        return number(text(header, from, length).strip());
    }

    private static long number(String text) throws Stop {
        return parsed(text, "[0-7]{1,22}", 8);
    }

    private static long decimal(String text) throws Stop {
        return parsed(text, "[0-9]{1,18}", 10);
    }

    private static long parsed(String text, String form, int radix) throws Stop {
        if (!text.matches(form)) {
            throw Stop.refused("the archive holds the number '" + printable(text) + "'");
        }
        try {
            return Long.parseLong(text, radix);
        } catch (NumberFormatException ex) {
            throw Stop.refused("the archive holds the number '" + printable(text) + "'", ex);
        }
    }

    private static Map<String, String> pax(byte[] records) throws Stop {
        final Map<String, String> result = new HashMap<>();
        int at = 0;
        while (at < records.length) {
            int space = at;
            while (space < records.length && records[space] != ' ') {
                space++;
            }
            final long length;
            try {
                length =
                        Long.parseLong(
                                new String(records, at, space - at, StandardCharsets.US_ASCII));
            } catch (NumberFormatException ex) {
                throw Stop.refused("the archive holds a pax record that is cut off", ex);
            }
            // Compared by subtraction: a length near the largest number would wrap the sum.
            if (length <= space - at + 1
                    || length > records.length - at
                    || records[(int) (at + length - 1)] != '\n') {
                throw Stop.refused("the archive holds a pax record that is cut off");
            }
            final String record =
                    new String(
                            records,
                            space + 1,
                            (int) (at + length - 1 - (space + 1)),
                            StandardCharsets.UTF_8);
            final int equals = record.indexOf('=');
            if (equals < 1) {
                throw Stop.refused("the archive holds a pax record without a key");
            }
            final String key = record.substring(0, equals);
            if (key.startsWith("linkpath")) {
                throw Stop.refused("the archive holds a link");
            }
            result.put(key, record.substring(equals + 1));
            at += (int) length;
        }
        return result;
    }

    private static int padding(long size) {
        return (int) ((BLOCK - size % BLOCK) % BLOCK);
    }

    private static boolean isZero(byte[] block) {
        for (final byte b : block) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    /** Whether a whole block was read; false at the end of the file where one begins. */
    private static boolean fill(InputStream in, byte[] block) throws IOException, Stop {
        final int first = in.readNBytes(block, 0, block.length);
        if (first == 0) {
            return false;
        }
        if (first < block.length) {
            throw Stop.refused("the archive is cut off in a header");
        }
        return true;
    }

    private static void require(InputStream in, byte[] into) throws IOException, Stop {
        if (in.readNBytes(into, 0, into.length) < into.length) {
            throw Stop.refused("the archive is cut off in a file");
        }
    }

    private static void skip(InputStream in, long count) throws IOException, Stop {
        try {
            in.skipNBytes(count);
        } catch (java.io.EOFException ex) {
            throw Stop.refused("the archive is cut off in a file", ex);
        }
    }

    private static String streamed(InputStream in, long length, Path file)
            throws IOException, Stop {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("every Java has SHA-256", ex);
        }
        final byte[] buffer = new byte[64 * 1024];
        try (java.io.OutputStream out = Files.newOutputStream(file)) {
            long left = length;
            while (left > 0) {
                final int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
                if (read < 0) {
                    throw Stop.refused("the archive is cut off in a file");
                }
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
                left -= read;
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
