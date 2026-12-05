package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Tests for {@link MuslCommand}. */
class MuslCommandTest {

    /** A sink a test can read, so nothing reaches a job's annotations. */
    private static final Consumer<String> QUIET = message -> {};

    @Test
    void installsMuslWithTheInstallerItCarriesAndPassesItsExitCodeOn() throws IOException {
        // One installer for every repository: a checkout that kept its own copy let the two drift.
        final List<String> ran = new ArrayList<>();

        final int code =
                MuslCommand.run(
                        new String[] {"musl"},
                        QUIET,
                        QUIET,
                        script -> {
                            ran.add(script);
                            return 3;
                        });

        assertThat(ran)
                .as("the installer this build carries, run once")
                .containsExactly(SnapshotRecipe.muslInstaller());
        assertThat(code).as("the installer's own exit code").isEqualTo(3);
    }

    @Test
    void refusesAnOptionTheMuslInstallerDoesNotTake() throws IOException {
        final List<String> said = new ArrayList<>();

        final int code =
                MuslCommand.run(
                        new String[] {"musl", "--prefix", "/opt"},
                        said::add,
                        QUIET,
                        script -> {
                            throw new AssertionError("refused before anything ran");
                        });

        assertThat(code).isEqualTo(2);
        assertThat(said)
                .as("the option refused, where the prefix is set instead, and what musl takes")
                .singleElement()
                .asString()
                .contains("--prefix")
                .contains("MUSL_PREFIX")
                .contains("--pins");
    }

    @Test
    void refusesAnArgumentAfterPins() throws IOException {
        final List<String> said = new ArrayList<>();

        final int code =
                MuslCommand.run(
                        new String[] {"musl", "--pins", "extra"},
                        said::add,
                        QUIET,
                        script -> {
                            throw new AssertionError("refused before anything ran");
                        });

        assertThat(code).as("an argument musl does not take").isEqualTo(2);
        assertThat(said)
                .as("the refusal names what was given, not only the option it does take")
                .singleElement()
                .asString()
                .contains("--pins extra");
    }

    @Test
    void printsTheTwoDigestsTheMuslInstallerPinsAndInstallsNothing() throws IOException {
        // A workflow keys its toolchain cache by these; a second copy of them in the workflow
        // would keep the old toolchain restored after a pin moved here.
        final List<String> printed = new ArrayList<>();

        final int code =
                MuslCommand.run(
                        new String[] {"musl", "--pins"},
                        QUIET,
                        printed::add,
                        script -> {
                            throw new AssertionError("--pins installs nothing");
                        });

        assertThat(code).as("the digests printed").isZero();
        assertThat(printed)
                .as("two lines a step appends to GITHUB_OUTPUT as they are")
                .containsExactly(
                        "MUSL_SHA256=" + pin(SnapshotRecipe.muslInstaller(), "MUSL_SHA256"),
                        "ZLIB_SHA256=" + pin(SnapshotRecipe.muslInstaller(), "ZLIB_SHA256"));
        assertThat(printed)
                .as("each a full sha256")
                .allSatisfy(line -> assertThat(line).matches("[A-Z]+_SHA256=[0-9a-f]{64}"));
    }

    @Test
    void refusesAMuslInstallerThatLacksAPin() {
        final String installer =
                SnapshotRecipe.muslInstaller().replaceAll("(?m)^ZLIB_SHA256=.*$", "");

        assertThatThrownBy(() -> MuslCommand.pins(installer))
                .as("a cache keyed by one digest alone would miss a moved zlib")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ZLIB_SHA256");
    }

    @Test
    void refusesAMuslInstallerThatPinsTwice() {
        final String installer =
                SnapshotRecipe.muslInstaller() + "\nMUSL_SHA256=" + "0".repeat(64) + "\n";

        assertThatThrownBy(() -> MuslCommand.pins(installer))
                .as("which of the two the installer checks against is not the key's to guess")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MUSL_SHA256");
    }

    private static String pin(String installer, String name) {
        // Read line by line, not with the regex under test, so a wrong pattern cannot agree with
        // itself.
        final List<String> values =
                installer
                        .lines()
                        .filter(line -> line.startsWith(name + "="))
                        .map(line -> line.substring(name.length() + 1))
                        .toList();
        assertThat(values).as("the installer pins " + name + " once").hasSize(1);
        return values.get(0);
    }
}
