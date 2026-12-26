package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link CheckLinkage}'s reading of {@code readelf}, on output taken from {@code
 * porelo}'s binaries and shortened.
 */
class CheckLinkageTest {

    private static final String DYNAMIC =
            """
            Dynamic section at offset 0x3a1e588 contains 27 entries:
              Tag        Type                         Name/Value
             0x0000000000000001 (NEEDED)             Shared library: [libz.so.1]
             0x0000000000000001 (NEEDED)             Shared library: [libc.so.6]
            Version needs section '.gnu.version_r' contains 2 entries:
              000000: Version: 1  File: libz.so.1  Cnt: 1
              0x0010:   Name: ZLIB_1.2.2  Flags: none  Version: 14
              0x0020: Version: 1  File: libc.so.6  Cnt: 4
              0x0030:   Name: GLIBC_2.3.4  Flags: none  Version: 9
              0x0040:   Name: GLIBC_2.34  Flags: none  Version: 4
              0x0050:   Name: GLIBC_2.2.5  Flags: none  Version: 2
            """;

    private static final String STATIC =
            """

            There is no dynamic section in this file.

            No version information found in this file.
            """;

    private static final Map<String, CheckLinkage.Declared> DECLARED =
            Map.of(
                    "libc.so.6", new CheckLinkage.Declared("GLIBC", "2.34"),
                    "libz.so.1", new CheckLinkage.Declared("ZLIB", "1.2.2"));

    @Test
    void acceptsABinaryThatNeedsNoMoreThanIsDeclared() {
        assertThat(CheckLinkage.problems("porelo", DYNAMIC, DECLARED)).isEmpty();
    }

    @Test
    void refusesASymbolVersionAboveTheDeclaredFloor() {
        // The case a newer build host or a new dependency brings: installable, then not startable.
        assertThat(
                        CheckLinkage.problems(
                                "porelo",
                                DYNAMIC,
                                Map.of(
                                        "libc.so.6", new CheckLinkage.Declared("GLIBC", "2.33"),
                                        "libz.so.1", new CheckLinkage.Declared("ZLIB", "1.2.2"))))
                .containsExactly("porelo needs GLIBC_2.34, and the packages promise only 2.33");
    }

    @Test
    void refusesALibraryNoPackageDeclares() {
        assertThat(
                        CheckLinkage.problems(
                                "porelo",
                                DYNAMIC
                                        + " 0x0000000000000001 (NEEDED)             Shared library:"
                                        + " [libstdc++.so.6]\n",
                                DECLARED))
                .containsExactly("porelo needs libstdc++.so.6, and no package declares it");
    }

    /** Prevents every arm64 binary from being refused for the loader glibc's own package holds. */
    @Test
    void takesArm64sLoaderAsDeclaredWithTheCLibraryAlone() {
        final String arm64 =
                DYNAMIC
                        + " 0x0000000000000001 (NEEDED)             Shared library:"
                        + " [ld-linux-aarch64.so.1]\n";
        assertThat(CheckLinkage.problems("porelo", arm64, DECLARED)).isEmpty();
        assertThat(
                        CheckLinkage.problems(
                                "porelo",
                                arm64,
                                Map.of("libz.so.1", new CheckLinkage.Declared("ZLIB", "1.2.2"))))
                .contains("porelo needs ld-linux-aarch64.so.1, and no package declares it");
    }

    @Test
    void withDeclaredOnlyALibraryNobodyDeclaresIsLeftToThePackageButTheFloorStillHolds() {
        // A package that derives its dependencies from the binary - the interface's, which links
        // GTK and twenty more - holds only its C library's floor and ceiling here; naming each
        // library by hand would undo the derivation.
        final String withGtk =
                DYNAMIC
                        + " 0x0000000000000001 (NEEDED)             Shared library:"
                        + " [libgtk-3.so.0]\n";

        assertThat(CheckLinkage.problems("porelo_frontend", withGtk, DECLARED, true)).isEmpty();
        assertThat(
                        CheckLinkage.problems(
                                "porelo_frontend",
                                withGtk,
                                Map.of("libc.so.6", new CheckLinkage.Declared("GLIBC", "2.33")),
                                true))
                .containsExactly(
                        "porelo_frontend needs GLIBC_2.34, and the packages promise only 2.33");
    }

    @Test
    void readsDeclaredOnlyFromTheCommandLine() throws Exception {
        final java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
        final int usage =
                RepositoryChecks.checkLinkage(
                        java.util.List.of("--declared-only", "--declare", "libc.so.6=GLIBC:2.34"),
                        new java.io.PrintStream(new java.io.ByteArrayOutputStream()),
                        new java.io.PrintStream(err));

        assertThat(usage).as("no binary named: the usage, which names the option").isNotZero();
        assertThat(err.toString()).contains("--declared-only");
    }

    @Test
    void takesAStaticBinaryAsNeedingNothing() {
        // The hooks are linked statically against musl: nothing to declare, and nothing that can go
        // missing.
        assertThat(CheckLinkage.problems("porelo-hook-nft", STATIC, DECLARED)).isEmpty();
    }

    @Test
    void takesAStaticPieBinaryAsNeedingNothing() {
        // What porelo's hooks really are: a dynamic section for the relocations, and no library in
        // it.
        assertThat(
                        CheckLinkage.problems(
                                "porelo-hook-nft",
                                """

                                Dynamic section at offset 0x50fe50 contains 20 entries:
                                  Tag        Type                         Name/Value
                                 0x000000000000000c (INIT)               0x8e20
                                 0x0000000000000004 (HASH)               0x190
                                """,
                                DECLARED))
                .isEmpty();
    }

    @Test
    void refusesOutputThatSaysNeitherStaticNorWhatItNeeds() {
        // A readelf that failed quietly must not read as a binary that needs nothing.
        assertThat(CheckLinkage.problems("porelo", "", DECLARED)).hasSize(1);
    }

    @Test
    void refusesAFloorAboveTheOldestSystemSupported() {
        // Debian 13 has glibc 2.41: a floor above it is a decision to drop it, not a side effect of
        // a build host.
        assertThat(
                        CheckLinkage.ceilings(
                                Map.of("libc.so.6", new CheckLinkage.Declared("GLIBC", "2.42")),
                                Map.of("GLIBC", "2.41")))
                .containsExactly(
                        "the packages promise GLIBC 2.42, above 2.41, the oldest system supported");
        assertThat(CheckLinkage.ceilings(DECLARED, Map.of("GLIBC", "2.41"))).isEmpty();
    }

    @Test
    void readsTheArgumentsADeclarationIsMadeOf() {
        assertThat(CheckLinkage.declared("libc.so.6=GLIBC:2.34"))
                .isEqualTo(Map.entry("libc.so.6", new CheckLinkage.Declared("GLIBC", "2.34")));
        assertThat(CheckLinkage.declared("libc.so.6")).isNull();
    }

    /** The native image's baseline message, in the order printed by the image. */
    private static final String CPU_BASELINE =
            "required by the image: [CX8, CMOV, FXSR, MMX, SSE, SSE2]";

    /** The extra requirements printed by an image built for x86-64-v2. */
    private static final String CPU_V2 =
            "required by the image: [CX8, CMOV, FXSR, MMX, SSE, SSE2, SSE3, SSSE3, SSE4_1, SSE4_2,"
                    + " POPCNT]";

    /** Prevents a supported image from being refused by the CPU gate. */
    @Test
    void acceptsTheExactCpuBaseline() {
        assertThat(
                        CheckLinkage.cpuProblems(
                                "agent", CPU_BASELINE, CheckLinkage.BASELINES.get("x86-64")))
                .as("the image needs only the declared baseline")
                .isEmpty();
    }

    /** Prevents a v2 image from passing on a CPU without its five extra features. */
    @Test
    void refusesEveryFeatureAboveTheCpuBaseline() {
        assertThat(CheckLinkage.cpuProblems("agent", CPU_V2, CheckLinkage.BASELINES.get("x86-64")))
                .as("each extra feature must be named once with its binary")
                .containsExactly(
                        "agent requires SSE3, so a CPU without it cannot start it",
                        "agent requires SSSE3, so a CPU without it cannot start it",
                        "agent requires SSE4_1, so a CPU without it cannot start it",
                        "agent requires SSE4_2, so a CPU without it cannot start it",
                        "agent requires POPCNT, so a CPU without it cannot start it");
    }

    /** Prevents an arm64 image from passing that a processor of the first armv8-a cannot start. */
    @Test
    void holdsAnArm64ImageToFpAndAsimd() {
        final java.util.Set<String> baseline = CheckLinkage.BASELINES.get("armv8-a");
        assertThat(
                        CheckLinkage.cpuProblems(
                                "agent", "required by the image: [FP, ASIMD]", baseline))
                .isEmpty();
        assertThat(
                        CheckLinkage.cpuProblems(
                                "agent", "required by the image: [FP, ASIMD, LSE]", baseline))
                .containsExactly("agent requires LSE, so a CPU without it cannot start it");
    }

    /** Prevents a failed reading from being treated as an image with no CPU requirements. */
    @Test
    void refusesAMissingCpuMessage() {
        for (final String binary : List.of("plain text", "required by the image: [SSE2")) {
            assertThat(
                            CheckLinkage.cpuProblems(
                                    "agent", binary, CheckLinkage.BASELINES.get("x86-64")))
                    .as("a complete requirement message must be read")
                    .singleElement()
                    .asString()
                    .contains("agent", "required by the image");
        }
    }

    /** Prevents padding in the printed list from becoming a fictitious feature. */
    @Test
    void acceptsTrailingCommasAndSpacesInTheCpuList() {
        for (final String ending : List.of(",]", " ]", ", ]")) {
            assertThat(
                            CheckLinkage.cpuProblems(
                                    "agent",
                                    CPU_BASELINE.replace("]", ending),
                                    CheckLinkage.BASELINES.get("x86-64")))
                    .as("commas and spaces separate features")
                    .isEmpty();
        }
    }

    /** Prevents a later message from hiding the first image's requirements. */
    @Test
    void usesOnlyTheFirstCpuMessage() {
        assertThat(
                        CheckLinkage.cpuProblems(
                                "agent",
                                CPU_V2 + CPU_BASELINE,
                                CheckLinkage.BASELINES.get("x86-64")))
                .as("the first message still requires all five extra features")
                .hasSize(5);
        assertThat(
                        CheckLinkage.cpuProblems(
                                "agent",
                                CPU_BASELINE + CPU_V2,
                                CheckLinkage.BASELINES.get("x86-64")))
                .as("a second message does not replace the first")
                .isEmpty();
    }

    /** Prevents chunk boundaries or EOF from hiding requirements in a large image. */
    @Test
    void readsCpuMessagesAcrossChunkBoundariesAndAtEndOfInput() throws IOException {
        for (int split = 0; split <= CPU_BASELINE.length(); split++) {
            final String binary =
                    "x".repeat(CheckLinkage.CPU_CHUNK_SIZE * 2 - split) + CPU_BASELINE;
            assertThat(CheckLinkage.cpuMessage(new StringReader(binary)))
                    .as(
                            "the message survives a chunk boundary at character %s and ends at EOF",
                            split)
                    .isEqualTo(CPU_BASELINE);
        }
    }

    /** Prevents truncated or absent messages from passing the chunked reader. */
    @Test
    void theCpuReaderRequiresAClosingBracket() throws IOException {
        for (final String binary :
                List.of(
                        "x".repeat(CheckLinkage.CPU_CHUNK_SIZE * 2),
                        "required by the image: [SSE2")) {
            assertThat(CheckLinkage.cpuMessage(new StringReader(binary)))
                    .as("no complete requirement message was found")
                    .isEmpty();
        }
    }

    /** Prevents the file reader from returning a later requirement message. */
    @Test
    void theCpuReaderStopsAtTheFirstMessage() throws IOException {
        assertThat(CheckLinkage.cpuMessage(new StringReader(CPU_V2 + CPU_BASELINE)))
                .as("the first complete message is the image's requirement")
                .isEqualTo(CPU_V2);
    }

    /** Prevents an unknown baseline from reading or approving any binary. */
    @Test
    void refusesAnUnknownMarchBeforeReadingAnything() {
        final CpuRun run = new CpuRun(Map.of("agent", CPU_BASELINE));
        assertThat(run.main("--march", "unknown", "agent"))
                .as("an unknown baseline is usage")
                .isEqualTo(2);
        assertThat(run.elfRead).as("invalid arguments read no ELF data").isEmpty();
        assertThat(run.cpuRead).as("invalid arguments read no CPU data").isEmpty();
        assertThat(run.err.toString()).as("usage names the option").contains("usage:", "--march");
    }

    /** Prevents the optional check from changing existing callers. */
    @Test
    void withoutMarchDoesNotReadCpuRequirements() {
        final CpuRun run = new CpuRun(Map.of("agent", CPU_V2.replace("POPCNT", "AVX2")));
        assertThat(run.main("agent")).as("legacy callers still pass").isZero();
        assertThat(run.cpuRead).as("the CPU reader is never called without the option").isEmpty();
    }

    /** Prevents static binaries from bypassing the CPU check. */
    @Test
    void checksEveryStaticBinaryAndNamesTheOneAboveTheBaseline() {
        final CpuRun run = new CpuRun(Map.of("baseline", CPU_BASELINE, "newer", CPU_V2));
        assertThat(run.main("--march", "x86-64", "baseline", "newer"))
                .as("one incompatible binary refuses the command")
                .isEqualTo(Stop.REFUSED);
        assertThat(run.elfRead)
                .as("both binaries receive the linkage check")
                .containsExactly(Path.of("baseline"), Path.of("newer"));
        assertThat(run.cpuRead)
                .as("both binaries receive the CPU check")
                .containsExactly(Path.of("baseline"), Path.of("newer"));
        assertThat(run.err.toString().lines().toList())
                .as("one problem per extra feature")
                .hasSize(5)
                .allSatisfy(
                        line ->
                                assertThat(line)
                                        .as("each refusal identifies the incompatible binary")
                                        .contains("newer requires"));
        assertThat(run.out.toString()).as("a refused run prints no OK").isEmpty();
    }

    /** Prevents a supported baseline from being accepted without reporting its check. */
    @Test
    void reportsTheCpuBaselineOnSuccess() {
        final CpuRun run = new CpuRun(Map.of("agent", CPU_BASELINE));
        assertThat(run.main("--march", "x86-64", "agent")).as(run.err.toString()).isZero();
        assertThat(run.out.toString())
                .as("the result confirms which CPU baseline was checked")
                .startsWith("OK")
                .contains("x86-64");
    }

    /** Prevents a missing message from being accepted by the command. */
    @Test
    void theCommandRefusesABinaryWithoutACpuMessage() {
        final CpuRun run = new CpuRun(Map.of("agent", "plain text"));
        assertThat(run.main("--march", "x86-64", "agent"))
                .as("missing evidence is a refusal")
                .isEqualTo(Stop.REFUSED);
        assertThat(run.err.toString())
                .as("the binary and failed reading are named")
                .contains("agent", "required by the image");
    }

    /** Prevents an unreadable image from being reported as a CPU incompatibility. */
    @Test
    void anUnreadableCpuImageIsUnanswered() {
        final CpuRun run = new CpuRun(Map.of());
        assertThat(run.main("--march", "x86-64", "missing"))
                .as("an I/O failure is exit 2")
                .isEqualTo(Stop.UNANSWERED);
        assertThat(run.err.toString())
                .as("the failed read identifies its binary and cause")
                .contains("could not read missing", "no such file");
    }

    /** Command fixture with independent ELF and CPU readers, neither opening a binary. */
    private static final class CpuRun {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final List<Path> elfRead = new ArrayList<>();
        final List<Path> cpuRead = new ArrayList<>();
        final Map<String, String> images;

        /** Supplies the image strings the CPU reader can read. */
        CpuRun(Map<String, String> images) {
            this.images = images;
        }

        /** Runs with a static ELF fixture so library declarations do not hide CPU failures. */
        int main(String... arguments) {
            final List<String> options =
                    new ArrayList<>(List.of("--declare", "libc.so.6=GLIBC:2.34"));
            options.addAll(List.of(arguments));
            return RepositoryChecks.checkLinkage(
                    options,
                    new PrintStream(out),
                    new PrintStream(err),
                    binary -> {
                        elfRead.add(binary);
                        return STATIC;
                    },
                    binary -> {
                        cpuRead.add(binary);
                        final String image = images.get(binary.toString());
                        if (image == null) {
                            throw new IOException("no such file");
                        }
                        return CheckLinkage.cpuMessage(new StringReader(image));
                    });
        }
    }

    /** What the command printed and which binaries it read. */
    private static final class Run {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final List<Path> read = new ArrayList<>();

        int main(Map<String, String> readelf, String... arguments) {
            return RepositoryChecks.checkLinkage(
                    List.of(arguments),
                    new PrintStream(out),
                    new PrintStream(err),
                    binary -> {
                        read.add(binary);
                        final String text = readelf.get(binary.toString());
                        if (text == null) {
                            throw new IOException("no such file");
                        }
                        return text;
                    });
        }
    }

    // Prevents the command from passing binaries it never read, or reading only the first.
    @Test
    void theCommandReadsEveryBinaryAndPassesWhenThePackagesCoverThem() {
        final Run run = new Run();

        final int code =
                run.main(
                        Map.of("bin/porelo", DYNAMIC, "bin/static", STATIC),
                        "--declare",
                        "libc.so.6=GLIBC:2.34",
                        "--declare",
                        "libz.so.1=ZLIB:1.2.2",
                        "--ceiling",
                        "GLIBC=2.34",
                        "bin/porelo",
                        "bin/static");

        assertThat(code).as(run.err.toString()).isZero();
        assertThat(run.read).containsExactly(Path.of("bin/porelo"), Path.of("bin/static"));
        assertThat(run.out.toString())
                .startsWith("OK    2 binary(ies) need no more than the packages declare:")
                .contains("libc.so.6 GLIBC 2.34");
    }

    // Prevents a binary that needs more than declared from passing because another one was fine.
    @Test
    void theCommandRefusesWhenOneBinaryNeedsMore() {
        final Run run = new Run();

        final int code =
                run.main(
                        Map.of("bin/static", STATIC, "bin/porelo", DYNAMIC),
                        "--declare",
                        "libc.so.6=GLIBC:2.33",
                        "--declare",
                        "libz.so.1=ZLIB:1.2.2",
                        "bin/static",
                        "bin/porelo");

        assertThat(code).isEqualTo(Stop.REFUSED);
        assertThat(run.err.toString())
                .contains("FAIL  porelo needs GLIBC_2.34, and the packages promise only 2.33");
        assertThat(run.out.toString()).isEmpty();
    }

    // Prevents a floor above the oldest system supported from passing the command.
    @Test
    void theCommandRefusesAFloorAboveItsCeiling() {
        final Run run = new Run();

        final int code =
                run.main(
                        Map.of("bin/porelo", DYNAMIC),
                        "--declare",
                        "libc.so.6=GLIBC:2.34",
                        "--declare",
                        "libz.so.1=ZLIB:1.2.2",
                        "--ceiling",
                        "GLIBC=2.31",
                        "bin/porelo");

        assertThat(code).isEqualTo(Stop.REFUSED);
        assertThat(run.err.toString()).contains("above 2.31, the oldest system supported");
    }

    // Prevents an unreadable binary from being taken as one that needs nothing.
    @Test
    void theCommandStopsUnansweredWhenABinaryCannotBeRead() {
        final Run run = new Run();

        final int code =
                run.main(
                        Map.of("bin/porelo", DYNAMIC),
                        "--declare",
                        "libc.so.6=GLIBC:2.34",
                        "bin/porelo",
                        "bin/missing");

        assertThat(code).isEqualTo(Stop.UNANSWERED);
        assertThat(run.err.toString()).contains("could not read bin/missing: no such file");
        assertThat(run.out.toString()).isEmpty();
    }

    // Prevents --declared-only from being dropped between the command line and the check.
    @Test
    void theCommandHandsDeclaredOnlyToTheCheck() {
        final Run strict = new Run();
        final Run lenient = new Run();
        final String[] declare = {"--declare", "libc.so.6=GLIBC:2.34", "bin/porelo"};

        assertThat(strict.main(Map.of("bin/porelo", DYNAMIC), declare)).isEqualTo(Stop.REFUSED);
        assertThat(strict.err.toString()).contains("needs libz.so.1, and no package declares it");
        assertThat(
                        lenient.main(
                                Map.of("bin/porelo", DYNAMIC),
                                "--declared-only",
                                "--declare",
                                "libc.so.6=GLIBC:2.34",
                                "bin/porelo"))
                .as(lenient.err.toString())
                .isZero();
    }

    // Prevents an unknown option from being taken for a binary.
    @Test
    void theCommandRefusesAnUnknownOptionBeforeReadingAnything() {
        final Run run = new Run();

        final int code =
                run.main(
                        Map.of("bin/porelo", DYNAMIC),
                        "--declare",
                        "libc.so.6=GLIBC:2.34",
                        "--floor",
                        "bin/porelo");

        assertThat(code).isNotZero();
        assertThat(run.read).isEmpty();
        assertThat(run.err.toString()).contains("check-linkage");
    }

    /** Prevents an image that names no feature from passing as one inside the baseline. */
    @Test
    void refusesAnEmptyCpuList() {
        assertThat(
                        CheckLinkage.cpuProblems(
                                "agent",
                                "required by the image: [ , ]",
                                CheckLinkage.BASELINES.get("x86-64")))
                .as("an empty list is no answer")
                .containsExactly(
                        "agent: the required by the image: [...] message names no CPU feature");
    }

    /** Prevents a marker without its closing bracket from pulling the whole image into memory. */
    @Test
    void stopsReadingAListLongerThanTheLimit() throws IOException {
        final String binary =
                "required by the image: [SSE2"
                        + ", SSE2".repeat(CheckLinkage.CPU_MESSAGE_LIMIT)
                        + "]";
        assertThat(CheckLinkage.cpuMessage(new StringReader(binary)))
                .as("a list past the limit is no message")
                .isEmpty();
    }

    /** Prevents a caller of the API from skipping the CPU half with a name it does not know. */
    @Test
    void theApiRefusesAnUnknownMarch() {
        final CheckLinkage linkage =
                new CheckLinkage(
                        new PrintStream(new ByteArrayOutputStream()),
                        new PrintStream(new ByteArrayOutputStream()),
                        binary -> "",
                        binary -> CPU_BASELINE);
        assertThatThrownBy(() -> linkage.check(List.of(), Map.of(), Map.of(), false, "unknown"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown");
    }

    /** Prevents the file reader from differing from the scanner on real bytes. */
    @Test
    void theImageReaderFindsTheMessageInAFile(@TempDir Path dir) throws IOException {
        final byte[] noise = new byte[CheckLinkage.CPU_CHUNK_SIZE * 2 - 7];
        for (int i = 0; i < noise.length; i++) {
            noise[i] = (byte) i;
        }
        final Path image = dir.resolve("agent");
        Files.write(image, noise);
        Files.writeString(
                image,
                CPU_BASELINE + "\u0000tail",
                java.nio.charset.StandardCharsets.ISO_8859_1,
                java.nio.file.StandardOpenOption.APPEND);
        assertThat(CheckLinkage.CpuReader.IMAGE.read(image))
                .as("the message across the chunk border, after every byte value")
                .isEqualTo(CPU_BASELINE);
    }
}
