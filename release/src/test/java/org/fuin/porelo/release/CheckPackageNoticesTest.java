package org.fuin.porelo.release;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CheckPackageNoticesTest {

    private static final String NAME = "porelo-agent-claude";

    private static final String IN_DOC = "./usr/share/doc/" + NAME + "/THIRD-PARTY-NOTICES";

    private static final String IN_LICENSES =
            "/usr/share/licenses/" + NAME + "/THIRD-PARTY-NOTICES";

    private static final String BILL = "./usr/share/porelo/sbom/" + NAME + ".cdx.json";

    private static final Pattern OWN = CheckPackageNotices.OWN;

    /** The packages' files, as the fake tools hand them out, and what was asked of them. */
    private static final class Packages implements CheckPackageNotices.PackageFiles {

        private final Map<String, byte[]> deb = new HashMap<>();

        private final Map<String, byte[]> rpm = new HashMap<>();

        private String licenses = IN_LICENSES + "\n/usr/share/licenses/" + NAME + "/LICENSE\n";

        private @Nullable String failing;

        private final List<String> asked = new ArrayList<>();

        Packages notices(String text) {
            deb.put(IN_DOC, text.getBytes(UTF_8));
            rpm.put("." + IN_LICENSES, text.getBytes(UTF_8));
            return this;
        }

        Packages bill(String json) {
            deb.put(BILL, json.getBytes(UTF_8));
            return this;
        }

        @Override
        public byte[] debFile(Path deb, String path) throws IOException {
            return read(this.deb, "dpkg-deb " + deb.getFileName(), path);
        }

        @Override
        public byte[] rpmFile(Path rpm, String path) throws IOException {
            return read(this.rpm, "rpm2cpio " + rpm.getFileName(), path);
        }

        @Override
        public String rpmLicenses(Path rpm) throws IOException {
            asked.add("rpm -qLp " + rpm.getFileName());
            if ("rpm".equals(failing)) {
                throw new IOException("[rpm, -qLp]: the rpm cannot be read");
            }
            return licenses;
        }

        private byte[] read(Map<String, byte[]> files, String tool, String path)
                throws IOException {
            asked.add(tool + " " + path);
            if (tool.startsWith(String.valueOf(failing))) {
                throw new IOException("[" + tool + "]: the package cannot be read");
            }
            final byte[] file = files.get(path);
            if (file == null) {
                throw new IOException("[" + tool + "]: no " + path + " in the package");
            }
            return file;
        }
    }

    private record Result(int code, String out, String err) {}

    private static String notices(String... headings) {
        final List<NoticeText.Section> sections = new ArrayList<>();
        for (String heading : headings) {
            final boolean runtime = heading.startsWith("GraalVM runtime ");
            sections.add(
                    new NoticeText.Section(
                            heading,
                            runtime ? null : "Apache-2.0",
                            List.of(
                                    new NoticeText.Text(
                                            "LICENSE", "The text of " + heading + "\n"))));
        }
        return NoticeText.render(sections);
    }

    private static String bill(String... coordinates) {
        final String components =
                List.of(coordinates).stream()
                        .map(
                                c -> {
                                    final String[] p = c.split(":", 4);
                                    final String purl =
                                            p.length > 3
                                                    ? p[3]
                                                    : "pkg:maven/" + p[0] + "/" + p[1] + "@" + p[2];
                                    return "{\"type\":\"library\",\"group\":\""
                                            + p[0]
                                            + "\",\"name\":\""
                                            + p[1]
                                            + "\",\"version\":\""
                                            + p[2]
                                            + "\",\"purl\":\""
                                            + purl
                                            + "\"}";
                                })
                        .collect(Collectors.joining(","));
        return "{\"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.6\",\"version\":1,"
                + "\"components\":["
                + components
                + "]}";
    }

    private static Packages good() {
        return new Packages()
                .notices(
                        notices(
                                "org.jspecify:jspecify:1.0.0",
                                "org.yaml:snakeyaml:2.4",
                                "GraalVM runtime 25.0.1"))
                .bill(
                        bill(
                                "org.yaml:snakeyaml:2.4",
                                "org.jspecify:jspecify:1.0.0",
                                "org.fuin.porelo:porelo-agent-api:0.5.1"));
    }

    private static Path dist(Path dir) throws IOException {
        Files.writeString(dir.resolve(NAME + "_0.5.1_amd64.deb"), "deb");
        Files.writeString(dir.resolve(NAME + "-0.5.1-1.x86_64.rpm"), "rpm");
        return dir;
    }

    private static Result check(Packages packages, Path dist, Pattern own, List<String> required) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final int code =
                new CheckPackageNotices(
                                new PrintStream(out, true, UTF_8),
                                new PrintStream(err, true, UTF_8),
                                packages)
                        .check(NAME, dist, own, required);
        return new Result(code, out.toString(UTF_8), err.toString(UTF_8));
    }

    private static Result check(Packages packages, Path dist) {
        return check(packages, dist, OWN, List.of());
    }

    @Test
    void passesPackagesWhoseNoticesHoldEveryComponentOfTheBill(@TempDir Path dir)
            throws IOException {
        final Result result = check(good(), dist(dir));

        assertThat(result.code()).as(result.err()).isZero();
        assertThat(result.out())
                .as("one OK line naming both packages")
                .startsWith("OK    ")
                .contains(NAME + "_0.5.1_amd64.deb")
                .contains(NAME + "-0.5.1-1.x86_64.rpm");
    }

    @Test
    void refusesANoticesFileWithoutTheSectionOfOneComponent(@TempDir Path dir) throws IOException {
        final Packages packages =
                good().notices(notices("org.jspecify:jspecify:1.0.0", "GraalVM runtime 25.0.1"));

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err())
                .contains("FAIL  the file has no section for org.yaml:snakeyaml:2.4");
    }

    @Test
    void countsAClassifierSectionAsTheSectionOfItsComponent(@TempDir Path dir) throws IOException {
        final Packages packages =
                new Packages()
                        .notices(
                                notices(
                                        "io.netty:netty-transport-native-epoll:4.2.1:linux-x86_64",
                                        "GraalVM runtime 25.0.1"))
                        .bill(bill("io.netty:netty-transport-native-epoll:4.2.1"));

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).as(result.err()).isZero();
    }

    @Test
    void aLaterVersionsSectionIsNotTheSectionOfAnEarlierOne(@TempDir Path dir) throws IOException {
        final Packages packages =
                new Packages()
                        .notices(notices("org.example:lib:1.0.1", "GraalVM runtime 25.0.1"))
                        .bill(bill("org.example:lib:1.0"));

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err()).contains("FAIL  the file has no section for org.example:lib:1.0");
    }

    @Test
    void refusesAnRpmWhoseNoticesDifferByOneByte(@TempDir Path dir) throws IOException {
        final Packages packages = good();
        final byte[] changed = packages.rpm.get("." + IN_LICENSES).clone();
        changed[changed.length - 2]++;
        packages.rpm.put("." + IN_LICENSES, changed);

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err()).contains("FAIL  ").contains("differs from the deb's");
    }

    @Test
    void refusesAnRpmThatDoesNotListTheNoticesAsALicense(@TempDir Path dir) throws IOException {
        final Packages packages = good();
        packages.licenses = "/usr/share/licenses/" + NAME + "/LICENSE\n";

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err()).contains("FAIL  the rpm does not list " + IN_LICENSES);
    }

    @Test
    void doesNotAskForTheProjectsOwnModules(@TempDir Path dir) throws IOException {
        // good()'s bill holds org.fuin.porelo:porelo-agent-api, which has no section.
        final Result result = check(good(), dist(dir));

        assertThat(result.code()).as(result.err()).isZero();
    }

    @Test
    void asksForAModuleOfAnotherGroupWhenOwnNamesOnlyThis(@TempDir Path dir) throws IOException {
        final Result result =
                check(good(), dist(dir), Pattern.compile("org\\.jspecify:.*"), List.of());

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err())
                .contains("no section for org.fuin.porelo:porelo-agent-api:0.5.1")
                .doesNotContain("no section for org.jspecify");
    }

    @Test
    void refusesANoticesFileWithoutTheRuntime(@TempDir Path dir) throws IOException {
        final Packages packages =
                good().notices(notices("org.jspecify:jspecify:1.0.0", "org.yaml:snakeyaml:2.4"));

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err()).contains("FAIL  the file has no section GraalVM runtime");
    }

    @Test
    void refusesABillWithoutAThirdPartyMavenComponent(@TempDir Path dir) throws IOException {
        // An empty list would let a file with no section at all pass.
        final Packages packages =
                new Packages()
                        .notices(notices("GraalVM runtime 25.0.1"))
                        .bill(bill("org.fuin.porelo:porelo-agent-api:0.5.1"));

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err())
                .contains("FAIL  the deb's bill names no third-party Maven component");
    }

    @Test
    void refusesABillThatLostARequiredComponent(@TempDir Path dir) throws IOException {
        // Each section present for a bill that shrank: only a named floor sees it.
        final Packages packages =
                new Packages()
                        .notices(notices("org.jspecify:jspecify:1.0.0", "GraalVM runtime 25.0.1"))
                        .bill(bill("org.jspecify:jspecify:1.0.0"));

        final Result result =
                check(
                        packages,
                        dist(dir),
                        OWN,
                        List.of("org.yaml:snakeyaml", "org.jspecify:jspecify"));

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err())
                .contains("FAIL  the deb's bill has no Maven component org.yaml:snakeyaml")
                .doesNotContain("component org.jspecify:jspecify");
    }

    @Test
    void passesARequiredComponentTheBillHolds(@TempDir Path dir) throws IOException {
        final Result result =
                check(
                        good(),
                        dist(dir),
                        OWN,
                        List.of("org.yaml:snakeyaml", "org.jspecify:jspecify"));

        assertThat(result.code()).as(result.err()).isZero();
    }

    @Test
    void listsEveryProblemOfBothPackagesTogether(@TempDir Path dir) throws IOException {
        final Packages packages = good().notices(notices("org.jspecify:jspecify:1.0.0"));
        packages.licenses = "";

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err().lines().filter(line -> line.startsWith("FAIL  ")))
                .as("the missing section, the missing runtime and the unlisted license")
                .hasSize(3);
    }

    @Test
    void stopsUnansweredWhenTheRpmIsMissing(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve(NAME + "_0.5.1_amd64.deb"), "deb");

        final Result result = check(good(), dir);

        assertThat(result.code()).isEqualTo(Stop.UNANSWERED);
        assertThat(result.err()).contains("no " + NAME + " .deb and .rpm in");
    }

    @Test
    void stopsUnansweredWhenAToolFails(@TempDir Path dir) throws IOException {
        final Packages packages = good();
        packages.failing = "rpm2cpio";

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).isEqualTo(Stop.UNANSWERED);
        assertThat(result.err()).contains("could not read the packages").contains("rpm2cpio");
    }

    @Test
    void stopsUnansweredWhenTheBillCannotBeRead(@TempDir Path dir) throws IOException {
        final Packages packages = good().bill("not a bill");

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).isEqualTo(Stop.UNANSWERED);
        assertThat(result.err()).contains("could not read the deb's bill");
    }

    @Test
    void namesItsUsageAndReadsNothingWhenAnArgumentIsWrong(@TempDir Path dir) throws IOException {
        final Packages packages = good();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, UTF_8);
        final PrintStream errors = new PrintStream(err, true, UTF_8);

        assertThat(RepositoryChecks.checkPackageNotices(List.of(NAME), out, errors, packages))
                .as("a missing directory")
                .isEqualTo(Stop.UNANSWERED);
        assertThat(
                        RepositoryChecks.checkPackageNotices(
                                List.of(NAME, dir.toString(), "--own", "("), out, errors, packages))
                .as("an own pattern that does not compile")
                .isEqualTo(Stop.UNANSWERED);
        assertThat(
                        RepositoryChecks.checkPackageNotices(
                                List.of(NAME, dir.toString(), "--require", "snakeyaml"),
                                out,
                                errors,
                                packages))
                .as("a required component without its group")
                .isEqualTo(Stop.UNANSWERED);
        assertThat(err.toString(UTF_8)).contains("usage: check-package-notices NAME DIRECTORY");
        assertThat(packages.asked).as("what was read").isEmpty();
    }

    @Test
    void takesEveryRequireAndTheOwnPatternFromTheCommandLine(@TempDir Path dir) throws IOException {
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final int code =
                RepositoryChecks.checkPackageNotices(
                        List.of(
                                NAME,
                                dist(dir).toString(),
                                "--require",
                                "org.yaml:snakeyaml",
                                "--own",
                                "org\\.fuin\\.porelo:.*",
                                "--require=com.example:gone"),
                        new PrintStream(new ByteArrayOutputStream(), true, UTF_8),
                        new PrintStream(err, true, UTF_8),
                        good());

        assertThat(code).isEqualTo(Stop.REFUSED);
        assertThat(err.toString(UTF_8))
                .contains("no Maven component com.example:gone")
                .doesNotContain("no Maven component org.yaml:snakeyaml");
    }

    @Test
    void findsTheHeadingsTheGeneratorWritesAndNoRuleOfALicenseText() {
        final String text =
                NoticeText.render(
                        List.of(
                                new NoticeText.Section(
                                        "org.example:lib:1.0",
                                        "MIT",
                                        List.of(
                                                new NoticeText.Text(
                                                        "LICENSE",
                                                        NoticeText.RULE
                                                                + "\nnot a heading\n"
                                                                + NoticeText.RULE
                                                                + "x\n"))),
                                new NoticeText.Section("GraalVM runtime 25.0.1", null, List.of())));

        assertThat(CheckPackageNotices.sectionHeadings(text))
                .containsExactly("org.example:lib:1.0", "GraalVM runtime 25.0.1");
    }

    @Test
    void refusesNoticesThatAreNotUtf8(@TempDir Path dir) throws IOException {
        final Packages packages = good();
        final byte[] text = packages.deb.get(IN_DOC).clone();
        text[text.length - 3] = (byte) 0xff;
        packages.deb.put(IN_DOC, text);
        packages.rpm.put("." + IN_LICENSES, text);

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err()).contains("FAIL  ").contains("is not UTF-8 text");
    }

    @Test
    void aRequiredComponentMustBeAMavenOne(@TempDir Path dir) throws IOException {
        // A required dependency the bill lists under another purl is not checked for a section.
        final Packages packages =
                good().bill(
                                bill(
                                        "org.jspecify:jspecify:1.0.0",
                                        "org.yaml:snakeyaml:2.4:pkg:generic/snakeyaml@2.4"));

        final Result result = check(packages, dist(dir), OWN, List.of("org.yaml:snakeyaml"));

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err())
                .contains("FAIL  the deb's bill has no Maven component org.yaml:snakeyaml");
    }

    @Test
    void refusesAMavenComponentWithoutItsVersion(@TempDir Path dir) throws IOException {
        final Packages packages =
                good().bill(
                                bill("org.jspecify:jspecify:1.0.0", "org.yaml:snakeyaml:2.4")
                                        .replace("\"version\":\"2.4\",", ""));

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err())
                .contains("without its group, name or version: pkg:maven/org.yaml/snakeyaml@2.4")
                .doesNotContain("null");
    }

    @Test
    void eachClassifierOfAComponentNeedsItsOwnSection(@TempDir Path dir) throws IOException {
        final String epoll = "io.netty:netty-transport-native-epoll:4.2.1";
        final Packages packages =
                new Packages()
                        .notices(notices(epoll + ":linux-x86_64", "GraalVM runtime 25.0.1"))
                        .bill(
                                bill(
                                        epoll
                                                + ":pkg:maven/io.netty/netty-transport-native-epoll@4.2.1"
                                                + "?classifier=linux-x86_64",
                                        epoll
                                                + ":pkg:maven/io.netty/netty-transport-native-epoll@4.2.1"
                                                + "?classifier=linux-aarch_64"));

        final Result result = check(packages, dist(dir));

        assertThat(result.code()).isEqualTo(Stop.REFUSED);
        assertThat(result.err().lines().filter(line -> line.startsWith("FAIL  ")))
                .containsExactly("FAIL  the file has no section for " + epoll + ":linux-aarch_64");
    }

    @Test
    void anEmptyClassifierIsNoSection(@TempDir Path dir) throws IOException {
        final Packages packages =
                new Packages()
                        .notices(notices("org.example:lib:1.0:", "GraalVM runtime 25.0.1"))
                        .bill(bill("org.example:lib:1.0"));

        assertThat(check(packages, dist(dir)).code()).isEqualTo(Stop.REFUSED);
    }

    @Test
    void anOptionsValueIsTheWordAfterIt(@TempDir Path dir) throws IOException {
        final Packages packages = good();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();

        assertThat(
                        RepositoryChecks.checkPackageNotices(
                                List.of(
                                        NAME,
                                        dir.toString(),
                                        "--own",
                                        "--require",
                                        "org.yaml:snakeyaml",
                                        "extra"),
                                new PrintStream(new ByteArrayOutputStream(), true, UTF_8),
                                new PrintStream(err, true, UTF_8),
                                packages))
                .isEqualTo(Stop.UNANSWERED);
        assertThat(err.toString(UTF_8)).contains("usage: check-package-notices");
        assertThat(packages.asked).isEmpty();
    }

    @Test
    void stopsUnansweredWhenTheBillIsNoCycloneDxBill(@TempDir Path dir) throws IOException {
        for (final String json : List.of("{}", "{\"bomFormat\":\"SPDX\",\"components\":[]}")) {
            final Result result = check(good().bill(json), dist(dir));

            assertThat(result.code()).as(json).isEqualTo(Stop.UNANSWERED);
            assertThat(result.err()).as(json).contains("not a CycloneDX bill");
        }
    }
}
