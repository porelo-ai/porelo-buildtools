package org.fuin.porelo.release;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.fuin.porelo.release.NoticeBill.Component;
import org.fuin.porelo.release.NoticeText.Section;
import org.fuin.porelo.release.NoticeText.Text;
import org.jspecify.annotations.Nullable;

/**
 * Scans the jars compiled into an executable for their coordinates and license files, and sets them
 * against what the bill names.
 */
final class JarLicenseScanner {

    /**
     * A Maven classifier after the version in a jar's file name, such as {@code linux-x86_64}: it
     * begins with a letter, so a version's own tail ({@code -1}) is none, and {@code SNAPSHOT} is a
     * version's too.
     */
    private static final Pattern CLASSIFIER =
            Pattern.compile("(?!(?i)SNAPSHOT$)[A-Za-z][A-Za-z0-9_.-]*(?<!-)");

    private static final Pattern DIRECTORY = Pattern.compile("(?i)(.*/)?licen[cs]es?/[^/]+");

    private static final Pattern NO_TEXT =
            Pattern.compile("(?i).*\\.(class|java|properties|png|jpe?g|gif|svg|ico)");

    /** The answer for a jar of the project's own, which has no section. */
    private static final Section OWN = new Section("", null, List.of());

    /**
     * What a scan found.
     *
     * @param sections one section per jar that is not the project's own, by heading
     * @param owned how many jars were the project's own
     */
    record Scanned(List<Section> sections, int owned) {}

    private JarLicenseScanner() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Scans the jars of a classpath.
     *
     * @param classpath the entries compiled in
     * @param licenses the licenses the bill names, by {@code groupId:artifactId:version}, with
     *     {@code :classifier} where it names one
     * @param own the project's own modules, matched against {@code groupId:artifactId}
     * @return the sections, sorted by heading, and the count of the project's own jars
     * @throws Stop when a jar's license cannot be told, or an input is unreadable
     */
    static Scanned scan(List<Path> classpath, Map<String, Component> licenses, Pattern own)
            throws Stop {
        final List<String> problems = new ArrayList<>();
        final TreeMap<String, Section> sections = new TreeMap<>();
        final Map<String, Path> from = new HashMap<>();
        int owned = 0;
        for (Path entry : classpath) {
            if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                problems.add(entry + " is not a jar - built after package, its jars are");
                continue;
            }
            final Section section = jar(entry, licenses, own, problems);
            if (section == OWN) {
                owned++;
            } else if (section != null) {
                final Path before = from.putIfAbsent(section.heading(), entry);
                if (before != null) {
                    problems.add(
                            section.heading()
                                    + " stands on the classpath twice: "
                                    + before
                                    + " and "
                                    + entry);
                } else {
                    sections.put(section.heading(), section);
                }
            }
        }
        if (!problems.isEmpty()) {
            throw Stop.refused(String.join("\n      ", problems));
        }
        return new Scanned(new ArrayList<>(sections.values()), owned);
    }

    private static @Nullable Section jar(
            Path jar, Map<String, Component> licenses, Pattern own, List<String> problems)
            throws Stop {
        try (ZipFile zip = new ZipFile(jar.toFile(), UTF_8)) {
            final String hash = sha256(jar);
            final String heading = coordinates(zip, jar, hash, licenses);
            if (heading == null) {
                problems.add(
                        jar
                                + " says no coordinates of its own, and no bill entry carries its"
                                + " SHA-256");
                return null;
            }
            final String[] parts = heading.split(":");
            if (own.matcher(parts[0] + ":" + parts[1]).matches()) {
                return OWN;
            }
            final Component component = licenses.get(heading);
            if (component == null) {
                problems.add(heading + " (" + jar + ") has no entry in the bill");
                return null;
            }
            final String billed = component.sha256();
            if (billed != null && !billed.equals(hash)) {
                problems.add(
                        heading
                                + " ("
                                + jar
                                + ") is not the jar the bill names: its SHA-256 differs");
                return null;
            }
            final TreeMap<String, Text> texts = new TreeMap<>();
            final Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                final ZipEntry entry = entries.nextElement();
                final String name = entry.getName();
                if (!entry.isDirectory() && licenseFile(name)) {
                    texts.put(name, new Text(name, read(zip, entry, heading)));
                }
            }
            return section(heading, component, texts, problems);
        } catch (IOException ex) {
            throw Stop.unanswered("could not read " + jar + ": " + ex.getMessage());
        }
    }

    private static @Nullable Section section(
            String heading, Component component, TreeMap<String, Text> own, List<String> problems)
            throws Stop {
        final List<String> named = component.licenses();
        if (!component.unread().isEmpty()) {
            problems.add(
                    heading
                            + ": the bill names a license that tells no id or name: "
                            + String.join(", ", component.unread()));
            return null;
        }
        if (named.isEmpty()) {
            problems.add(heading + ": the bill names no license for it");
            return null;
        }
        final List<String> unknown =
                Stream.concat(
                                named.stream()
                                        .filter(name -> !StandardTexts.STANDARD.containsKey(name)),
                                component.exceptions().stream()
                                        .filter(name -> !StandardTexts.EXCEPTIONS.contains(name)))
                        .toList();
        if (!unknown.isEmpty()) {
            problems.add(
                    heading
                            + ": the bill's "
                            + String.join(", ", unknown)
                            + " is none of the standard texts pinned: "
                            + String.join(", ", new TreeMap<>(StandardTexts.STANDARD).keySet())
                            + ", with the exception "
                            + String.join(", ", new java.util.TreeSet<>(StandardTexts.EXCEPTIONS)));
            return null;
        }
        final TreeMap<String, Text> standard = new TreeMap<>();
        final List<String> files = new ArrayList<>(component.exceptions());
        named.forEach(name -> files.addAll(StandardTexts.STANDARD.getOrDefault(name, List.of())));
        for (String file : files) {
            standard.put(
                    file,
                    new Text(
                            "standard text of "
                                    + file
                                    + ", SPDX license list "
                                    + StandardTexts.LICENSE_LIST,
                            StandardTexts.standardText(file)));
        }
        final List<Text> texts = new ArrayList<>(standard.values());
        texts.addAll(own.values());
        final String license =
                String.join(", ", named)
                        + (component.exceptions().isEmpty()
                                ? ""
                                : " with " + String.join(", ", component.exceptions()))
                        + " - as the bill names it";
        return new Section(heading, license, texts);
    }

    private static String sha256(Path jar) throws IOException {
        try (InputStream in = Files.newInputStream(jar)) {
            final java.security.MessageDigest digest =
                    java.security.MessageDigest.getInstance("SHA-256");
            final byte[] buffer = new byte[1 << 16];
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                digest.update(buffer, 0, read);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("every Java has SHA-256", ex);
        }
    }

    private static boolean licenseFile(String name) {
        final String base = name.substring(name.lastIndexOf('/') + 1);
        return !NO_TEXT.matcher(base).matches()
                && (NoticeText.NAME.matcher(base).matches() || DIRECTORY.matcher(name).matches());
    }

    /**
     * Tells a jar's {@code groupId:artifactId:version}: from the {@code pom.properties} its file is
     * named after, {@code <artifact>-<version>.jar} or {@code
     * <artifact>-<version>-<classifier>.jar}; otherwise - a fat jar, or one Gradle built without,
     * as Spring Boot's - from the bill entry carrying its SHA-256.
     */
    private static @Nullable String coordinates(
            ZipFile zip, Path jar, String hash, Map<String, Component> licenses)
            throws IOException, Stop {
        final List<String[]> found = new ArrayList<>();
        final Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            final ZipEntry entry = entries.nextElement();
            if (entry.getName().startsWith("META-INF/maven/")
                    && entry.getName().endsWith("/pom.properties")) {
                final Properties properties = new Properties();
                properties.load(new StringReader(read(zip, entry, jar.toString())));
                final String group = properties.getProperty("groupId");
                final String artifact = properties.getProperty("artifactId");
                final String version = properties.getProperty("version");
                if (group != null && artifact != null && version != null) {
                    found.add(new String[] {group, artifact, version});
                }
            }
        }
        // A shaded jar carries the pom.properties of what it embeds too; its own is the one its
        // file is named after.
        final String file = jar.getFileName().toString();
        final List<String> named = new ArrayList<>();
        for (String[] one : found) {
            final String stem = one[1] + "-" + one[2];
            if (file.equals(stem + ".jar")) {
                named.add(String.join(":", one));
            } else if (file.startsWith(stem + "-")
                    && file.endsWith(".jar")
                    && CLASSIFIER
                            .matcher(file.substring(stem.length() + 1, file.length() - 4))
                            .matches()) {
                named.add(
                        String.join(":", one)
                                + ":"
                                + file.substring(stem.length() + 1, file.length() - 4));
            }
        }
        if (named.size() == 1) {
            return named.getFirst();
        }
        final List<String> billed =
                licenses.entrySet().stream()
                        .filter(entry -> hash.equals(entry.getValue().sha256()))
                        .map(Map.Entry::getKey)
                        .toList();
        return billed.size() == 1 ? billed.getFirst() : null;
    }

    private static String read(ZipFile zip, ZipEntry entry, String where) throws IOException, Stop {
        try (InputStream in = zip.getInputStream(entry)) {
            final byte[] bytes = in.readNBytes(NoticeText.MOST_BYTES + 1);
            if (bytes.length > NoticeText.MOST_BYTES) {
                throw Stop.refused(
                        where + " " + entry.getName() + " is larger than a license text can be");
            }
            return NoticeText.decode(bytes, where + " " + entry.getName());
        }
    }
}
