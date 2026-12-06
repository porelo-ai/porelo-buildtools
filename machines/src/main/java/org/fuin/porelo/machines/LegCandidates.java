package org.fuin.porelo.machines;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The candidate packages an acceptance leg sends to its machine. */
final class LegCandidates {

    /** Which suffix a candidate package has, per operating system. */
    private static final Map<String, String> CANDIDATE = Map.of("ubuntu", ".deb", "fedora", ".rpm");

    /** What a package name or a package's file name is made of, in both formats. */
    static final String NAME = "[A-Za-z0-9._+~-]+";

    /** Where candidates are put on the machine. */
    private static final String CANDIDATES = "/root/candidate/";

    /** Prevents instantiation of this utility class. */
    private LegCandidates() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Puts the packages built in this run on the machine, refusing anything ambiguous.
     *
     * <p><strong>Several packages are allowed; two builds of the same one are not.</strong> A
     * repository may produce a set that only makes sense together - a filter and a transport, a
     * tool and its agent - and installing them in one command is what proves their dependencies
     * resolve. What is refused is two files naming the same package, because a working tree
     * accumulates those and letting the package manager pick whichever it prefers proves nothing.
     *
     * @param lease The machine.
     * @param options What to do.
     * @return How the package manager should name them, space separated.
     * @throws IOException If the directory holds no package, or two builds of one.
     */
    static String sendCandidate(Lease lease, String os, Path candidate) throws IOException {
        return sendCandidate(
                lease,
                os,
                candidate,
                (command, stdin) -> lease.ssh().run(command, stdin),
                (file, remote) -> lease.ssh().upload(file, remote));
    }

    /** Transfers a candidate through SSH, with a transport a test can supply. */
    @FunctionalInterface
    interface Upload {
        /** Sends one file to its destination on the machine. */
        void send(Path file, String remote) throws IOException;
    }

    /** Sends candidate packages through the supplied command and upload transports. */
    static String sendCandidate(
            Lease lease, String os, Path candidate, AgentLeg.Command ssh, Upload upload)
            throws IOException {
        final String suffix = CANDIDATE.get(os);
        if (suffix == null) {
            throw new IOException(
                    "no candidate package is known for '" + os + "'. Known: " + CANDIDATE.keySet());
        }
        final List<Path> built = new ArrayList<>();
        try (var found = Files.list(candidate)) {
            found.filter(each -> each.getFileName().toString().endsWith(suffix))
                    .sorted()
                    .forEach(built::add);
        }
        if (built.isEmpty()) {
            throw new IOException(
                    "--candidate "
                            + candidate
                            + " holds no "
                            + suffix
                            + " package. Installing the published package instead would look exactly like"
                            + " a passing run, which is why this stops.");
        }
        final Map<String, Path> byName = new LinkedHashMap<>();
        for (final Path each : built) {
            final String name = packageName(each.getFileName().toString(), suffix);
            final Path already = byName.put(name, each);
            if (already != null) {
                throw new IOException(
                        "--candidate "
                                + candidate
                                + " holds two builds of"
                                + " '"
                                + name
                                + "': "
                                + already.getFileName()
                                + " and "
                                + each.getFileName()
                                + ". The package manager would take whichever it"
                                + " prefers - clean the directory.");
            }
        }

        // Before anything is sent: a name that would be refused is refused while the machine is
        // still clean.
        final String remote =
                candidatePaths(
                        byName.values().stream()
                                .map(each -> each.getFileName().toString())
                                .toList());

        System.out.println("\n-- sending the candidate: " + byName.keySet() + " --");
        AgentLeg.run(
                ssh,
                lease.asRoot("mkdir -p " + CANDIDATES + " && rm -f " + CANDIDATES + "*"),
                null);
        for (final Path each : byName.values()) {
            final String destination = CANDIDATES + each.getFileName();
            if (lease.isRoot()) {
                upload.send(each, destination);
            } else {
                AgentLeg.run(
                        ssh,
                        lease.asRoot("base64 -d > " + AgentLeg.quote(destination)),
                        Base64.getEncoder().encodeToString(Files.readAllBytes(each)));
            }
        }
        return remote;
    }

    /**
     * Returns where each candidate lands on the machine, as words a shell takes whole.
     *
     * <p>The names go into a command run as root, and a working tree is not trusted to hold only
     * what a build made there: a name a shell reads as more than a name is refused rather than
     * quoted around, because no package either format builds has one.
     *
     * @param files The candidates' file names.
     * @return Their paths on the machine, each quoted, space separated.
     * @throws IOException If a name holds anything but {@code [A-Za-z0-9._+~-]}, or begins with
     *     {@code -}.
     */
    static String candidatePaths(List<String> files) throws IOException {
        final StringBuilder remote = new StringBuilder();
        for (final String each : files) {
            if (!each.matches(NAME) || each.startsWith("-")) {
                throw new IOException(
                        "the candidate '"
                                + each
                                + "' is not a package file name a shell can be given:"
                                + " only "
                                + NAME
                                + " is accepted, and no leading '-'. Rename it or clean the directory.");
            }
            remote.append(remote.isEmpty() ? "" : " ").append(AgentLeg.quote(CANDIDATES + each));
        }
        return remote.toString();
    }

    /**
     * Returns the operator's package as a word a shell takes whole.
     *
     * @param name What {@code --package} named.
     * @return The name, quoted.
     * @throws IOException If it holds anything but {@code [A-Za-z0-9._+~-]}, or begins with {@code
     *     -}.
     */
    static String packageArgument(String name) throws IOException {
        if (!name.matches(NAME) || name.startsWith("-")) {
            throw new IOException(
                    "--package '"
                            + name
                            + "' is not a package name: only "
                            + NAME
                            + " is accepted, and no leading '-'.");
        }
        return AgentLeg.quote(name);
    }

    /**
     * Returns the package a built file belongs to.
     *
     * <p>By the file name, which is the only thing available before the file is on a machine that
     * has the tools to read it. Both formats put the name first and separate it from the version
     * the same way every time: {@code name_version_arch.deb} and {@code
     * name-version-release.arch.rpm}.
     *
     * @param file The file name.
     * @param suffix {@code .deb} or {@code .rpm}.
     * @return The package name, or the whole file name when it does not have that shape - which
     *     makes such a file its own package rather than silently grouping it with another.
     */
    static String packageName(String file, String suffix) {
        final String stem =
                file.endsWith(suffix) ? file.substring(0, file.length() - suffix.length()) : file;
        if (".deb".equals(suffix)) {
            final int underscore = stem.indexOf('_');
            return underscore > 0 ? stem.substring(0, underscore) : stem;
        }
        // name-version-release.arch: drop the last two dash-separated parts, and only those.
        final int release = stem.lastIndexOf('-');
        final int version = release > 0 ? stem.lastIndexOf('-', release - 1) : -1;
        return version > 0 ? stem.substring(0, version) : stem;
    }
}
