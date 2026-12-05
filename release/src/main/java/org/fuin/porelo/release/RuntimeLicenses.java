package org.fuin.porelo.release;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.fuin.porelo.release.NoticeText.Section;
import org.fuin.porelo.release.NoticeText.Text;

/** Reads the license texts of the runtime an executable carries, from the JDK's own files. */
final class RuntimeLicenses {

    private RuntimeLicenses() {
        throw new UnsupportedOperationException("Utility class");
    }

    static Section runtime(Path jdk) throws Stop {
        final Path legal = jdk.resolve("legal");
        if (!Files.isDirectory(legal, LinkOption.NOFOLLOW_LINKS)) {
            throw Stop.unanswered(jdk + " has no legal directory - is it a JDK?");
        }
        final TreeMap<String, Text> texts = new TreeMap<>();
        try (Stream<Path> top = Files.list(jdk);
                Stream<Path> below = Files.walk(legal)) {
            final List<Path> files =
                    Stream.concat(
                                    top.filter(
                                            path ->
                                                    NoticeText.NAME
                                                            .matcher(path.getFileName().toString())
                                                            .matches()),
                                    below)
                            .filter(Files::isRegularFile)
                            .toList();
            for (Path file : files) {
                final String name = jdk.relativize(file).toString().replace('\\', '/');
                texts.put(name, new Text(name, readFile(file)));
            }
        } catch (IOException ex) {
            throw Stop.unanswered("could not read " + jdk + ": " + ex.getMessage());
        }
        if (texts.isEmpty()) {
            throw Stop.unanswered(jdk + " has no license texts in its legal directory");
        }
        return new Section(
                "GraalVM runtime " + version(jdk), null, new ArrayList<>(texts.values()));
    }

    private static String version(Path jdk) throws Stop {
        final Properties release = new Properties();
        try {
            release.load(new StringReader(Files.readString(jdk.resolve("release"), UTF_8)));
        } catch (IOException ex) {
            throw Stop.unanswered(
                    "could not read " + jdk.resolve("release") + ": " + ex.getMessage());
        }
        final String version = release.getProperty("GRAALVM_VERSION");
        if (version == null || !version.matches("\"[0-9][0-9A-Za-z.+-]*\"")) {
            throw Stop.unanswered(jdk + " names no GRAALVM_VERSION in its release file");
        }
        return version.substring(1, version.length() - 1);
    }

    private static String readFile(Path text) throws Stop {
        try {
            if (Files.size(text) > NoticeText.MOST_BYTES) {
                throw Stop.refused(text + " is larger than a license text can be");
            }
            return NoticeText.decode(Files.readAllBytes(text), text.toString());
        } catch (IOException ex) {
            throw Stop.unanswered("could not read " + text + ": " + ex.getMessage());
        }
    }
}
