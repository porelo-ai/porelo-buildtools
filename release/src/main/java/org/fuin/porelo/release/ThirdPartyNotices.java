package org.fuin.porelo.release;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.fuin.porelo.release.NoticeBill.Component;

/**
 * Writes a package's third-party notices from the jars compiled into its native executable and the
 * runtime the executable carries.
 *
 * <p>Each jar is one section headed by its Maven coordinates. It holds the standard text of each
 * license and exception its CycloneDX bill names - the effective POM's, parents' included - and, in
 * full, every file the jar carries named license, notice or copying, and every file under a {@code
 * license} or {@code licenses} directory: those are where a jar names what it embeds, such as
 * jackson-core's FastDoubleParser or plexus-utils' Extreme! Lab code. A jar the bill has no entry
 * for, names no license for, or names one the pinned standard texts do not hold, is refused. The
 * runtime is one more section, from the JDK's own license files and its whole {@code legal/}
 * directory: which modules an image reaches no build output says, and naming every one is never
 * less than the image needs. A text that stood once is named, not repeated. The same input gives
 * the same bytes.
 */
final class ThirdPartyNotices {

    private record Made(String text, int written, int own) {}

    private final PrintStream out;

    private final PrintStream err;

    /**
     * Constructor.
     *
     * @param out where the result goes
     * @param err where a refusal goes
     */
    ThirdPartyNotices(PrintStream out, PrintStream err) {
        this.out = out;
        this.err = err;
    }

    /**
     * Writes the notices of a classpath and a JDK into a file.
     *
     * @param classpath a file naming the jars, separated by lines or the path separator, as {@code
     *     dependency:build-classpath} writes it
     * @param bill the build's CycloneDX bill in JSON
     * @param jdk the JDK the executable is built with
     * @param target the file to write
     * @param own the project's own modules, matched against {@code groupId:artifactId}
     * @return 0 when written, {@link Stop#REFUSED} when a jar's license cannot be told, {@link
     *     Stop#UNANSWERED} when an input cannot be read
     */
    int write(Path classpath, Path bill, Path jdk, Path target, Pattern own) {
        try {
            final List<Path> jars = classpath(classpath);
            final Made made = make(jars, NoticeBill.licenses(bill), jdk, own);
            final String text = made.text();
            final Path temporary =
                    Files.createTempFile(parent(target), ".third-party-notices", ".tmp");
            try {
                Files.writeString(temporary, text, UTF_8);
                // A temporary file is the owner's alone; the notice is for everyone the package
                // reaches. A file system without POSIX permissions, such as Windows' NTFS, keeps
                // the access its directory gives.
                if (Files.getFileAttributeView(
                                temporary, java.nio.file.attribute.PosixFileAttributeView.class)
                        != null) {
                    Files.setPosixFilePermissions(
                            temporary,
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
                }
                Files.move(
                        temporary,
                        target,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
            out.println(
                    "OK    "
                            + target
                            + " holds the notices of "
                            + made.written()
                            + " jar(s) and the runtime; "
                            + made.own()
                            + " of the project's own left out");
            return 0;
        } catch (Stop stop) {
            err.println("FAIL  " + stop.getMessage());
            return stop.code();
        } catch (IOException ex) {
            err.println("could not write " + target + ": " + ex.getMessage());
            return Stop.UNANSWERED;
        }
    }

    /**
     * Reads a classpath file.
     *
     * @param file the file
     * @return the entries, in the file's order
     * @throws Stop when it cannot be read or names nothing
     */
    static List<Path> classpath(Path file) throws Stop {
        final String text;
        try {
            text = Files.readString(file, UTF_8);
        } catch (IOException ex) {
            throw Stop.unanswered("could not read the classpath " + file + ": " + ex.getMessage());
        }
        final List<Path> entries = new ArrayList<>();
        for (String entry : text.split("[\\r\\n" + Pattern.quote(File.pathSeparator) + "]")) {
            if (!entry.isBlank()) {
                entries.add(Path.of(entry.strip()));
            }
        }
        if (entries.isEmpty()) {
            throw Stop.unanswered("the classpath " + file + " names no entry");
        }
        return entries;
    }

    /**
     * Makes the notices' text.
     *
     * @param classpath the entries compiled in
     * @param licenses the licenses the bill names, by {@code groupId:artifactId:version}, with
     *     {@code :classifier} where it names one
     * @param jdk the JDK the executable is built with
     * @param own the project's own modules, matched against {@code groupId:artifactId}
     * @return the text
     * @throws Stop when a jar's license cannot be told, or an input is unreadable
     */
    static String notices(
            List<Path> classpath, Map<String, Component> licenses, Path jdk, Pattern own)
            throws Stop {
        return make(classpath, licenses, jdk, own).text();
    }

    private static Made make(
            List<Path> classpath, Map<String, Component> licenses, Path jdk, Pattern own)
            throws Stop {
        final JarLicenseScanner.Scanned scanned = JarLicenseScanner.scan(classpath, licenses, own);
        final List<NoticeText.Section> all = new ArrayList<>(scanned.sections());
        all.add(RuntimeLicenses.runtime(jdk));
        return new Made(NoticeText.render(all), scanned.sections().size(), scanned.owned());
    }

    private static Path parent(Path file) throws Stop {
        final Path parent = file.toAbsolutePath().normalize().getParent();
        if (parent == null) {
            throw Stop.unanswered(file + " has no directory");
        }
        return parent;
    }
}
