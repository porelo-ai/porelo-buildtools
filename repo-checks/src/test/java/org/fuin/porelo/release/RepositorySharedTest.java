package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("documents")
class RepositorySharedTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private static final Path PINNED = CheckShared.FETCH.resolve("pinned.sh");

    @Test
    @Tag("documents")
    void thisRepositorysOwnRulesCarryTheirTrueHash() {
        assertThat(check(Path.of("../AGENTS.md"))).as(stderr()).isEqualTo(0);
    }

    @Test
    @Tag("documents")
    void theSharedFolderHoldsExactlyTheFilesChecked() throws IOException {
        final Path folder = Path.of("..").resolve(CheckShared.FETCH);
        try (java.util.stream.Stream<Path> held = Files.walk(folder)) {
            assertThat(
                            held.filter(Files::isRegularFile)
                                    .map(
                                            path ->
                                                    folder.relativize(path)
                                                            .toString()
                                                            .replace('\\', '/')))
                    .containsExactlyInAnyOrderElementsOf(CheckShared.FETCH_FILES);
        }
    }

    @Test
    @Tag("documents")
    void thisRepositorysOwnPinnedShellIsTheOneTheReleaseCarries() throws IOException {
        assertThat(sharedPinned())
                .as("the release carries the pinned.sh porelo-buildtools' own action runs")
                .isEqualTo(Files.readString(Path.of("..").resolve(PINNED), StandardCharsets.UTF_8));
        assertThat(check(List.of(Path.of("../AGENTS.md")), Path.of("..")))
                .as("this repository's rules and pinned.sh, from its root: " + stderr())
                .isEqualTo(0);
        assertThat(stdout())
                .as("pinned.sh checked from the root")
                .contains("is the shared .github/actions/porelo-fetch/pinned.sh");
    }

    @Test
    @Tag("documents")
    void thisRepositorysOwnEditorconfigIsTheSharedOne() {
        assertThat(check(Path.of("../.editorconfig"))).as(stderr()).isEqualTo(0);
    }

    @Test
    @Tag("documents")
    void thisRepositorysOwnSkillsAreTheSharedOnes() {
        assertThat(check(List.of(Path.of("../AGENTS.md")), Path.of("..")))
                .as(stderr())
                .isEqualTo(0);
        assertThat(stdout())
                .as("every shared skill the rules name, checked whole")
                .contains("OK    Shared Skill porelo-code in")
                .contains("OK    Shared Skill porelo-review in");
    }

    private int check(Path file) {
        return check(List.of(file), Path.of(".."));
    }

    private int check(List<Path> files, Path root) {
        return new CheckShared(
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8))
                .check(files, root);
    }

    private static String sharedPinned() {
        return sharedFetch("pinned.sh");
    }

    private static String sharedFetch(String shared) {
        try (InputStream in =
                CheckShared.class.getResourceAsStream(CheckShared.SHARED_FETCH + shared)) {
            return new String(
                    java.util.Objects.requireNonNull(in, shared + " on the class path")
                            .readAllBytes(),
                    StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private String stdout() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
