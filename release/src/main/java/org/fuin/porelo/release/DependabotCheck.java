package org.fuin.porelo.release;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Says what is missing from what keeps the pins current: a pin nobody moves rots. Reads the
 * Dependabot configuration, and the wrappers whose downloads the build checks against a digest.
 */
final class DependabotCheck {

    /**
     * Says what is missing from what keeps the pins current: a pin nobody moves rots.
     *
     * @param directory The repository's {@code .github}.
     * @return The faults, possibly none.
     * @throws IOException If the configuration cannot be read.
     */
    List<String> check(Path directory) throws IOException {
        final Path config =
                Files.isRegularFile(directory.resolve("dependabot.yml"))
                        ? directory.resolve("dependabot.yml")
                        : directory.resolve("dependabot.yaml");
        if (!Files.isRegularFile(config)) {
            return List.of(
                    "dependabot.yml: missing, so nothing moves the pins; add one for the github-actions ecosystem");
        }
        // Read as Dependabot reads it: a comment that names what is missing is not what is missing.
        final String text =
                WorkflowText.uncommented(Files.readString(config, StandardCharsets.UTF_8));
        final List<String> faults = new ArrayList<>();
        if (!text.contains("github-actions")) {
            faults.add(
                    "dependabot.yml: no github-actions ecosystem, so nothing moves the workflows' pins");
        }
        final boolean localActions;
        try (Stream<Path> entries =
                Files.isDirectory(directory.resolve("actions"))
                        ? Files.list(directory.resolve("actions"))
                        : Stream.empty()) {
            localActions = entries.anyMatch(Files::isDirectory);
        }
        if (localActions && !text.contains("/.github/actions/*")) {
            faults.add(
                    "dependabot.yml: does not watch /.github/actions/*, so the local actions' pins never move");
        }
        // Both asked of each github-actions entry itself: a grouped docker or maven entry beside it
        // says nothing about how the actions move.
        for (final String entry : entries(text)) {
            if (!Pattern.compile("package-ecosystem:\\s*[\"']?github-actions")
                    .matcher(entry)
                    .find()) {
                continue;
            }
            // A release younger than three days is not taken, as with every other pin.
            final Matcher cooldown = Pattern.compile("default-days:\\s*(\\d+)").matcher(entry);
            if (!cooldown.find() || Integer.parseInt(cooldown.group(1)) < 3) {
                faults.add(
                        "dependabot.yml: the github-actions entry has no 'cooldown: default-days: 3' or more,"
                                + " so a release is taken the day it appears");
            }
            // One pull request per update is one CI run per update.
            if (!Pattern.compile("(?m)^\\s*groups:").matcher(entry).find()) {
                faults.add(
                        "dependabot.yml: the github-actions entry has no 'groups:', so every moved action is a"
                                + " pull request and a CI run of its own");
            }
        }
        // The Maven a build downloads is checked against its digest like everything else it runs.
        final Path wrapper =
                directory.toAbsolutePath().getParent() == null
                        ? null
                        : directory
                                .toAbsolutePath()
                                .getParent()
                                .resolve(".mvn/wrapper/maven-wrapper.properties");
        if (wrapper != null
                && Files.isRegularFile(wrapper)
                && !Files.readString(wrapper, StandardCharsets.UTF_8)
                        .contains("distributionSha256Sum=")) {
            faults.add(
                    ".mvn/wrapper/maven-wrapper.properties: no distributionSha256Sum, so the Maven mvnw downloads"
                            + " is not checked against its digest");
        }
        // The Gradle a Gradle repository downloads, held as Maven's is: a version of its own, and
        // its digest.
        final Path gradle =
                directory.toAbsolutePath().getParent() == null
                        ? null
                        : directory
                                .toAbsolutePath()
                                .getParent()
                                .resolve("gradle/wrapper/gradle-wrapper.properties");
        if (gradle != null && Files.isRegularFile(gradle)) {
            final String properties = Files.readString(gradle, StandardCharsets.UTF_8);
            if (!properties.contains("distributionSha256Sum=")) {
                faults.add(
                        "gradle/wrapper/gradle-wrapper.properties: no distributionSha256Sum, so the Gradle gradlew"
                                + " downloads is not checked against its digest");
            }
            if (!Pattern.compile(
                            "(?m)^distributionUrl=.*/gradle-\\d+(\\.\\d+)+-(bin|all)\\.zip\\s*$")
                    .matcher(properties)
                    .find()) {
                faults.add(
                        "gradle/wrapper/gradle-wrapper.properties: its distributionUrl names no version, so what it"
                                + " downloads can change under the same name");
            }
        }
        return faults;
    }

    /**
     * Splits a Dependabot configuration into its update entries, each from its {@code -
     * package-ecosystem:} line to the next.
     *
     * @param text The configuration.
     * @return The entries' text, in order.
     */
    private static List<String> entries(String text) {
        final List<String> entries = new ArrayList<>();
        final Matcher start = Pattern.compile("(?m)^\\s*-\\s*package-ecosystem:").matcher(text);
        int from = -1;
        while (start.find()) {
            if (from >= 0) {
                entries.add(text.substring(from, start.start()));
            }
            from = start.start();
        }
        if (from >= 0) {
            entries.add(text.substring(from));
        }
        return entries;
    }
}
