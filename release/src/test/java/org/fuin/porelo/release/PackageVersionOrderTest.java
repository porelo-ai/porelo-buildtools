package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Holds the prune order to the real package managers for versions produced by the mapping. */
@Tag("integration")
class PackageVersionOrderTest {

    /**
     * Keeps dpkg's false result distinct from a command failure without changing the run helper.
     */
    private static final String DPKG_STATUS =
            """
            dpkg --compare-versions "$1" "$2" "$3"
            result=$?
            case "$result" in
                0|1) printf '%s\\n' "$result" ;;
                *) exit "$result" ;;
            esac
            """;

    /**
     * Guards upgrades and pruning across releases, successive runs and a run number's width.
     *
     * @param leftProject the older project version
     * @param leftRun its build run
     * @param rightProject the newer project version
     * @param rightRun its build run
     * @throws IOException when a package tool cannot complete its comparison
     */
    @ParameterizedTest(name = "{0} run {1} sorts below {2} run {3}")
    @CsvSource({
        "0.4.1-SNAPSHOT, 7, 0.4.1, 7",
        "0.4.1-SNAPSHOT, 6, 0.4.1-SNAPSHOT, 7",
        "0.4.0, 5, 0.4.1-SNAPSHOT, 6",
        "0.4.1-SNAPSHOT, 9, 0.4.1-SNAPSHOT, 10"
    })
    void mappedVersionsHaveTheSameOrderInJavaDpkgAndRpm(
            String leftProject, String leftRun, String rightProject, String rightRun)
            throws IOException {
        toolsPresent();
        final String left = CheckPackageVersion.packageVersion(leftProject, leftRun);
        final String right = CheckPackageVersion.packageVersion(rightProject, rightRun);

        assertOrder(left, right, -1);
        assertOrder(right, left, 1);
        assertOrder(left, left, 0);
        assertOrder(right, right, 0);
    }

    /** Skips locally with the missing tools named, but refuses an unproved Build. */
    private static void toolsPresent() {
        final List<String> missing =
                Stream.of("dpkg", "rpm", "sh").filter(tool -> !onPath(tool)).toList();
        if (missing.isEmpty()) {
            return;
        }
        final String message =
                "missing " + missing + ", so the package version order is not proved";
        if (System.getenv("GITHUB_ACTIONS") != null) {
            fail(message);
        }
        Assumptions.abort(message);
    }

    /** Checks executables without starting a process or listing a directory. */
    private static boolean onPath(String tool) {
        final String path = System.getenv("PATH");
        return path != null
                && Stream.of(path.split(File.pathSeparator))
                        .anyMatch(dir -> Files.isExecutable(Path.of(dir, tool)));
    }

    /** Checks the sign and all dpkg relations so constant answers cannot prove the order. */
    private static void assertOrder(String left, String right, int expected) throws IOException {
        assertThat(left)
                .as("The mapped left version is safe to quote in Lua")
                .matches("[0-9a-z.~]+");
        assertThat(right)
                .as("The mapped right version is safe to quote in Lua")
                .matches("[0-9a-z.~]+");
        final String rpm =
                Tools.run(
                                "rpm",
                                "--eval",
                                "%{lua: print(rpm.vercmp('" + left + "','" + right + "'))}")
                        .strip();
        assertThat(rpm)
                .as("rpm compares %s with %s", left, right)
                .isEqualTo(Integer.toString(expected));
        final int java = Integer.signum(DebianVersion.compare(left, right));
        assertThat(java)
                .as("The prune comparator agrees with rpm for %s and %s", left, right)
                .isEqualTo(Integer.parseInt(rpm));
        assertDpkg(left, "lt", right, java < 0);
        assertDpkg(left, "eq", right, java == 0);
        assertDpkg(left, "gt", right, java > 0);
    }

    /** Accepts dpkg's exit 1 only as false; all other failures reach the shared run helper. */
    private static void assertDpkg(String left, String relation, String right, boolean expected)
            throws IOException {
        final String status =
                Tools.run("sh", "-c", DPKG_STATUS, "dpkg-order", left, relation, right).strip();
        assertThat(status)
                .as(
                        "dpkg --compare-versions %s %s %s agrees with the prune comparator",
                        left, relation, right)
                .isEqualTo(expected ? "0" : "1");
    }
}
