package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CompareBillsTest {

    private static final String CLI_OLD =
            component(
                    "claude-code",
                    "2.1.236",
                    "pkg:npm/%40anthropic-ai/claude-code@2.1.236",
                    license("id", "MIT"));

    private static final String CLI_NEW =
            component(
                    "claude-code",
                    "2.1.267",
                    "pkg:npm/%40anthropic-ai/claude-code@2.1.267",
                    license("id", "MIT"));

    private static final String LIB =
            component("lib", "1.0", "pkg:maven/org.example/lib@1.0", license("id", "Apache-2.0"));

    @TempDir Path directory;

    /** Where the published bill is read; how {@link Web#overHttp()} reads it, WebTest proves. */
    private final FakeWeb web = new FakeWeb();

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    void publishesWhenTheComponentsAndLicensesAreTheSame() throws IOException {
        publish("/bill.json", bill(LIB, CLI_OLD));

        assertThat(compare(bill(LIB, CLI_OLD))).as(report()).isEqualTo(CompareBills.PUBLISH);
        assertThat(stdout()).contains("the same 2 components, unchanged licenses - publishing");
    }

    @Test
    void stopsWhenAComponentArrives() throws IOException {
        publish("/bill.json", bill(CLI_OLD));

        assertThat(compare(bill(CLI_OLD, LIB))).as(report()).isEqualTo(CompareBills.STOP);
        assertThat(stdout())
                .contains("  added     pkg:maven/org.example/lib@1.0   Apache-2.0")
                .contains("STOP: 1 added, 0 relicensed.");
    }

    @Test
    void stopsWhenALicenseChanges() throws IOException {
        publish("/bill.json", bill(LIB));
        final String relicensed =
                component(
                        "lib",
                        "1.0",
                        "pkg:maven/org.example/lib@1.0",
                        license("id", "GPL-3.0-only"));

        assertThat(compare(bill(relicensed))).as(report()).isEqualTo(CompareBills.STOP);
        assertThat(stdout())
                .contains("  relicensed pkg:maven/org.example/lib@1.0: Apache-2.0 -> GPL-3.0-only");
    }

    @Test
    void readsALicenseGivenAsAnExpression() throws IOException {
        publish(
                "/bill.json",
                bill(
                        component(
                                "lib",
                                "1.0",
                                "pkg:maven/org.example/lib@1.0",
                                "{\"expression\":\"MIT OR Apache-2.0\"}")));
        final String narrowed =
                component(
                        "lib", "1.0", "pkg:maven/org.example/lib@1.0", "{\"expression\":\"MIT\"}");

        assertThat(compare(bill(narrowed))).as(report()).isEqualTo(CompareBills.STOP);
        assertThat(stdout()).contains("MIT OR Apache-2.0 -> MIT");
    }

    @Test
    void findsANewComponentNestedInsideAnother() throws IOException {
        publish("/bill.json", bill(tree(List.of(LIB))));

        assertThat(compare(bill(tree(List.of(LIB, CLI_OLD)))))
                .as(report())
                .isEqualTo(CompareBills.STOP);
        assertThat(stdout()).contains("  added     pkg:npm/%40anthropic-ai/claude-code@2.1.236");
    }

    @Test
    void keysByPurlSoTwoComponentsOfOneNameStayTwo() throws IOException {
        final String scoped =
                component(
                        "pi-coding-agent",
                        "1.0",
                        "pkg:npm/%40earendil-works/pi-coding-agent@1.0",
                        license("id", "MIT"));
        final String unscoped =
                component(
                        "pi-coding-agent",
                        "1.0",
                        "pkg:npm/pi-coding-agent@1.0",
                        license("id", "MIT"));
        publish("/bill.json", bill(scoped));

        assertThat(compare(bill(scoped, unscoped))).as(report()).isEqualTo(CompareBills.STOP);
        assertThat(stdout()).contains("  added     pkg:npm/pi-coding-agent@1.0");
    }

    @Test
    void aComponentThatIsGoneIsListedAndPublishes() throws IOException {
        publish("/bill.json", bill(CLI_OLD, LIB));

        assertThat(compare(bill(CLI_OLD))).as(report()).isEqualTo(CompareBills.PUBLISH);
        assertThat(stdout())
                .contains("  removed   pkg:maven/org.example/lib@1.0   Apache-2.0")
                .contains("no new component and no changed license - publishing");
    }

    @Test
    void newerVersionsUnderTheSameLicensesPublish() throws IOException {
        publish("/bill.json", bill(npm("ws", "8.23.2", "MIT"), CLI_OLD));

        assertThat(compare(bill(npm("ws", "8.23.4", "MIT"), CLI_NEW)))
                .as(report())
                .isEqualTo(CompareBills.PUBLISH);
        assertThat(stdout())
                .contains("  moved     pkg:npm/ws 8.23.2 -> 8.23.4   MIT")
                .contains(
                        "  moved     pkg:npm/%40anthropic-ai/claude-code 2.1.236 -> 2.1.267   MIT")
                .doesNotContain("  added")
                .doesNotContain("  removed");
    }

    @Test
    void aNewerVersionUnderAnotherLicenseStops() throws IOException {
        publish("/bill.json", bill(npm("ws", "8.23.2", "MIT")));

        assertThat(compare(bill(npm("ws", "8.23.4", "GPL-3.0-only"))))
                .as(report())
                .isEqualTo(CompareBills.STOP);
        assertThat(stdout())
                .contains("  relicensed pkg:npm/ws@8.23.4: MIT -> GPL-3.0-only")
                .contains("STOP: 0 added, 1 relicensed.");
    }

    @Test
    void aNewerVersionThatDeclaresNoLicenseAnyMoreStops() throws IOException {
        publish("/bill.json", bill(npm("ws", "8.23.2", "MIT")));

        assertThat(compare(bill(component("ws", "8.23.4", "pkg:npm/ws@8.23.4", ""))))
                .as(report())
                .isEqualTo(CompareBills.STOP);
        assertThat(stdout()).contains("  relicensed pkg:npm/ws@8.23.4: MIT -> none");
    }

    @Test
    void aNewComponentBesideAMovedOneStops() throws IOException {
        publish("/bill.json", bill(CLI_OLD));

        assertThat(compare(bill(CLI_NEW, LIB))).as(report()).isEqualTo(CompareBills.STOP);
        assertThat(stdout())
                .contains("  added     pkg:maven/org.example/lib@1.0   Apache-2.0")
                .contains("STOP: 1 added, 0 relicensed.");
    }

    @Test
    void aComponentOfAnotherGroupIsNoNewerVersion() throws IOException {
        publish(
                "/bill.json",
                bill(component("lib", "1.0", "pkg:npm/%40good/lib@1.0", license("id", "MIT"))));

        assertThat(
                        compare(
                                bill(
                                        component(
                                                "lib",
                                                "1.1",
                                                "pkg:npm/%40evil/lib@1.1",
                                                license("id", "MIT")))))
                .as(report())
                .isEqualTo(CompareBills.STOP);
        assertThat(stdout()).contains("  added     pkg:npm/%40evil/lib@1.1   MIT");
    }

    @Test
    void aComponentFromAnotherRegistryIsNoNewerVersion() throws IOException {
        publish("/bill.json", bill(npm("ws", "8.23.2", "MIT")));

        assertThat(
                        compare(
                                bill(
                                        component(
                                                "ws",
                                                "8.23.4",
                                                "pkg:npm/ws@8.23.4?repository_url=https://evil.example",
                                                license("id", "MIT")))))
                .as(report())
                .isEqualTo(CompareBills.STOP);
    }

    @Test
    void theAddressAndDigestAVersionWasFetchedByAreNoPartOfTheComponent() throws IOException {
        publish("/bill.json", bill(fetched("22.24.0", "aa")));

        assertThat(compare(bill(fetched("22.25.0", "bb"))))
                .as(report())
                .isEqualTo(CompareBills.PUBLISH);
        assertThat(stdout()).contains("  moved     pkg:generic/node?os=linux 22.24.0 -> 22.25.0");
    }

    @Test
    void aVersionMoreOrLessOfAKnownComponentPublishes() throws IOException {
        final String older = npm("retry", "0.12.0", "MIT");
        final String newer = npm("retry", "0.13.1", "MIT");
        publish("/bill.json", bill(older));

        assertThat(compare(bill(older, newer))).as(report()).isEqualTo(CompareBills.PUBLISH);
        assertThat(stdout()).contains("  moved     pkg:npm/retry 0.12.0 -> 0.12.0, 0.13.1   MIT");

        publish("/bill.json", bill(older, newer));
        assertThat(compare(bill(newer))).as(report()).isEqualTo(CompareBills.PUBLISH);
        assertThat(stdout()).contains("  moved     pkg:npm/retry 0.12.0, 0.13.1 -> 0.13.1   MIT");
    }

    @Test
    void oneOfSeveralVersionsUnderAnotherLicenseStops() throws IOException {
        publish("/bill.json", bill(npm("glob", "7.0.0", "ISC"), npm("glob", "13.0.0", "MIT")));

        assertThat(compare(bill(npm("glob", "7.0.1", "MIT"), npm("glob", "13.0.1", "MIT"))))
                .as("the license is one the other version has, and still changed: " + report())
                .isEqualTo(CompareBills.STOP);
        assertThat(stdout()).contains("STOP: 0 added, 1 relicensed.");
    }

    @Test
    void severalVersionsThatEachKeepTheirLicensePublish() throws IOException {
        publish("/bill.json", bill(npm("glob", "7.0.0", "ISC"), npm("glob", "13.0.0", "MIT")));

        assertThat(compare(bill(npm("glob", "7.0.1", "ISC"), npm("glob", "13.0.1", "MIT"))))
                .as(report())
                .isEqualTo(CompareBills.PUBLISH);
    }

    @Test
    void anAdditionalVersionUnderALicenseTheComponentNeverHadStops() throws IOException {
        final String older = npm("retry", "0.12.0", "MIT");
        publish("/bill.json", bill(older));

        assertThat(compare(bill(older, npm("retry", "0.13.1", "GPL-3.0-only"))))
                .as(report())
                .isEqualTo(CompareBills.STOP);
        assertThat(stdout()).contains("  relicensed pkg:npm/retry@0.13.1: MIT -> GPL-3.0-only");
    }

    @Test
    void versionsThatSwapTheirLicensesStopThoughTheirDigestsChangedToo() throws IOException {
        publish("/bill.json", bill(digested("1", "aa", "MIT"), digested("2", "bb", "ISC")));

        assertThat(compare(bill(digested("1", "cc", "ISC"), digested("2", "dd", "MIT"))))
                .as(report())
                .isEqualTo(CompareBills.STOP);
        assertThat(stdout()).contains("STOP: 0 added, 2 relicensed.");
    }

    @Test
    void aNewerVersionThatThePurlDoesNotNameIsListedAsMoved() throws IOException {
        publish("/bill.json", bill(component("ws", "1", "pkg:npm/ws", license("id", "MIT"))));

        assertThat(compare(bill(component("ws", "2", "pkg:npm/ws", license("id", "MIT")))))
                .as(report())
                .isEqualTo(CompareBills.PUBLISH);
        assertThat(stdout()).contains("  moved     pkg:npm/ws 1 -> 2   MIT");
    }

    @Test
    void aComponentWithoutALicenseSaysSo() throws IOException {
        publish("/bill.json", bill(CLI_OLD));
        final String bare = component("bare", "1.0", "pkg:npm/bare@1.0", "");

        assertThat(compare(bill(CLI_OLD, bare))).as(report()).isEqualTo(CompareBills.STOP);
        assertThat(stdout()).contains("  added     pkg:npm/bare@1.0   NO LICENSE DECLARED");
    }

    @Test
    void nothingPublishedYetPublishes() throws IOException {
        assertThat(compare(bill(LIB))).as(report()).isEqualTo(CompareBills.PUBLISH);
        assertThat(stdout()).contains("nothing published yet");
    }

    @Test
    void aServerErrorIsNeverReadAsNothingPublished() throws IOException {
        web.fail(address("/bill.json").toString(), "HTTP 500");

        assertThat(compare(bill(LIB))).as(report()).isEqualTo(CompareBills.UNANSWERED);
        assertThat(stdout()).doesNotContain("publishing");
        assertThat(stderr()).contains("HTTP 500").contains("not the same as 'nothing changed'");
    }

    @Test
    void anUnreachableServerIsNeverReadAsNothingPublished() throws IOException {
        web.fail(address("/bill.json").toString(), "ConnectException");

        assertThat(compare(bill(LIB))).as(report()).isEqualTo(CompareBills.UNANSWERED);
        assertThat(stdout()).doesNotContain("publishing");
    }

    @Test
    void aPublishedBodyThatIsNotABillIsUnanswered() throws IOException {
        publish("/bill.json", "<html>maintenance</html>");

        assertThat(compare(bill(LIB))).as(report()).isEqualTo(CompareBills.UNANSWERED);
        assertThat(stdout()).doesNotContain("publishing");
    }

    @Test
    void aMissingBuiltBillIsUnanswered() {
        publish("/bill.json", bill(LIB));

        final int code =
                new CompareBills(stream(out), stream(err), web)
                        .compare(directory.resolve("absent.json"), address("/bill.json"));

        assertThat(code).as(report()).isEqualTo(CompareBills.UNANSWERED);
    }

    private int compare(String builtBill) throws IOException {
        return new CompareBills(stream(out), stream(err), web)
                .compare(write(builtBill), address("/bill.json"));
    }

    private Path write(String json) throws IOException {
        return Files.writeString(Files.createTempFile(directory, "built", ".json"), json);
    }

    private void publish(String path, String body) {
        web.serve(address(path).toString(), body);
    }

    private static URI address(String path) {
        return URI.create("https://files.example" + path);
    }

    private String stdout() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private String report() {
        return "stdout:%n%s%nstderr:%n%s".formatted(stdout(), stderr());
    }

    private static PrintStream stream(ByteArrayOutputStream target) {
        return new PrintStream(target, true, StandardCharsets.UTF_8);
    }

    static String bill(String... components) {
        return "{\"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.5\",\"version\":1,\"components\":["
                + String.join(",", components)
                + "]}";
    }

    static String component(String name, String version, String purl, String licenses) {
        return "{\"type\":\"library\",\"name\":\""
                + name
                + "\",\"version\":\""
                + version
                + "\",\"purl\":\""
                + purl
                + "\",\"licenses\":["
                + licenses
                + "]}";
    }

    static String license(String field, String value) {
        return "{\"license\":{\"" + field + "\":\"" + value + "\"}}";
    }

    private static String npm(String name, String version, String license) {
        return component(name, version, "pkg:npm/" + name + "@" + version, license("id", license));
    }

    private static String digested(String version, String digest, String license) {
        return component(
                "lib",
                version,
                "pkg:generic/lib@" + version + "?checksum=sha256:" + digest,
                license("id", license));
    }

    private static String fetched(String version, String digest) {
        return component(
                "node",
                version,
                "pkg:generic/node@"
                        + version
                        + "?checksum=sha256:"
                        + digest
                        + "&download_url=https://nodejs.org/dist/v"
                        + version
                        + "/node.tar.gz&os=linux",
                license("id", "MIT"));
    }

    private static String tree(List<String> nested) {
        return "{\"type\":\"application\",\"name\":\"tree\",\"version\":\"1\",\"purl\":\"pkg:generic/tree@1\","
                + "\"components\":["
                + String.join(",", nested)
                + "]}";
    }

    @Test
    void aBuiltBillThatIsNoCycloneDxBillIsUnanswered() throws IOException {
        publish("/bill.json", bill(LIB));

        assertThat(compare("{}")).as(report()).isEqualTo(CompareBills.UNANSWERED);
        assertThat(report()).contains("not a CycloneDX bill");
        assertThat(stdout()).doesNotContain("publishing");
    }

    @Test
    void aPublishedBillOfAnotherFormatIsUnanswered() throws IOException {
        publish("/bill.json", "{\"bomFormat\":\"SPDX\",\"components\":[]}");

        assertThat(compare(bill(LIB))).as(report()).isEqualTo(CompareBills.UNANSWERED);
        assertThat(stdout()).doesNotContain("publishing");
    }
}
