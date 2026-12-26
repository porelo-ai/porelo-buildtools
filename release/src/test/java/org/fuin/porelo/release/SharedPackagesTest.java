package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Harm: the job holds a token that writes to its repository, so a copy that is missing or was
 * changed on its own must not pass as the reviewed one.
 */
class SharedPackagesTest {

    private static final Path WORKFLOW = Path.of(".github", "workflows", "packages.yml");

    private static final Path SCRIPT = Path.of(".github", "scripts", "package-list.sh");

    @TempDir private Path root;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    void acceptsCopiesThatAreTheMaster() throws IOException {
        list();
        copies();

        assertThat(check()).as(text(err)).isEqualTo(0);
        assertThat(text(out))
                .as("both copies were compared")
                .contains("OK    " + root.resolve(WORKFLOW))
                .contains("OK    " + root.resolve(SCRIPT));
    }

    @Test
    void refusesAListWithoutItsCopies() throws IOException {
        list();

        assertThat(check()).as("a list nothing moves").isEqualTo(Stop.REFUSED);
        assertThat(text(err))
                .contains(root.resolve(WORKFLOW) + ": missing")
                .contains(root.resolve(SCRIPT) + ": missing");
    }

    @Test
    void refusesACopyWithOneChangedByteNamingBothDigests() throws IOException {
        list();
        copies();
        final byte[] bytes = Files.readAllBytes(root.resolve(WORKFLOW));
        bytes[bytes.length / 2] ^= 1;
        Files.write(root.resolve(WORKFLOW), bytes);

        assertThat(check()).as("one changed byte").isEqualTo(Stop.REFUSED);
        assertThat(text(err))
                .containsPattern(
                        java.util.regex.Pattern.quote(root.resolve(WORKFLOW).toString())
                                + ": differs .* shared sha256 [0-9a-f]{64}, got [0-9a-f]{64}")
                .doesNotContain(root.resolve(SCRIPT) + ":");
    }

    // Prevents the check from going red in every repository before its own copy has followed.
    @Test
    void takesTheWorkflowOfTheStateBeforeAndRefusesItWithOneByteChanged() throws IOException {
        list();
        copies();
        final Path before = Path.of("src/test/resources/shared-before/packages.txt");
        Files.copy(
                before, root.resolve(WORKFLOW), java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        assertThat(check()).as(text(err)).isEqualTo(0);
        assertThat(text(out))
                .contains("OLD   " + root.resolve(WORKFLOW))
                .contains("still to be copied")
                .contains("OK    " + root.resolve(SCRIPT));

        Files.writeString(root.resolve(WORKFLOW), Files.readString(before) + "#");
        assertThat(check()).as("one byte more").isEqualTo(Stop.REFUSED);
    }

    @Test
    void refusesOneCopyWithoutTheOtherWhereNoListIsLeft() throws IOException {
        copies();
        Files.delete(root.resolve(SCRIPT));

        assertThat(check()).as("a workflow whose script is gone").isEqualTo(Stop.REFUSED);
        assertThat(text(err)).contains(root.resolve(SCRIPT) + ": missing");
    }

    @Test
    void refusesALinkToATrueCopy() throws IOException {
        list();
        copies();
        final Path elsewhere = root.resolve("elsewhere.sh");
        Files.move(root.resolve(SCRIPT), elsewhere);
        Files.createSymbolicLink(root.resolve(SCRIPT), elsewhere);

        assertThat(check()).as("a link in place of the copy").isEqualTo(Stop.REFUSED);
        assertThat(text(err)).contains(root.resolve(SCRIPT) + ": a link");
    }

    @Test
    void asksARepositoryWithoutAListForNothing() throws IOException {
        editorconfig();

        assertThat(check()).as(text(err)).isEqualTo(0);
        assertThat(text(out)).doesNotContain("package");
    }

    private void list() throws IOException {
        editorconfig();
        Files.createDirectories(root.resolve("packages"));
        Files.writeString(root.resolve("packages/ubuntu-26.04.list"), "jq=1.8.1-4ubuntu2\n");
    }

    /** What the call names, as every repository's daily check does. */
    private void editorconfig() throws IOException {
        Files.copy(
                Path.of("..", ".editorconfig"),
                root.resolve(".editorconfig"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private void copies() throws IOException {
        // The files a repository copies, never what the tool says they are.
        final Path shared = Path.of("..", ".github", "shared", "packages");
        Files.createDirectories(root.resolve(WORKFLOW).getParent());
        Files.createDirectories(root.resolve(SCRIPT).getParent());
        Files.copy(shared.resolve("workflows/packages.yml"), root.resolve(WORKFLOW));
        Files.copy(shared.resolve("scripts/package-list.sh"), root.resolve(SCRIPT));
    }

    private int check() {
        return new CheckShared(
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8))
                .check(List.of(root.resolve(".editorconfig")), root);
    }

    private static String text(ByteArrayOutputStream stream) {
        return stream.toString(StandardCharsets.UTF_8);
    }
}
