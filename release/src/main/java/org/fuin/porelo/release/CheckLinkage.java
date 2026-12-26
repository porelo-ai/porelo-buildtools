package org.fuin.porelo.release;

import java.io.IOException;
import java.io.PrintStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Whether native binaries need no more than their packages declare.
 *
 * <p>A native image is linked dynamically against the C library and zlib, and neither jdeb nor the
 * rpm plugin reads it to find out against what; {@code dpkg-shlibdeps} and {@code rpmbuild} would,
 * and neither runs in these builds. So the dependencies are written by hand, and this holds them to
 * the binaries: a library nobody declared, or a symbol version above the declared floor, is refused
 * before anything is packed. A ceiling on the floor keeps the packages installable on the oldest
 * system supported: raising past it is a decision, not a build host's side effect.
 *
 * <p>Each binary is read with {@code readelf -d -V -W} in the C locale. A statically linked one
 * needs no shared libraries. With a CPU baseline, its embedded image requirements are checked too.
 */
final class CheckLinkage {

    /**
     * What a package declares for one library.
     *
     * @param prefix The prefix of its symbol versions, such as {@code GLIBC}.
     * @param floor The highest symbol version the package promises.
     */
    record Declared(String prefix, String floor) {}

    /** Reads what a binary links against, as {@code readelf -d -V -W} prints it in the C locale. */
    @FunctionalInterface
    interface ElfReader {

        /** The real {@code readelf}. */
        ElfReader READELF = CheckLinkage::readelf;

        /**
         * Reads one binary.
         *
         * @param binary the binary
         * @return what {@code readelf -d -V -W} prints for it
         * @throws IOException when the binary is missing or the reading fails
         */
        String read(Path binary) throws IOException;
    }

    /** Reads the first CPU requirement message without keeping the whole image in memory. */
    @FunctionalInterface
    interface CpuReader {

        /** The chunked reader of the binary's embedded ASCII message. */
        CpuReader IMAGE = CheckLinkage::readCpu;

        /**
         * Reads one image's CPU requirement message.
         *
         * @param binary the image
         * @return the first message, or an empty string when no complete message exists
         * @throws IOException when the image cannot be read
         */
        String read(Path binary) throws IOException;
    }

    /** CPU features allowed by each supported native-image architecture name. */
    static final Map<String, Set<String>> BASELINES =
            Map.of(
                    "x86-64", Set.of("CMOV", "CX8", "FXSR", "MMX", "SSE", "SSE2"),
                    "armv8-a", Set.of("FP", "ASIMD"));

    /** The C library, whose package holds {@link #ARM64_LOADER} too. */
    private static final String LIBC = "libc.so.6";

    /** The loader an arm64 binary names among its libraries, where an x86-64 one does not. */
    private static final String ARM64_LOADER = "ld-linux-aarch64.so.1";

    /** Characters read at once while looking for the embedded ASCII message. */
    static final int CPU_CHUNK_SIZE = 8192;

    /** The longest requirement message read; a marker without its {@code ]} within it is none. */
    static final int CPU_MESSAGE_LIMIT = 4096;

    /** The literal prefix whose suffix must survive a read boundary. */
    private static final String CPU_MARKER = "required by the image: [";

    /** A complete embedded CPU requirement message. */
    private static final Pattern REQUIRED =
            Pattern.compile(Pattern.quote(CPU_MARKER) + "([^\\]]*)\\]");

    private static final Pattern NEEDED =
            Pattern.compile("\\(NEEDED\\)\\s+Shared library: \\[([^\\]]+)\\]");

    private static final Pattern VERSION =
            Pattern.compile("Name: ([A-Z]+)_([0-9]+(?:\\.[0-9]+)*)\\b");

    private static final Pattern DECLARATION =
            Pattern.compile("([^=\\s]+)=([A-Z]+):([0-9]+(?:\\.[0-9]+)*)");

    private static final String STATIC = "There is no dynamic section in this file.";

    private static final String DYNAMIC_SECTION = "Dynamic section at offset";

    private final PrintStream out;

    private final PrintStream err;

    private final ElfReader reader;

    private final CpuReader cpuReader;

    /**
     * Reads the binaries with the real {@code readelf}.
     *
     * @param out where the result goes
     * @param err where a refusal goes
     */
    CheckLinkage(PrintStream out, PrintStream err) {
        this(out, err, ElfReader.READELF);
    }

    /**
     * Reads the binaries with the reader given.
     *
     * @param out where the result goes
     * @param err where a refusal goes
     * @param reader what reads each binary
     */
    CheckLinkage(PrintStream out, PrintStream err, ElfReader reader) {
        this(out, err, reader, CpuReader.IMAGE);
    }

    /**
     * Reads linkage and CPU requirements with independent readers.
     *
     * @param out where the result goes
     * @param err where a refusal goes
     * @param reader what reads each binary's linkage
     * @param cpuReader what reads each binary's CPU requirements
     */
    CheckLinkage(PrintStream out, PrintStream err, ElfReader reader, CpuReader cpuReader) {
        this.out = out;
        this.err = err;
        this.reader = reader;
        this.cpuReader = cpuReader;
    }

    /**
     * Checks binaries against what their packages declare.
     *
     * @param binaries The binaries the packages carry.
     * @param declared What the packages declare, by library.
     * @param ceilings The highest floor allowed, by prefix.
     * @return 0 when the packages cover every binary, {@link Stop#REFUSED} otherwise, {@link
     *     Stop#UNANSWERED} when a binary cannot be read
     */
    int check(List<Path> binaries, Map<String, Declared> declared, Map<String, String> ceilings) {
        return check(binaries, declared, ceilings, false);
    }

    /**
     * Checks binaries against what their packages declare, every library or only the declared ones.
     *
     * @param binaries The binaries the packages carry.
     * @param declared What the packages declare, by library.
     * @param ceilings The highest floor allowed, by prefix.
     * @param declaredOnly Whether a library nobody declared is left to the package, which derives
     *     its dependencies from the binary, and only the declared ones are held to their floor.
     * @return 0 when the packages cover every binary, {@link Stop#REFUSED} otherwise, {@link
     *     Stop#UNANSWERED} when a binary cannot be read
     */
    int check(
            List<Path> binaries,
            Map<String, Declared> declared,
            Map<String, String> ceilings,
            boolean declaredOnly) {
        return check(binaries, declared, ceilings, declaredOnly, null);
    }

    /**
     * Checks every binary's linkage and, when declared, its CPU baseline.
     *
     * @param binaries the binaries the packages carry
     * @param declared what the packages declare, by library
     * @param ceilings the highest floor allowed, by prefix
     * @param declaredOnly whether undeclared libraries are left to the package
     * @param march a supported native-image architecture name, or null to skip CPU checks
     * @return 0 when all checks pass, 1 for a refusal, or 2 when a binary cannot be read
     */
    int check(
            List<Path> binaries,
            Map<String, Declared> declared,
            Map<String, String> ceilings,
            boolean declaredOnly,
            @Nullable String march) {
        final Set<String> baseline = march == null ? null : BASELINES.get(march);
        if (march != null && baseline == null) {
            // A name without a baseline would skip the CPU half and still report it as checked.
            throw new IllegalArgumentException("no CPU baseline for --march " + march);
        }
        final List<String> problems = new ArrayList<>(ceilings(declared, ceilings));
        for (final Path binary : binaries) {
            final String readelf;
            try {
                readelf = reader.read(binary);
                problems.addAll(
                        problems(binary.getFileName().toString(), readelf, declared, declaredOnly));
                if (baseline != null) {
                    problems.addAll(
                            cpuProblems(
                                    binary.getFileName().toString(),
                                    cpuReader.read(binary),
                                    baseline));
                }
            } catch (IOException ex) {
                err.println("could not read " + binary + ": " + ex.getMessage());
                return Stop.UNANSWERED;
            }
        }
        if (!problems.isEmpty()) {
            problems.forEach(problem -> err.println("FAIL  " + problem));
            return Stop.REFUSED;
        }
        out.println(
                "OK    "
                        + binaries.size()
                        + " binary(ies) need no more than the packages declare: "
                        + String.join(
                                ", ",
                                declared.entrySet().stream()
                                        .map(
                                                one ->
                                                        one.getKey()
                                                                + " "
                                                                + one.getValue().prefix()
                                                                + " "
                                                                + one.getValue().floor())
                                        .toList())
                        + (march == null ? "" : "; CPU baseline " + march));
        return 0;
    }

    /**
     * Returns every way one binary needs more than the packages declare.
     *
     * @param name The binary's name, for the message.
     * @param readelf Output of {@code readelf -d -V -W} in the C locale.
     * @param declared What the packages declare, by library.
     * @return Problems, empty when the packages cover the binary.
     */
    static List<String> problems(String name, String readelf, Map<String, Declared> declared) {
        return problems(name, readelf, declared, false);
    }

    /**
     * Returns every way one binary needs more than the packages declare, every library or only the
     * declared ones.
     *
     * @param name The binary's name, for the message.
     * @param readelf Output of {@code readelf -d -V -W} in the C locale.
     * @param declared What the packages declare, by library.
     * @param declaredOnly Whether a library nobody declared is left to the package.
     * @return Problems, empty when the packages cover the binary.
     */
    static List<String> problems(
            String name, String readelf, Map<String, Declared> declared, boolean declaredOnly) {
        if (readelf.contains(STATIC)) {
            return List.of();
        }
        final Set<String> needed = new LinkedHashSet<>();
        final Matcher library = NEEDED.matcher(readelf);
        while (library.find()) {
            needed.add(library.group(1));
        }
        if (needed.isEmpty()) {
            // A static-pie binary has a dynamic section for its relocations and no library in it.
            // Output with neither that section nor the word static is a readelf that failed, not a
            // binary that needs nothing.
            return readelf.contains(DYNAMIC_SECTION)
                    ? List.of()
                    : List.of(
                            name + ": readelf names no shared library and does not call it static");
        }
        final List<String> problems = new ArrayList<>();
        for (final String lib : needed) {
            final boolean covered =
                    declared.containsKey(lib)
                            || (ARM64_LOADER.equals(lib) && declared.containsKey(LIBC));
            if (!declaredOnly && !covered) {
                problems.add(name + " needs " + lib + ", and no package declares it");
            }
        }
        final Map<String, String> highest = new LinkedHashMap<>();
        final Matcher version = VERSION.matcher(readelf);
        while (version.find()) {
            highest.merge(version.group(1), version.group(2), (a, b) -> compare(a, b) >= 0 ? a : b);
        }
        for (final Declared promise : declared.values()) {
            final String max = highest.get(promise.prefix());
            if (max != null && compare(max, promise.floor()) > 0) {
                problems.add(
                        name
                                + " needs "
                                + promise.prefix()
                                + "_"
                                + max
                                + ", and the packages promise only "
                                + promise.floor());
            }
        }
        return problems;
    }

    /**
     * Returns every declared floor above its ceiling.
     *
     * @param declared What the packages declare, by library.
     * @param ceilings The highest floor allowed, by prefix: the oldest system supported.
     * @return Problems, empty when every floor is within its ceiling.
     */
    static List<String> ceilings(Map<String, Declared> declared, Map<String, String> ceilings) {
        final List<String> problems = new ArrayList<>();
        for (final Declared library : declared.values()) {
            final String ceiling = ceilings.get(library.prefix());
            if (ceiling != null && compare(library.floor(), ceiling) > 0) {
                problems.add(
                        "the packages promise "
                                + library.prefix()
                                + " "
                                + library.floor()
                                + ", above "
                                + ceiling
                                + ", the oldest system supported");
            }
        }
        return problems;
    }

    /**
     * Reads one declaration, {@code LIBRARY=PREFIX:FLOOR}.
     *
     * @param argument The argument.
     * @return The library and what is declared for it, or {@code null} when it is not one.
     */
    static Map.@Nullable Entry<String, Declared> declared(String argument) {
        final Matcher declaration = DECLARATION.matcher(argument);
        return declaration.matches()
                ? Map.entry(
                        declaration.group(1),
                        new Declared(declaration.group(2), declaration.group(3)))
                : null;
    }

    /**
     * Compares two dotted versions numerically, so 2.34 is above 2.4 and 2.3.4.
     *
     * @param a One version.
     * @param b The other.
     * @return Negative, zero or positive, as {@link Comparable}.
     */
    static int compare(String a, String b) {
        final String[] left = a.split("\\.");
        final String[] right = b.split("\\.");
        for (int i = 0; i < Math.max(left.length, right.length); i++) {
            final int l = i < left.length ? Integer.parseInt(left[i]) : 0;
            final int r = i < right.length ? Integer.parseInt(right[i]) : 0;
            if (l != r) {
                return Integer.compare(l, r);
            }
        }
        return 0;
    }

    /**
     * Lists each CPU feature above the baseline, refusing an unreadable requirement message.
     *
     * @param name the binary's name for diagnostics
     * @param binary the image bytes interpreted as Latin-1, or its extracted requirement message
     * @param baseline the allowed CPU features
     * @return one problem per extra feature, or one when the message is missing
     */
    static List<String> cpuProblems(String name, String binary, Set<String> baseline) {
        final Matcher required = REQUIRED.matcher(binary);
        if (!required.find()) {
            return List.of(name + ": no required by the image: [...] message found");
        }
        final Set<String> features = new LinkedHashSet<>();
        for (final String feature : required.group(1).split(",")) {
            if (!feature.strip().isEmpty()) {
                features.add(feature.strip());
            }
        }
        if (features.isEmpty()) {
            // An image built for any baseline names its features, so an empty list is no answer.
            return List.of(
                    name + ": the required by the image: [...] message names no CPU feature");
        }
        final List<String> problems = new ArrayList<>();
        for (final String feature : features) {
            if (!baseline.contains(feature)) {
                problems.add(
                        name + " requires " + feature + ", so a CPU without it cannot start it");
            }
        }
        return problems;
    }

    /**
     * Scans chunks, retaining only a possible marker suffix until the feature list begins.
     *
     * @param input the image bytes interpreted as Latin-1; the caller closes it
     * @return the first complete requirement message, or an empty string if none exists or its list
     *     does not end within {@link #CPU_MESSAGE_LIMIT} characters
     * @throws IOException when reading fails
     */
    static String cpuMessage(Reader input) throws IOException {
        final char[] chunk = new char[CPU_CHUNK_SIZE];
        final StringBuilder window = new StringBuilder();
        boolean found = false;
        int searched = 0;
        int count;
        while ((count = input.read(chunk)) != -1) {
            window.append(chunk, 0, count);
            if (!found) {
                final int start = window.indexOf(CPU_MARKER);
                if (start < 0) {
                    window.delete(0, Math.max(0, window.length() - CPU_MARKER.length() + 1));
                    continue;
                }
                window.delete(0, start);
                found = true;
            }
            final int end = window.indexOf("]", Math.max(CPU_MARKER.length(), searched));
            if (end >= 0) {
                return window.substring(0, end + 1);
            }
            if (window.length() > CPU_MESSAGE_LIMIT) {
                // No list is this long; reading on would pull the rest of the image into memory.
                return "";
            }
            searched = window.length();
        }
        return "";
    }

    /**
     * Opens the binary as Latin-1 so ASCII markers retain their byte positions.
     *
     * @param binary the image
     * @return its first complete CPU requirement message, or an empty string
     * @throws IOException when the binary cannot be read
     */
    private static String readCpu(Path binary) throws IOException {
        try (Reader input = Files.newBufferedReader(binary, StandardCharsets.ISO_8859_1)) {
            return cpuMessage(input);
        }
    }

    /**
     * Reads linkage in the C locale, its errors merged into the text the patterns read.
     *
     * @param binary the binary
     * @return its readelf output
     * @throws IOException when the binary or readelf cannot be read
     */
    private static String readelf(Path binary) throws IOException {
        if (!Files.isRegularFile(binary)) {
            throw new IOException("no such file");
        }
        final ProcessBuilder builder =
                new ProcessBuilder("readelf", "-d", "-V", "-W", binary.toString())
                        .redirectErrorStream(true);
        // The labels are translated otherwise, and the patterns above are the English ones.
        builder.environment().put("LC_ALL", "C");
        // To a file rather than a pipe: reading a pipe to its end would wait out a hang, not the
        // timeout.
        final Path output = Files.createTempFile("readelf", ".txt");
        try {
            final Process process = builder.redirectOutput(output.toFile()).start();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("readelf did not finish within 30 seconds");
            }
            final String text = Files.readString(output, StandardCharsets.UTF_8);
            if (process.exitValue() != 0) {
                throw new IOException("readelf failed: " + text.strip());
            }
            return text;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while reading it", ex);
        } finally {
            Files.deleteIfExists(output);
        }
    }
}
