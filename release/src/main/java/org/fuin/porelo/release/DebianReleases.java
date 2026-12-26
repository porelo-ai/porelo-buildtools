package org.fuin.porelo.release;

import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the Debian repository has released: the files each architecture's {@code releases} index
 * lists, each index read once, when it is first asked for.
 *
 * <p>The channel has always held amd64 releases, so an amd64 index that is missing is a fault and
 * never "nothing released". An arm64 index comes with the first arm64 release: until then there is
 * none, and nothing of it is released.
 */
final class DebianReleases {

    /** The architectures a package of the channel may be for. */
    static final Set<String> ARCHITECTURES = Set.of("amd64", "arm64", "all");

    private static final String AMD64 = "amd64";

    private static final Pattern FILENAME = Pattern.compile("(?m)^Filename: (\\S+)$");

    /** Reads one architecture's releases index. */
    @FunctionalInterface
    interface Reader {

        /**
         * Reads it.
         *
         * @param architecture {@code amd64} or {@code arm64}
         * @return its text, or empty when there is none
         * @throws IOException when it could not be read
         * @throws Stop when the run ends on it
         */
        Optional<String> read(String architecture) throws IOException, Stop;
    }

    private final Reader reader;

    private final Map<String, Set<String>> read = new LinkedHashMap<>();

    DebianReleases(Reader reader) {
        this.reader = reader;
    }

    /**
     * The architecture whose index lists a package.
     *
     * @param architecture the package's, one of {@link #ARCHITECTURES}
     * @return itself, and amd64 for a package for every architecture
     */
    static String indexOf(String architecture) {
        return architecture.equals("all") ? AMD64 : architecture;
    }

    /**
     * The released files of an architecture's index.
     *
     * @param architecture {@code amd64} or {@code arm64}
     * @return their paths in the repository
     * @throws IOException when the index could not be read
     * @throws Stop when amd64's is missing
     */
    Set<String> of(String architecture) throws IOException, Stop {
        final Set<String> known = read.get(architecture);
        if (known != null) {
            return known;
        }
        final Optional<String> index = reader.read(architecture);
        if (architecture.equals(AMD64) && index.isEmpty()) {
            throw Stop.unanswered(
                    PruneSnapshots.DEB
                            + "'s "
                            + PruneSnapshots.RELEASES
                            + " index of amd64 is missing");
        }
        final Set<String> files = filenames(index.orElse(""));
        read.put(architecture, files);
        return files;
    }

    /**
     * The files an index lists.
     *
     * @param packages its text
     * @return their paths in the repository
     */
    static Set<String> filenames(String packages) {
        final Set<String> result = new HashSet<>();
        final Matcher matcher = FILENAME.matcher(packages);
        while (matcher.find()) {
            result.add(matcher.group(1));
        }
        return result;
    }
}
