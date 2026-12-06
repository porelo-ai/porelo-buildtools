package org.fuin.porelo.release;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/** The built packages a check reads, and the package tools it reads them with. */
final class Tools {

    private Tools() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Finds the newest file of a name in a directory, by when it was written.
     *
     * @param directory where the build wrote its packages
     * @param prefix how the file's name begins
     * @param suffix how the file's name ends
     * @return the newest such file, empty when there is none
     * @throws IOException when the directory cannot be listed
     */
    static Optional<Path> newest(Path directory, String prefix, String suffix) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(
                            file ->
                                    file.getFileName().toString().startsWith(prefix)
                                            && file.getFileName().toString().endsWith(suffix))
                    .max(Comparator.comparingLong(file -> file.toFile().lastModified()));
        }
    }

    /**
     * Runs a command and returns what it wrote.
     *
     * @param command the program and its arguments
     * @return its standard output
     * @throws IOException when it cannot start, fails or does not finish within 30 seconds
     */
    static String run(String... command) throws IOException {
        final Path output = Files.createTempFile("porelo-release", ".out");
        try {
            toFile(null, output, command);
            return Files.readString(output, StandardCharsets.UTF_8);
        } finally {
            Files.deleteIfExists(output);
        }
    }

    /**
     * Runs a command whose output is binary or large into a file.
     *
     * @param in what it reads on standard input, or null for nothing
     * @param out where its standard output goes
     * @param command the program and its arguments
     * @throws IOException when it cannot start, fails or does not finish within 30 seconds, with
     *     what it said on standard error
     */
    static void toFile(@Nullable Path in, Path out, String... command) throws IOException {
        final ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().put("LC_ALL", "C");
        // To files rather than pipes: reading a pipe to its end would wait out a hang, not the
        // timeout. rpm warns on stderr about a database a query of a package file does not need.
        final Path errors = Files.createTempFile("porelo-release", ".err");
        Process process = null;
        try {
            if (in != null) {
                builder.redirectInput(in.toFile());
            }
            process = builder.redirectOutput(out.toFile()).redirectError(errors.toFile()).start();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException(List.of(command) + " did not finish within 30 seconds");
            }
            if (process.exitValue() != 0) {
                throw new IOException(
                        List.of(command) + ": " + Files.readString(errors, StandardCharsets.UTF_8));
            }
        } catch (InterruptedException ex) {
            // Nobody waits for it any more, so it must not run on into files about to go.
            if (process != null) {
                process.destroyForcibly();
            }
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", ex);
        } finally {
            Files.deleteIfExists(errors);
        }
    }
}
