package org.fuin.porelo.release;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.cyclonedx.model.Component;
import org.jspecify.annotations.Nullable;

/**
 * Whether the {@code .deb} and the {@code .rpm} a build made carry the license texts of what the
 * executable compiles in from outside the project, read from the packages.
 *
 * <p>A package that ships a component without the texts its license asks for is distributed against
 * that license, and a new dependency must not slip in without its section. The notices and the bill
 * are read from the built deb, as {@link ThirdPartyNotices} wrote the one from the other; the rpm's
 * notices are held to the deb's by digest, so a mapping that drops or replaces the file in one
 * package shows. A section's heading is read by the rule {@link NoticeText} writes it between, so
 * the writer and this reader cannot drift apart.
 */
final class CheckPackageNotices {

    /** The project's own modules, whose licenses stand in its own files, by default. */
    static final Pattern OWN = Pattern.compile("org\\.fuin\\.porelo:.*");

    private static final String FILE = "THIRD-PARTY-NOTICES";

    private static final String RUNTIME = "GraalVM runtime ";

    /** Reads files from a built package. */
    interface PackageFiles {

        /**
         * The real {@code dpkg-deb}, {@code tar}, {@code rpm2cpio}, {@code cpio} and {@code rpm}.
         */
        PackageFiles TOOLS =
                new PackageFiles() {
                    @Override
                    public byte[] debFile(Path deb, String path) throws IOException {
                        final Path tar = Files.createTempFile("package-notices", ".tar");
                        Path out = null;
                        try {
                            out = Files.createTempFile("package-notices", ".out");
                            Tools.toFile(null, tar, "dpkg-deb", "--fsys-tarfile", deb.toString());
                            Tools.toFile(null, out, "tar", "-xOf", tar.toString(), path);
                            return Files.readAllBytes(out);
                        } finally {
                            Files.deleteIfExists(tar);
                            if (out != null) {
                                Files.deleteIfExists(out);
                            }
                        }
                    }

                    @Override
                    public byte[] rpmFile(Path rpm, String path) throws IOException {
                        final Path cpio = Files.createTempFile("package-notices", ".cpio");
                        Path out = null;
                        try {
                            out = Files.createTempFile("package-notices", ".out");
                            Tools.toFile(null, cpio, "rpm2cpio", rpm.toString());
                            Tools.toFile(cpio, out, "cpio", "-i", "--to-stdout", "--quiet", path);
                            return Files.readAllBytes(out);
                        } finally {
                            Files.deleteIfExists(cpio);
                            if (out != null) {
                                Files.deleteIfExists(out);
                            }
                        }
                    }

                    @Override
                    public String rpmLicenses(Path rpm) throws IOException {
                        return Tools.run("rpm", "-qLp", rpm.toString());
                    }
                };

        /**
         * Reads one file of a deb, by its exact path in the deb's data.
         *
         * @param deb the package
         * @param path the path, such as {@code ./usr/share/doc/NAME/FILE}
         * @return the file's bytes
         * @throws IOException when the package cannot be read or holds no such file
         */
        byte[] debFile(Path deb, String path) throws IOException;

        /**
         * Reads one file of an rpm, by its exact path in the rpm's payload.
         *
         * @param rpm the package
         * @param path the path, such as {@code ./usr/share/licenses/NAME/FILE}
         * @return the file's bytes
         * @throws IOException when the package cannot be read; a path the payload lacks may read as
         *     empty, as {@code cpio} answers it
         */
        byte[] rpmFile(Path rpm, String path) throws IOException;

        /**
         * Lists the files an rpm marks as license files.
         *
         * @param rpm the package
         * @return their paths, one per line
         * @throws IOException when the package cannot be read
         */
        String rpmLicenses(Path rpm) throws IOException;
    }

    private final PrintStream out;

    private final PrintStream err;

    private final PackageFiles files;

    /**
     * Reads the packages with the files given.
     *
     * @param out where the result goes
     * @param err where a refusal goes
     * @param files what reads each package's files
     */
    CheckPackageNotices(PrintStream out, PrintStream err, PackageFiles files) {
        this.out = out;
        this.err = err;
        this.files = files;
    }

    /**
     * Checks the newest {@code .deb} and {@code .rpm} of a name in a directory.
     *
     * @param name the package's name
     * @param directory where the build wrote the packages
     * @param own the project's own modules, matched against {@code groupId:artifactId}, which need
     *     no section
     * @param required {@code groupId:artifactId} of each component the deb's bill must hold
     * @return 0 when every claim holds, {@link Stop#REFUSED} otherwise, {@link Stop#UNANSWERED}
     *     when a package or its bill is missing or cannot be read
     */
    int check(String name, Path directory, Pattern own, List<String> required) {
        final Optional<Path> deb;
        final Optional<Path> rpm;
        try {
            deb = Tools.newest(directory, name + "_", ".deb");
            rpm = Tools.newest(directory, name + "-", ".rpm");
        } catch (IOException ex) {
            err.println("could not list " + directory + ": " + ex.getMessage());
            return Stop.UNANSWERED;
        }
        if (deb.isEmpty() || rpm.isEmpty()) {
            err.println(
                    "no "
                            + name
                            + " .deb and .rpm in "
                            + directory
                            + " - built by the dist profile?");
            return Stop.UNANSWERED;
        }
        final String inDoc = "./usr/share/doc/" + name + "/" + FILE;
        final String inLicenses = "/usr/share/licenses/" + name + "/" + FILE;
        final byte[] debNotices;
        final byte[] rpmNotices;
        final byte[] billJson;
        final String licenses;
        try {
            debNotices = files.debFile(deb.get(), inDoc);
            billJson = files.debFile(deb.get(), "./usr/share/porelo/sbom/" + name + ".cdx.json");
            rpmNotices = files.rpmFile(rpm.get(), "." + inLicenses);
            licenses = files.rpmLicenses(rpm.get());
        } catch (IOException ex) {
            err.println("could not read the packages: " + ex.getMessage());
            return Stop.UNANSWERED;
        }
        final Bill bill;
        try {
            bill = Bill.read(billJson);
        } catch (IllegalArgumentException ex) {
            err.println("could not read the deb's bill: " + ex.getMessage());
            return Stop.UNANSWERED;
        }
        final List<String> problems = new ArrayList<>();
        if (licenses.lines().map(String::strip).noneMatch(inLicenses::equals)) {
            problems.add("the rpm does not list " + inLicenses + " among its license files");
        }
        if (!sha256(rpmNotices).equals(sha256(debNotices))) {
            // By digest: the file is some 800 KB, too long to show in a failure.
            problems.add("the rpm's " + inLicenses + " differs from the deb's " + inDoc);
        }
        final List<String> components = thirdParty(bill, own);
        problems.addAll(malformed(bill));
        try {
            final String notices = NoticeText.decode(debNotices, "the deb's " + inDoc);
            problems.addAll(problems(notices, components, required, bill));
        } catch (Stop ex) {
            problems.add(ex.getMessage());
        }
        if (!problems.isEmpty()) {
            problems.forEach(problem -> err.println("FAIL  " + problem));
            return Stop.REFUSED;
        }
        out.println(
                "OK    "
                        + deb.get().getFileName()
                        + " and "
                        + rpm.get().getFileName()
                        + " carry one "
                        + FILE
                        + " with a section for each of the "
                        + components.size()
                        + " third-party components of the deb's bill and for the runtime");
        return 0;
    }

    /**
     * Returns every way a notices file falls short of the bill.
     *
     * @param notices the file's text
     * @param components {@code group:name:version}, with {@code :classifier} where the bill names
     *     one, of each third-party component of the bill
     * @param required {@code groupId:artifactId} of each Maven component the bill must hold
     * @param bill the bill
     * @return problems, empty when the file holds every section
     */
    static List<String> problems(
            String notices, List<String> components, List<String> required, Bill bill) {
        final List<String> problems = new ArrayList<>();
        for (String one : required) {
            if (bill.components().values().stream()
                    .noneMatch(c -> maven(c) && one.equals(c.getGroup() + ":" + c.getName()))) {
                problems.add("the deb's bill has no Maven component " + one);
            }
        }
        if (components.isEmpty()) {
            // An empty list would pass a file with no section at all.
            problems.add("the deb's bill names no third-party Maven component");
        }
        final List<String> headings = sectionHeadings(notices);
        for (String component : components) {
            if (headings.stream().noneMatch(h -> sectionOf(h, component))) {
                problems.add("the file has no section for " + component);
            }
        }
        if (headings.stream()
                .noneMatch(
                        h -> h.startsWith(RUNTIME) && !h.substring(RUNTIME.length()).isBlank())) {
            problems.add("the file has no section " + RUNTIME + "VERSION");
        }
        return problems;
    }

    /**
     * Whether a heading is the section of a component. A component the bill names without a
     * classifier is held by its own heading or by the section of one of its classifiers' jars; one
     * with a classifier only by its own. A later version's heading is never another's section.
     */
    private static boolean sectionOf(String heading, String component) {
        if (heading.equals(component)) {
            return true;
        }
        final boolean classified = component.split(":", -1).length > 3;
        return !classified
                && heading.startsWith(component + ":")
                && heading.length() > component.length() + 1
                && !heading.substring(component.length() + 1).contains(":");
    }

    /**
     * Lists the Maven components of a bill that are not the project's own.
     *
     * @param bill the bill
     * @param own the project's own modules, matched against {@code groupId:artifactId}
     * @return {@code group:name:version}, with {@code :classifier} where its purl names one, of
     *     each, once, in the bill's order; a component lacking one of the three is left to {@link
     *     #malformed}
     */
    static List<String> thirdParty(Bill bill, Pattern own) {
        final Set<String> found = new LinkedHashSet<>();
        for (Component c : bill.components().values()) {
            if (maven(c)
                    && complete(c)
                    && !own.matcher(c.getGroup() + ":" + c.getName()).matches()) {
                final String classifier = classifier(c.getPurl());
                found.add(
                        c.getGroup()
                                + ":"
                                + c.getName()
                                + ":"
                                + c.getVersion()
                                + (classifier == null ? "" : ":" + classifier));
            }
        }
        return List.copyOf(found);
    }

    /**
     * Names each Maven component of a bill that lacks its group, name or version, which no section
     * could be asked for.
     *
     * @param bill the bill
     * @return one problem per such component
     */
    static List<String> malformed(Bill bill) {
        final List<String> problems = new ArrayList<>();
        for (Component c : bill.components().values()) {
            if (maven(c) && !complete(c)) {
                problems.add(
                        "the deb's bill names a Maven component without its group, name or"
                                + " version: "
                                + c.getPurl());
            }
        }
        return problems;
    }

    private static boolean maven(Component c) {
        final String purl = c.getPurl();
        return purl != null && purl.startsWith("pkg:maven/");
    }

    private static boolean complete(Component c) {
        return Stream.of(c.getGroup(), c.getName(), c.getVersion())
                .allMatch(part -> part != null && !part.isBlank());
    }

    /** The {@code classifier} qualifier of a purl, or null when it names none. */
    private static @Nullable String classifier(String purl) {
        final int query = purl.indexOf('?');
        if (query < 0) {
            return null;
        }
        final String qualifiers = purl.substring(query + 1).replaceFirst("#.*$", "");
        for (String one : qualifiers.split("&")) {
            if (one.startsWith("classifier=") && one.length() > "classifier=".length()) {
                return one.substring("classifier=".length());
            }
        }
        return null;
    }

    /**
     * Finds the heading of each section: a line between two of the generator's rules, or followed
     * by its {@code License:} line before the second. The license texts draw rules of their own.
     *
     * @param notices the file's text
     * @return the headings, in the file's order
     */
    static List<String> sectionHeadings(String notices) {
        final List<String> lines = notices.lines().toList();
        final List<String> headings = new ArrayList<>();
        for (int i = 1; i + 1 < lines.size(); i++) {
            final boolean closed =
                    NoticeText.RULE.equals(lines.get(i + 1))
                            || (lines.get(i + 1).startsWith("License: ")
                                    && i + 2 < lines.size()
                                    && NoticeText.RULE.equals(lines.get(i + 2)));
            if (NoticeText.RULE.equals(lines.get(i - 1)) && closed) {
                headings.add(lines.get(i));
            }
        }
        return headings;
    }

    private static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("every JDK has SHA-256", ex);
        }
    }
}
