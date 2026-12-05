package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The form of {@code downloads.yml}: what is read, what is refused, and where each pin is read. */
class DownloadsTest {

    private static final String DIGEST = "a".repeat(64);

    private static final String OTHER = "b".repeat(64);

    private static final String IMAGE = "ubuntu:26.04@sha256:" + DIGEST;

    @TempDir Path dir;

    private static Downloads parse(String text) throws Stop {
        return Downloads.parse(new StringReader(text), "downloads.yml");
    }

    private static String host(String extra) {
        return "hosts:\n  - host: example.org\n    kind: file\n    mechanism: pinned_fetch\n"
                + extra;
    }

    private void write(String name, String text) throws IOException {
        final Path file = dir.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private Downloads.Pins resolve(String pins) throws Stop {
        return parse(host("    pins:\n" + pins)).resolve(dir);
    }

    // Prevents a form that drifts: the whole example of the document must stay readable.
    @Test
    void readsEveryKeyOfTheForm() throws Stop {
        final Downloads downloads =
                parse(
                        """
                        hosts:
                          - host: example.org
                            kind: file
                            mechanism: pinned_fetch
                            pins:
                              - {file: a.yml, key: x.y}
                              - {file: b.txt}
                              - {file: c.properties, url: u, sha256: s}
                              - {definition: agent}
                              - {definition: other, file: target/classes/o.yaml}
                              - {url: "https://example.org/k.asc", sha256: "%s"}
                          - host: repo.example.org
                            kind: registry
                            mechanism: none
                            reason: GitHub's cache.
                        check: [roles, playbooks]
                        exempt:
                          - {file: porelo.yml, reason: cannot COPY}
                        """
                                .formatted(DIGEST));

        assertThat(downloads.hosts()).hasSize(2);
        assertThat(downloads.hosts().getFirst().pins())
                .containsExactly(
                        new Downloads.Keyed("a.yml", "x.y"),
                        new Downloads.Whole("b.txt"),
                        new Downloads.Property("c.properties", "u", "s"),
                        new Downloads.Definition("agent", null),
                        new Downloads.Definition("other", "target/classes/o.yaml"),
                        new Downloads.Literal("https://example.org/k.asc", DIGEST));
        assertThat(downloads.check()).containsExactly("roles", "playbooks");
        assertThat(downloads.exempt())
                .containsExactly(new Downloads.Exempt("porelo.yml", "cannot COPY"));
    }

    // Prevents a misspelled key from passing as a form that holds nothing.
    @Test
    void refusesAKeyOfNoFormNamingFileAndKey() {
        assertThatThrownBy(() -> parse(host("    reasn: x\n")))
                .isInstanceOf(Stop.class)
                .hasMessage("downloads.yml: hosts[0].reasn is no key of this form");
        assertThatThrownBy(() -> parse("hosts: []\nextra: 1\n"))
                .hasMessage("downloads.yml: extra is no key of this form");
    }

    // Prevents a host with no mechanism, which no check could hold to anything.
    @Test
    void refusesAMissingKey() {
        assertThatThrownBy(() -> parse("hosts:\n  - host: example.org\n    kind: file\n"))
                .hasMessage("downloads.yml: hosts[0].mechanism is required");
    }

    // Prevents a fetch with no second source that gives no reason for it.
    @Test
    void refusesMechanismNoneWithoutAReasonAndTakesItWithOne() throws Stop {
        final String none = "hosts:\n  - host: example.org\n    kind: api\n    mechanism: none\n";

        assertThatThrownBy(() -> parse(none))
                .hasMessage("downloads.yml: hosts[0].reason is required with mechanism none");
        assertThatThrownBy(() -> parse(none + "    reason: '  '\n"))
                .hasMessageContaining("hosts[0].reason");
        assertThat(parse(none + "    reason: no second source\n").hosts().getFirst().reason())
                .isEqualTo("no second source");
    }

    // Prevents a pinned host that names no pin and gives no reason.
    @Test
    void refusesAPinnedFetchWithoutPinsOrReason() throws Stop {
        assertThatThrownBy(() -> parse(host("")))
                .hasMessageContaining("hosts[0].pins are required with pinned_fetch");
        assertThat(parse(host("    reason: read by the Pin classes\n")).hosts()).hasSize(1);
        assertThatThrownBy(
                        () ->
                                parse(
                                        "hosts:\n  - host: example.org\n    kind: image\n"
                                                + "    mechanism: porelo-image\n"))
                .hasMessageContaining("hosts[0].pins are required with porelo-image");
    }

    // Prevents a registry that names a second source it does not have.
    @Test
    void refusesARegistryWithAMechanismAndPinsWithoutAFetch() {
        assertThatThrownBy(
                        () ->
                                parse(
                                        "hosts:\n  - host: example.org\n    kind: registry\n"
                                                + "    mechanism: pinned_fetch\n    reason: x\n"))
                .hasMessageContaining("hosts[0].mechanism must be none for a registry");
        assertThatThrownBy(
                        () ->
                                parse(
                                        "hosts:\n  - host: example.org\n    kind: api\n"
                                                + "    mechanism: pinned_retry\n    pins:\n"
                                                + "      - {file: a}\n"))
                .hasMessageContaining("hosts[0].pins belong to pinned_fetch or porelo-image");
    }

    // Prevents a host named twice with a second, contradicting entry.
    @Test
    void refusesTheSameHostKindAndMechanismTwice() {
        final String one =
                "  - host: example.org\n    kind: api\n    mechanism: none\n    reason: x\n";

        assertThatThrownBy(() -> parse("hosts:\n" + one + one))
                .hasMessage(
                        "downloads.yml: hosts[1].host names example.org twice as kind api with"
                                + " mechanism none");
    }

    // Prevents a host that is fetched two ways from being unnameable.
    @Test
    void takesTheSameHostAndKindWithAnotherMechanism() throws Stop {
        final String none =
                "  - host: example.org\n    kind: file\n    mechanism: none\n    reason: x\n";
        final String fetch =
                "  - host: example.org\n    kind: file\n    mechanism: pinned_fetch\n"
                        + "    reason: y\n";

        assertThat(parse("hosts:\n" + none + fetch).hosts()).hasSize(2);
    }

    // Prevents a path that reaches outside the repository or hides in a form.
    @Test
    void refusesAPathThatIsAbsoluteLeavesOrIsNotPlain() {
        for (final String path :
                List.of("/etc/passwd", "../x", "a/../../x", "a//b", "./a", "a\\\\b")) {
            assertThatThrownBy(() -> parse(host("    pins:\n      - {file: '" + path + "'}\n")))
                    .as(path)
                    .isInstanceOf(Stop.class)
                    .hasMessageContaining("downloads.yml: hosts[0].pins[0].file");
        }
        assertThatThrownBy(() -> parse("hosts: []\ncheck: ['../x']\n"))
                .hasMessageContaining(
                        "downloads.yml: check[0] is ../x, which leaves the repository");
    }

    // Prevents a pin of no form, or of two forms at once.
    @Test
    void refusesAPinOfNoForm() {
        assertThatThrownBy(() -> parse(host("    pins:\n      - {file: a, key: b, url: c}\n")))
                .hasMessageContaining("hosts[0].pins[0] has the keys")
                .hasMessageContaining("{file, key}");
        assertThatThrownBy(() -> parse(host("    pins:\n      - {key: b}\n")))
                .hasMessageContaining("hosts[0].pins[0] has the keys");
    }

    // Prevents an address that is not https and a digest that is not a sha256 from being pinned.
    @Test
    void refusesALiteralPinWithoutHttpsOrAProperDigest() {
        assertThatThrownBy(
                        () ->
                                parse(
                                        host(
                                                "    pins:\n      - {url: 'http://example.org/f', sha256: '"
                                                        + DIGEST
                                                        + "'}\n")))
                .hasMessageContaining("hosts[0].pins[0] is no pin");
        assertThatThrownBy(
                        () ->
                                parse(
                                        host(
                                                "    pins:\n      - {url: 'https://example.org/f', sha256: '"
                                                        + DIGEST.toUpperCase()
                                                        + "'}\n")))
                .hasMessageContaining("hosts[0].pins[0] is no pin");
    }

    // Prevents a file that is the key of two exemptions or a YAML that is none.
    @Test
    void refusesDuplicateKeysAndNonYaml() {
        assertThatThrownBy(() -> parse("hosts: []\nhosts: []\n"))
                .hasMessageContaining("is no YAML");
        assertThatThrownBy(() -> parse("- a\n")).hasMessageContaining("must be a mapping");
        assertThatThrownBy(
                        () ->
                                parse(
                                        "hosts: []\nexempt:\n  - {file: a, reason: x}\n"
                                                + "  - {file: a, reason: y}\n"))
                .hasMessageContaining("exempt[1].file names a twice");
    }

    // Prevents a pin in a mapping from being read as anything but url and sha256.
    @Test
    void readsAMappingAtADottedKeyAndAnImageAtAnother() throws Stop, IOException {
        write(
                "tools.yml",
                "tools:\n  shfmt:\n    url: https://example.org/shfmt_v1\n    sha256: "
                        + DIGEST
                        + "\nbase: "
                        + IMAGE
                        + "\n");

        final Downloads.Pins pins =
                resolve(
                        "      - {file: tools.yml, key: tools.shfmt}\n      - {file: tools.yml, key: base}\n");

        assertThat(pins.files()).hasSize(1);
        assertThat(pins.files().getFirst().name()).isEqualTo("shfmt_v1");
        assertThat(pins.files().getFirst().sha256()).isEqualTo(DIGEST);
        assertThat(pins.images()).extracting(Downloads.Image::reference).containsExactly(IMAGE);
    }

    // Prevents a pin whose key was renamed from being skipped quietly.
    @Test
    void refusesAKeyTheFileNoLongerHolds() throws IOException {
        write("tools.yml", "tools:\n  other: 1\n");

        assertThatThrownBy(() -> resolve("      - {file: tools.yml, key: tools.shfmt}\n"))
                .isInstanceOf(Stop.class)
                .hasMessageContaining("tools.yml")
                .hasMessageContaining("no longer holds the key tools.shfmt");
    }

    // Prevents an image pinned by a tag alone, which can move.
    @Test
    void refusesAnImageByATagAlone() throws IOException {
        write("tools.yml", "base: ubuntu:26.04\n");

        assertThatThrownBy(() -> resolve("      - {file: tools.yml, key: base}\n"))
                .hasMessageContaining("ubuntu:26.04 without @sha256:");
    }

    // Prevents a pin file with a line that is no pin from passing as one.
    @Test
    void readsALineOfUrlAndDigestAndRefusesAnythingElse() throws Stop, IOException {
        write("pin.txt", "# the tool\n\nhttps://example.org/tool.tgz " + DIGEST + "\n");

        final Downloads.Pins pins = resolve("      - {file: pin.txt}\n");

        assertThat(pins.files()).extracting(PinnedMirror.Pin::name).containsExactly("tool.tgz");
        write("pin.txt", "https://example.org/tool.tgz\n");
        assertThatThrownBy(() -> resolve("      - {file: pin.txt}\n"))
                .hasMessageContaining("pin.txt must hold exactly one pin, and holds 0");
    }

    // Prevents a Containerfile's base image among comments from being missed, and a stage from
    // counting as a second pin.
    @Test
    void readsOneFromLineAmongCommentsAndIgnoresAStageOfTheSameFile() throws Stop, IOException {
        write(
                "Containerfile",
                "# base\nFROM --platform=linux/amd64 "
                        + IMAGE
                        + " AS build\nRUN true\nFROM build\nFROM scratch\n");

        final Downloads.Pins pins = resolve("      - {file: Containerfile}\n");

        assertThat(pins.images()).extracting(Downloads.Image::reference).containsExactly(IMAGE);
    }

    // Prevents a file with two pins from being guessed at: both are named.
    @Test
    void refusesMoreThanOnePinInAFileNamingThem() throws IOException {
        write(
                "Containerfile",
                "FROM "
                        + IMAGE
                        + "\nFROM other@sha256:"
                        + OTHER
                        + "\nhttps://example.org/a.tgz "
                        + DIGEST
                        + "\n");

        assertThatThrownBy(() -> resolve("      - {file: Containerfile}\n"))
                .hasMessageContaining("must hold exactly one pin, and holds 3")
                .hasMessageContaining("line 1: " + IMAGE)
                .hasMessageContaining("line 2: other@sha256:" + OTHER)
                .hasMessageContaining("line 3: https://example.org/a.tgz");
    }

    // Prevents a FROM by a tag from passing as a pin.
    @Test
    void refusesAFromLineWithoutADigest() throws IOException {
        write("Containerfile", "FROM ubuntu:26.04\n");

        assertThatThrownBy(() -> resolve("      - {file: Containerfile}\n"))
                .hasMessageContaining("ubuntu:26.04 without @sha256:");
    }

    // Prevents the wrapper's escaped address from being read with its backslash.
    @Test
    void readsPropertiesAndUnescapesTheAddress() throws Stop, IOException {
        write(
                ".mvn/wrapper/maven-wrapper.properties",
                "distributionUrl=https\\://repo.example.org/maven/apache-maven-3.9.15-bin.zip\n"
                        + "distributionSha256Sum="
                        + DIGEST
                        + "\n");

        final Downloads.Pins pins =
                resolve(
                        "      - {file: .mvn/wrapper/maven-wrapper.properties, url: distributionUrl,"
                                + " sha256: distributionSha256Sum}\n");

        assertThat(pins.files().getFirst().source().toString())
                .isEqualTo("https://repo.example.org/maven/apache-maven-3.9.15-bin.zip");
        assertThat(pins.files().getFirst().sha256()).isEqualTo(DIGEST);
    }

    // Prevents pins a pom builds from its properties from being written a second time, where an
    // update moves one and not the other.
    @Test
    void readsAFileAndAnImageFromAPomsProperties() throws Stop, IOException {
        write(
                "check/pom.xml",
                "<project><artifactId>a</artifactId><version>1</version><properties><n.v>1.2</n.v><n.d>"
                        + DIGEST
                        + "</n.d><i>docker.io/library/ubuntu:26.04</i><i.digest>sha256:"
                        + DIGEST
                        + "</i.digest><nested>${n.v}</nested></properties></project>");

        final Downloads.Pins pins =
                resolve(
                        "      - {pom: check/pom.xml, url:"
                                + " \"https://example.org/v${n.v}/n-${n.v}.tgz\", sha256: n.d}\n"
                                + "      - {pom: check/pom.xml, image: \"${i}@${i.digest}\"}\n");

        assertThat(pins.files().getFirst().source().toString())
                .isEqualTo("https://example.org/v1.2/n-1.2.tgz");
        assertThat(pins.files().getFirst().sha256()).isEqualTo(DIGEST);
        assertThat(pins.images().getFirst().reference())
                .isEqualTo("docker.io/library/ubuntu:26.04@sha256:" + DIGEST);
    }

    // Prevents a property that is gone, or a template that is none, from naming another download.
    @Test
    void refusesAPomTemplateThatDoesNotResolve() throws IOException {
        write(
                "pom.xml",
                "<project><artifactId>a</artifactId><version>1</version><properties><v>1</v><nested>${v}</nested><d>"
                        + DIGEST
                        + "</d></properties></project>");

        for (final String pin :
                List.of(
                        "url: \"https://example.org/${gone}.tgz\", sha256: d",
                        "url: \"https://example.org/${v}.tgz\", sha256: gone",
                        "url: \"https://example.org/${nested}.tgz\", sha256: d",
                        "url: \"https://example.org/${v.tgz\", sha256: d",
                        "url: \"https://example.org/fixed.tgz\", sha256: d",
                        "image: \"docker.io/library/a:${v}\"")) {
            assertThatThrownBy(() -> resolve("      - {pom: pom.xml, " + pin + "}\n"))
                    .as(pin)
                    .isInstanceOf(Stop.class)
                    .hasMessageMatching(
                            "(?s).*(declares no gone|becomes|names no|without @sha256:).*");
        }
    }

    // Prevents a property that was renamed from being skipped quietly.
    @Test
    void refusesAPropertyTheFileNoLongerHolds() throws IOException {
        write("g.properties", "distributionUrl=https\\://example.org/g.zip\n");

        assertThatThrownBy(
                        () ->
                                resolve(
                                        "      - {file: g.properties, url: distributionUrl, sha256: nope}\n"))
                .hasMessageContaining("g.properties no longer holds the property nope");
    }

    // Prevents a link from carrying a pin's file out of the repository.
    @Test
    void refusesAFileThatLeadsOutOfTheRepository() throws IOException {
        final Path outside = Files.createTempDirectory("outside-");
        try {
            Files.writeString(
                    outside.resolve("pin.txt"), "https://example.org/a.tgz " + DIGEST + "\n");
            Files.createSymbolicLink(dir.resolve("pin.txt"), outside.resolve("pin.txt"));

            assertThatThrownBy(() -> resolve("      - {file: pin.txt}\n"))
                    .hasMessageContaining("pin.txt leads out of the repository");
        } finally {
            Files.deleteIfExists(outside.resolve("pin.txt"));
            Files.deleteIfExists(outside);
        }
    }

    // Prevents a pin of a file that is gone from reading as nothing to copy.
    @Test
    void refusesAFileThatIsGone() {
        assertThatThrownBy(() -> resolve("      - {file: gone.txt}\n"))
                .hasMessageContaining("gone.txt does not exist");
    }

    // Prevents a definition's artifacts without a digest from being copied and a pin that moved
    // from being missed: the filtered definition is what is read.
    @Test
    void readsEveryArtifactWithADigestOfTheFilteredDefinitionOfEachModule()
            throws Stop, IOException {
        for (final String module : List.of("one", "two")) {
            write(
                    module + "/pom.xml",
                    AgentRepository.pom(
                            "porelo-agent-" + module,
                            "1.0.0-SNAPSHOT",
                            "1.0.0",
                            java.util.Map.of(
                                    "porelo.release.definition",
                                    "src/main/resources/agent/" + module + ".yaml")));
            write(
                    module + "/target/classes/agent/" + module + ".yaml",
                    "install:\n  version: 1.0.0\n  artifacts:\n"
                            + "    - url: https://example.org/"
                            + module
                            + "-1.0.0\n      sha256: "
                            + DIGEST
                            + "\n    - url: https://example.org/"
                            + module
                            + "-nodigest\n");
        }

        final Downloads.Pins pins =
                resolve("      - {definition: one}\n      - {definition: two}\n");

        assertThat(pins.files())
                .extracting(PinnedMirror.Pin::name)
                .containsExactly("one-1.0.0", "two-1.0.0");
    }

    // Prevents a module without the pom property from being unreadable: its definition is named.
    @Test
    void readsANamedDefinitionOfAModuleWithoutThePomProperty() throws Stop, IOException {
        write("mod/pom.xml", "<project><artifactId>m</artifactId></project>");
        write(
                "mod/target/classes/d.yaml",
                "install:\n  version: 1\n  artifacts:\n    - url: https://example.org/m-1\n      sha256: "
                        + DIGEST
                        + "\n");

        final Downloads.Pins pins =
                resolve("      - {definition: mod, file: target/classes/d.yaml}\n");

        assertThat(pins.files()).extracting(PinnedMirror.Pin::name).containsExactly("m-1");
    }

    // Prevents the root module from being refused as a path, and a named file from leaving the
    // module.
    @Test
    void takesTheRootModuleAndHoldsTheNamedFileToThePathRules() throws Stop, IOException {
        write(
                "target/classes/d.yaml",
                "install:\n  artifacts:\n    - url: https://example.org/r-1\n      sha256: "
                        + DIGEST
                        + "\n");

        assertThat(resolve("      - {definition: ., file: target/classes/d.yaml}\n").files())
                .extracting(PinnedMirror.Pin::name)
                .containsExactly("r-1");
        assertThatThrownBy(
                        () -> parse(host("    pins:\n      - {definition: ., file: ../d.yaml}\n")))
                .hasMessageContaining(
                        "hosts[0].pins[0].file is ../d.yaml, which leaves the repository");
        assertThatThrownBy(() -> parse(host("    pins:\n      - {definition: ../x}\n")))
                .hasMessageContaining("hosts[0].pins[0].definition");
    }

    // Prevents every pin path with a folder from being refused on Windows, whose paths are
    // written with backslashes.
    @Test
    void takesAPathWithAFolderWhereTheSystemWritesPathsWithBackslashes() throws Stop {
        assertThat(
                        Downloads.plain(
                                "tool/pins/flutter-linux",
                                windowsPath("tool", "pins", "flutter-linux"),
                                "downloads.yml",
                                "f"))
                .isEqualTo("tool/pins/flutter-linux");
        assertThatThrownBy(
                        () ->
                                Downloads.plain(
                                        "tool//pins",
                                        windowsPath("tool", "pins"),
                                        "downloads.yml",
                                        "f"))
                .hasMessageContaining("is tool//pins, not a plain path");
    }

    /** A relative path as Windows makes it: its parts as given, written with backslashes. */
    private static Path windowsPath(String... parts) {
        final Path[] self = new Path[1];
        self[0] =
                (Path)
                        java.lang.reflect.Proxy.newProxyInstance(
                                Path.class.getClassLoader(),
                                new Class<?>[] {Path.class},
                                (proxy, method, args) ->
                                        switch (method.getName()) {
                                            case "isAbsolute" -> false;
                                            case "normalize" -> self[0];
                                            case "iterator" ->
                                                    java.util.Arrays.stream(parts)
                                                            .map(DownloadsTest::windowsPath)
                                                            .iterator();
                                            case "toString" -> String.join("\\", parts);
                                            case "equals" -> proxy == args[0];
                                            case "hashCode" -> System.identityHashCode(proxy);
                                            default ->
                                                    throw new UnsupportedOperationException(
                                                            method.getName());
                                        });
        return self[0];
    }

    // Prevents a definition that was not built from reading as one with nothing to copy.
    @Test
    void cannotAnswerForADefinitionThatIsNotBuilt() throws IOException {
        write(
                "one/pom.xml",
                AgentRepository.pom(
                        "porelo-agent-one",
                        "1.0.0-SNAPSHOT",
                        "1.0.0",
                        java.util.Map.of(
                                "porelo.release.definition", "src/main/resources/agent/one.yaml")));

        assertThatThrownBy(() -> resolve("      - {definition: one}\n"))
                .isInstanceOfSatisfying(
                        Stop.class, stop -> assertThat(stop.code()).isEqualTo(Stop.UNANSWERED))
                .hasMessageContaining("build first");
    }

    // Prevents a definition read by the pom's property from following a link or a path with
    // dot-dot segments out of the repository.
    @Test
    void refusesAFilteredDefinitionThatLeadsOutOfTheRepository() throws IOException {
        final Path outside = Files.createTempDirectory("outside-");
        try {
            Files.writeString(
                    outside.resolve("x.yaml"),
                    "install:\n  artifacts:\n    - url: https://example.org/o-1\n      sha256: "
                            + DIGEST
                            + "\n");
            write(
                    "linked/pom.xml",
                    AgentRepository.pom(
                            "porelo-agent-linked",
                            "1.0.0-SNAPSHOT",
                            "1.0.0",
                            java.util.Map.of(
                                    "porelo.release.definition",
                                    "src/main/resources/agent/x.yaml")));
            Files.createDirectories(dir.resolve("linked/target/classes/agent"));
            Files.createSymbolicLink(
                    dir.resolve("linked/target/classes/agent/x.yaml"), outside.resolve("x.yaml"));
            write(
                    "dotted/pom.xml",
                    AgentRepository.pom(
                            "porelo-agent-dotted",
                            "1.0.0-SNAPSHOT",
                            "1.0.0",
                            java.util.Map.of(
                                    "porelo.release.definition",
                                    "src/main/resources/../../../../"
                                            + outside.getFileName()
                                            + "/x.yaml")));

            assertThatThrownBy(() -> resolve("      - {definition: linked}\n"))
                    .isInstanceOfSatisfying(
                            Stop.class, stop -> assertThat(stop.code()).isEqualTo(Stop.REFUSED))
                    .hasMessageContaining("leads out of the repository");
            assertThatThrownBy(() -> resolve("      - {definition: dotted}\n"))
                    .isInstanceOf(Stop.class);
        } finally {
            Files.deleteIfExists(outside.resolve("x.yaml"));
            Files.deleteIfExists(outside);
        }
    }

    // Prevents a path with a NUL character from ending the run with a stack trace instead of a
    // refusal.
    @Test
    void refusesAPathWithANulCharacterAsAFaultOfTheFile() {
        assertThatThrownBy(
                        () ->
                                parse(
                                        host("    pins:\n      - {file: a.txt}\n")
                                                + "check: [\"a\\u0000b\"]\n"))
                .isInstanceOfSatisfying(
                        Stop.class, stop -> assertThat(stop.code()).isEqualTo(Stop.REFUSED));
    }

    // Prevents a literal pin from being lost in the resolution.
    @Test
    void resolvesALiteralPin() throws Stop {
        final Downloads.Pins pins =
                resolve("      - {url: 'https://example.org/k.asc', sha256: '" + DIGEST + "'}\n");

        assertThat(pins.files().getFirst().target())
                .isEqualTo("porelo-files/pinned/" + DIGEST + "/k.asc");
    }

    // Prevents this repository's own file from drifting from the form or from where its pins live.
    @Tag("documents")
    @Test
    void readsThisRepositorysOwnFile() throws Stop {
        final Path root = Path.of("..");

        final Downloads downloads = Downloads.read(root);
        final Downloads.Pins pins = downloads.resolve(root);

        assertThat(downloads.hosts()).isNotEmpty();
        assertThat(pins.files())
                .extracting(PinnedMirror.Pin::name)
                .contains("apache-maven-3.9.15-bin.zip", "public");
        assertThat(pins.images())
                .as("the machine images are the pom's, which collect adds, not this file's")
                .isEmpty();
    }
}
