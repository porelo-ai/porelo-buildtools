package org.fuin.porelo.release;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** The standard texts of the licenses the notices name, pinned to one release of the SPDX list. */
final class StandardTexts {

    /** The SPDX license list release the standard texts are taken from. */
    static final String LICENSE_LIST = "3.29.0";

    /**
     * The licenses whose standard texts are pinned, by SPDX id, each to the texts it consists of.
     */
    static final Map<String, List<String>> STANDARD =
            Map.ofEntries(
                    Map.entry("Apache-2.0", List.of("Apache-2.0")),
                    Map.entry("BSD-2-Clause", List.of("BSD-2-Clause")),
                    Map.entry("BSD-3-Clause", List.of("BSD-3-Clause")),
                    Map.entry("EPL-1.0", List.of("EPL-1.0")),
                    Map.entry("EPL-2.0", List.of("EPL-2.0")),
                    Map.entry("GPL-2.0-only", List.of("GPL-2.0-only")),
                    Map.entry(
                            "GPL-2.0-with-classpath-exception",
                            List.of("GPL-2.0-only", "Classpath-exception-2.0")),
                    Map.entry("GPL-3.0-or-later", List.of("GPL-3.0")),
                    Map.entry("LGPL-2.1-only", List.of("LGPL-2.1-only")),
                    // LGPL-3.0 adds permissions to the GPL-3.0, whose text ships with it.
                    Map.entry("LGPL-3.0-or-later", List.of("LGPL-3.0", "GPL-3.0")),
                    Map.entry("MIT", List.of("MIT")));

    /** The license exceptions whose standard texts are pinned, by SPDX id. */
    static final Set<String> EXCEPTIONS = Set.of("Classpath-exception-2.0");

    private StandardTexts() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Reads one of the pinned standard texts.
     *
     * @param id its SPDX id
     * @return the text
     * @throws Stop when it is missing from this build
     */
    static String standardText(String id) throws Stop {
        try (InputStream in = StandardTexts.class.getResourceAsStream("licenses/" + id + ".txt")) {
            if (in == null) {
                throw Stop.unanswered("this build carries no standard text of " + id);
            }
            return NoticeText.decode(in.readAllBytes(), "the standard text of " + id);
        } catch (IOException ex) {
            throw Stop.unanswered("could not read the standard text of " + id, ex);
        }
    }

    /**
     * The ids whose standard texts are pinned.
     *
     * @return the ids, sorted
     */
    static Set<String> standardIds() {
        return new TreeMap<>(STANDARD).keySet();
    }
}
