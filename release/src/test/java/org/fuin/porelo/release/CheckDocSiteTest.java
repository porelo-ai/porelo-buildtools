package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CheckDocSiteTest {

    @TempDir Path root;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    void acceptsAChapterWhosePagesAreEachInTheNavigationOnce() throws IOException {
        write(
                "doc/index.md",
                "Read [the guide](guide.md#start) and [the code](https://example.org/x).\n");
        write("doc/guide.md", "## Start\n\nBack to [the start](index.md).\n");
        write("mkdocs.yml", "nav:\n  - Home: index.md\n  - Guide: guide.md\n");

        assertThat(check()).as(stderr()).isEqualTo(0);
        assertThat(stdout()).contains("2 page(s)");
    }

    @Test
    void refusesAPageMissingFromTheNavigation() throws IOException {
        write("doc/index.md", "Home.\n");
        write("doc/lost.md", "Nobody finds me.\n");
        write("mkdocs.yml", "nav:\n  - Home: index.md\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(stderr()).contains("lost.md").contains("0 time(s)");
    }

    @Test
    void refusesAPageInTheNavigationTwice() throws IOException {
        write("doc/index.md", "Home.\n");
        write("mkdocs.yml", "nav:\n  - Home: index.md\n  - Again: index.md\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(stderr()).contains("index.md").contains("2 time(s)");
    }

    @Test
    void refusesARelativeLinkOutOfTheChapterAndOneToNothing() throws IOException {
        write("doc/index.md", "See [the rules](../AGENTS.md) and [gone](missing.md).\n");
        write("AGENTS.md", "Rules.\n");
        write("mkdocs.yml", "nav:\n  - Home: index.md\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(stderr())
                .contains("index.md -> ../AGENTS.md")
                .contains("index.md -> missing.md");
    }

    @Test
    void readsNoLinkInCode() throws IOException {
        write("doc/index.md", "Cite as `[index](…)`, or:\n\n```\n[gone](missing.md)\n```\n");
        write("mkdocs.yml", "nav:\n  - Home: index.md\n");

        assertThat(check()).as(stderr()).isEqualTo(0);
    }

    @Test
    void refusesALinkToAnAnchorNoPageHas() throws IOException {
        write("doc/index.md", "See [a](guide.md#gone) and [b](#gone).\n");
        write("doc/guide.md", "## Start\n");
        write("mkdocs.yml", "nav:\n  - Home: index.md\n  - Guide: guide.md\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(stderr())
                .contains("index.md:1 -> guide.md#gone")
                .contains("index.md:1 -> #gone")
                .contains("no heading on guide.md has this anchor")
                .contains("no heading on index.md has this anchor");
    }

    @Test
    void namesTheLineOfTheLinkWithCodeBeforeItBlanked() throws IOException {
        write("doc/index.md", "# Home\n\n```\none\ntwo\n```\n\nSee `x` [b](#gone).\n");
        write("mkdocs.yml", "nav:\n  - Home: index.md\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(stderr()).contains("index.md:8 -> #gone");
    }

    @Test
    void acceptsAnchorsMadeTheWayMkDocsMakesThem() throws IOException {
        write(
                "doc/index.md",
                "# Home\n\n"
                        + "## `MAX_BYTES` fits\n\n"
                        + "## Setup\n\n"
                        + "## Setup\n\n"
                        + "## Why, really? See [the guide](guide.md) and *this*\n\n"
                        + "## Caf\u00e9 \u00dcberblick\n\n"
                        + "## Rules  -  and More\n\n"
                        + "Underlined\n----------\n\n"
                        + "## `_x_`\n\n"
                        + "## _word_ here\n\n"
                        + "## Title ##\n\n"
                        + "## a <b>c</b>\n\n"
                        + "<a id=\"named\"></a>\n\n"
                        + "[a](#max_bytes-fits) [b](#setup) [c](#setup_1)"
                        + " [d](#why-really-see-the-guide-and-this) [e](#cafe-uberblick)"
                        + " [f](#rules-and-more) [g](#underlined) [h](#named) [i](guide.md#start)"
                        + " [j](#home) [k](#_x_) [l](#word-here) [m](#title) [n](#a-c)\n");
        write("doc/guide.md", "## Start\n");
        write("mkdocs.yml", "nav:\n  - Home: index.md\n  - Guide: guide.md\n");

        assertThat(check()).as(stderr()).isEqualTo(0);
    }

    @Test
    void takesNoHeadingInAFencedBlockForAnAnchor() throws IOException {
        write("doc/index.md", "# Home\n\n```\n## Hidden\n```\n\n[a](#hidden)\n");
        write("mkdocs.yml", "nav:\n  - Home: index.md\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(stderr()).contains("index.md:7 -> #hidden");
    }

    @Test
    void takesNoHeadingInATildeFencedBlockForAnAnchor() throws IOException {
        write("doc/index.md", "# Home\n\n~~~\n## Hidden\n[b](#gone)\n~~~\n\n[a](#hidden)\n");
        write("mkdocs.yml", "nav:\n  - Home: index.md\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(stderr()).contains("index.md:8 -> #hidden").doesNotContain("#gone");
    }

    @Test
    void readsNoAnchorLinkInCode() throws IOException {
        write("doc/index.md", "# Home\n\nCite `[a](#gone)` here.\n");
        write("mkdocs.yml", "nav:\n  - Home: index.md\n");

        assertThat(check()).as(stderr()).isEqualTo(0);
    }

    @Test
    void refusesAChapterWithNoPage() throws IOException {
        Files.createDirectories(root.resolve("doc"));
        write("mkdocs.yml", "nav: []\n");

        assertThat(check()).isEqualTo(Stop.REFUSED);
        assertThat(stderr()).contains("no page");
    }

    @Test
    void cannotAnswerWithoutTheNavigation() throws IOException {
        write("doc/index.md", "Home.\n");

        assertThat(check()).isEqualTo(Stop.UNANSWERED);
        assertThat(stderr()).contains("mkdocs.yml");
    }

    private int check() {
        return new CheckDocSite(
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8))
                .check(root.resolve("doc"), root.resolve("mkdocs.yml"));
    }

    private void write(String name, String text) throws IOException {
        final Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private String stdout() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
