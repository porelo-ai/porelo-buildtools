package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tests for {@link NoticeBill}. */
class NoticeBillTest {

    @TempDir Path dir;

    @Test
    void readsAComponentsClassifierFromItsPurl() throws Exception {
        final Path bill =
                Files.writeString(
                        dir.resolve("bom.json"),
                        """
                        {"bomFormat": "CycloneDX", "components": [
                          {"group": "io.netty", "name": "epoll", "version": "4.1",
                           "purl": "pkg:maven/io.netty/epoll@4.1?classifier=linux-x86_64&type=jar",
                           "licenses": [{"license": {"id": "Apache-2.0"}}],
                           "hashes": [{"alg": "SHA-256", "content": "aa"}]},
                          {"group": "io.netty", "name": "epoll", "version": "4.1",
                           "purl": "pkg:maven/io.netty/epoll@4.1?classifier=linux-aarch_64&type=jar",
                           "licenses": [{"license": {"id": "Apache-2.0"}}],
                           "hashes": [{"alg": "SHA-256", "content": "bb"}]}
                        ]}
                        """);

        assertThat(NoticeBill.licenses(bill).keySet())
                .as("two classifiers of one artifact are two components, not one named twice")
                .containsExactlyInAnyOrder(
                        "io.netty:epoll:4.1:linux-x86_64", "io.netty:epoll:4.1:linux-aarch_64");
    }

    @Test
    void refusesABillThatNamesOneComponentTwiceDifferently() throws Exception {
        final Path bill =
                Files.writeString(
                        dir.resolve("bom.json"),
                        """
                        {"bomFormat": "CycloneDX", "components": [
                          {"group": "g", "name": "a", "version": "1",
                           "licenses": [{"license": {"id": "MIT"}}]},
                          {"group": "g", "name": "a", "version": "1",
                           "licenses": [{"license": {"id": "EPL-2.0"}}]}
                        ]}
                        """);

        assertThatThrownBy(() -> NoticeBill.licenses(bill))
                .as("which entry speaks for the jar would be chance")
                .isInstanceOf(Stop.class)
                .hasMessageContaining("g:a:1");
    }

    @Test
    void readsALicenseNamedByUrlAloneAsUnread() throws Exception {
        final Path bill =
                Files.writeString(
                        dir.resolve("bom.json"),
                        """
                        {"bomFormat": "CycloneDX", "components": [
                          {"group": "g", "name": "a", "version": "1",
                           "licenses": [{"license": {"url": "https://example.org/l"}}]}
                        ]}
                        """);

        assertThat(NoticeBill.licenses(bill).get("g:a:1").unread())
                .as("an entry with only a url is kept as one the bill does not tell")
                .hasSize(1);
    }

    @Test
    void readsTheBouncyCastleLicenceByItsNameAndUrlAsMit() throws Exception {
        final Path bill =
                Files.writeString(
                        dir.resolve("bom.json"),
                        """
                        {"bomFormat": "CycloneDX", "components": [
                          {"group": "org.bouncycastle", "name": "bcprov-jdk18on", "version": "1.85",
                           "licenses": [{"license": {"name": "Bouncy Castle Licence",
                                                     "url": "https://www.bouncycastle.org/licence.html"}}]},
                          {"group": "g", "name": "other-url", "version": "1",
                           "licenses": [{"license": {"name": "Bouncy Castle Licence",
                                                     "url": "https://example.org/licence.html"}}]},
                          {"group": "g", "name": "no-url", "version": "1",
                           "licenses": [{"license": {"name": "Bouncy Castle Licence"}}]}
                        ]}
                        """);

        final var read = NoticeBill.licenses(bill);
        assertThat(read.get("org.bouncycastle:bcprov-jdk18on:1.85").licenses())
                .as("Bouncy Castle's licence is MIT with its own copyright line")
                .containsExactly("MIT");
        assertThat(read.get("g:other-url:1").licenses())
                .as("the name alone, with another URL or none, stays a name no text is pinned for")
                .containsExactly("Bouncy Castle Licence");
        assertThat(read.get("g:no-url:1").licenses()).containsExactly("Bouncy Castle Licence");
    }

    @Test
    void readsExpressionOperatorsInAnyCaseAndKeepsExceptionsApart() throws Exception {
        final Path bill =
                Files.writeString(
                        dir.resolve("bom.json"),
                        """
                        {"bomFormat": "CycloneDX", "components": [
                          {"group": "g", "name": "a", "version": "1",
                           "licenses": [{"expression": "MIT or GPL-2.0-only with Classpath-exception-2.0"}]}
                        ]}
                        """);

        assertThat(NoticeBill.licenses(bill).get("g:a:1"))
                .as("lower-case operators are operators; the word after WITH is an exception")
                .isEqualTo(
                        new NoticeBill.Component(
                                List.of("MIT", "GPL-2.0-only"),
                                List.of("Classpath-exception-2.0"),
                                List.of(),
                                null));
    }

    @Test
    void readsTheLicensesFromACycloneDxBillWithIdsNamesAndExpressions() throws Exception {
        final Path bill =
                Files.writeString(
                        dir.resolve("bom.json"),
                        """
                        {"bomFormat": "CycloneDX", "components": [
                          {"group": "g", "name": "a", "version": "1",
                           "licenses": [{"license": {"id": "EPL-2.0"}},
                                        {"license": {"id": "LGPL-2.1-only"}}]},
                          {"group": "g", "name": "b", "version": "2",
                           "licenses": [{"expression": "(MIT OR Apache-2.0) AND GPL-2.0-only WITH Classpath-exception-2.0"}],
                           "hashes": [{"alg": "SHA-1", "content": "aa"}, {"alg": "SHA-256", "content": "ABCD"}]},
                          {"group": "g", "name": "c", "version": "3",
                           "licenses": [{"license": {"name": "Custom"}}],
                           "components": [{"group": "g", "name": "d", "version": "4"}]}
                        ]}
                        """);

        assertThat(NoticeBill.licenses(bill))
                .as("every way a bill names a license, nested components included")
                .isEqualTo(
                        Map.of(
                                "g:a:1", component(null, "EPL-2.0", "LGPL-2.1-only"),
                                "g:b:2",
                                        new NoticeBill.Component(
                                                List.of("MIT", "Apache-2.0", "GPL-2.0-only"),
                                                List.of("Classpath-exception-2.0"),
                                                List.of(),
                                                "abcd"),
                                "g:c:3", component(null, "Custom"),
                                "g:d:4", component(null)));
    }

    @Test
    void refusesAFileThatIsNoCycloneDxBill() throws Exception {
        final Path bill = Files.writeString(dir.resolve("bom.json"), "{\"components\": []}");

        assertThatThrownBy(() -> NoticeBill.licenses(bill))
                .as("another JSON file would name no license and refuse every jar for nothing")
                .isInstanceOf(Stop.class)
                .hasMessageContaining("no CycloneDX bill");
    }

    private static NoticeBill.Component component(@Nullable String sha256, String... licenses) {
        return new NoticeBill.Component(List.of(licenses), sha256);
    }
}
