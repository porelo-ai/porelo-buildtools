package org.fuin.porelo.release;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** Tests for {@link StandardTexts}. */
class StandardTextsTest {

    @Test
    void thePinnedStandardTextsAreExactlyThoseOfTheLicenseList() throws Exception {
        // Taken from SPDX license-list-data at the tag, by git, which checks every object.
        final Map<String, String> expected = new TreeMap<>();
        expected.put(
                "Apache-2.0", "074e6e32c86a4c0ef8b3ed25b721ca23aca83df277cd88106ef7177c354615ff");
        expected.put(
                "BSD-2-Clause", "f32fb3b417a194167cfad068223fc975ba96c5960513a10f66a3c28720aec1df");
        expected.put(
                "BSD-3-Clause", "5a93d5831e1297ab10fe643e1a631e83be392896da14ee2951285a79012df69d");
        expected.put(
                "Classpath-exception-2.0",
                "f36ecd7d28dc3c49854d3908a3824696972aed34f5ffe426174f35fb03c5f194");
        expected.put("EPL-1.0", "f3d8dc494be2e7ea9cd31ac2fb902e35dce7ff8181b9b30d05861b47c339cb25");
        expected.put("EPL-2.0", "61616a4066701bc7888ad910de1633dbc55eb4d4d30d930feef55afb9492e33c");
        expected.put(
                "GPL-2.0-only", "aaf135472f81c5b4a0dca9367e5bb5e9750032b5bebe5442b36e4c0a47430df3");
        // gnu.org's gpl-3.0.txt, the same bytes as this repository's own LICENSE.
        expected.put("GPL-3.0", "3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986");
        expected.put(
                "LGPL-2.1-only",
                "5749785c8bdefafcb5d798270ed0a967036fe2ca63dcedade1627565dfef81d2");
        // gnu.org's lgpl-3.0.txt.
        expected.put(
                "LGPL-3.0", "e3a994d82e644b03a792a930f574002658412f62407f5fee083f2555c5f23118");
        expected.put("MIT", "b05785f9f18e6716bab63424b11454513b9943a222595b70411009202fc592b5");
        final Map<String, String> actual = new TreeMap<>();
        for (List<String> files : StandardTexts.STANDARD.values()) {
            for (String file : files) {
                actual.put(file, sha256(file));
            }
        }
        for (String exception : StandardTexts.EXCEPTIONS) {
            actual.put(exception, sha256(exception));
        }

        assertThat(actual)
                .as("a changed or swapped text would ship as the standard one")
                .isEqualTo(expected);
        assertThat(StandardTexts.standardIds())
                .as("each pinned license id")
                .containsExactly(
                        "Apache-2.0",
                        "BSD-2-Clause",
                        "BSD-3-Clause",
                        "EPL-1.0",
                        "EPL-2.0",
                        "GPL-2.0-only",
                        "GPL-2.0-with-classpath-exception",
                        "GPL-3.0-or-later",
                        "LGPL-2.1-only",
                        "LGPL-3.0-or-later",
                        "MIT");
    }

    @Test
    void theStandardTextsNameTheTagTheyAreTakenFrom() throws Exception {
        try (var in = StandardTexts.class.getResourceAsStream("licenses/SOURCE.txt")) {
            assertThat(in).as("the source of the texts ships with them").isNotNull();
            assertThat(new String(in.readAllBytes(), UTF_8))
                    .as("the tag the code names is the one the texts come from")
                    .contains("tag v" + StandardTexts.LICENSE_LIST + ",");
        }
    }

    private static String sha256(String id) throws Exception {
        try (var in = StandardTexts.class.getResourceAsStream("licenses/" + id + ".txt")) {
            assertThat(in).as("the text of " + id + " is in the build").isNotNull();
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(in.readAllBytes()));
        }
    }
}
