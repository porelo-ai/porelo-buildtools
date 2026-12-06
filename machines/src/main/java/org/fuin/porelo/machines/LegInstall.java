package org.fuin.porelo.machines;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** The package installation scripts for an acceptance leg. */
final class LegInstall {

    /** The digest of the key Porelo's packages are signed with, as Artifactory serves it. */
    static final String KEY_SHA256 =
            "e6e1f9f0bfd76a816d12560937377926f5bfe3b48b58125337f8266915f2c280";

    /** Prevents instantiation of this utility class. */
    private LegInstall() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Refuses a channel the package repository does not have.
     *
     * @param channel The channel.
     * @return The channel, {@code snapshots} or {@code releases}.
     * @throws IllegalArgumentException If it is neither.
     */
    static String channel(String channel) {
        if (!AgentLeg.SNAPSHOTS.equals(channel) && !AgentLeg.RELEASES.equals(channel)) {
            throw new IllegalArgumentException(
                    "the channel '" + channel + "' is neither snapshots nor releases");
        }
        return channel;
    }

    /** Sends a candidate directory to the machine and says how the package manager names it. */
    interface Candidates {

        /**
         * Sends the candidate.
         *
         * @param candidate The directory of packages built in this run.
         * @return The packages as the install command names them.
         * @throws IOException If sending fails.
         */
        String send(Path candidate) throws IOException;
    }

    /**
     * What the install command adds beside Porelo: the candidate when there is one, whatever
     * package name came with it, else the named package.
     *
     * @param options The leg's options.
     * @param candidates Sends a candidate to the machine.
     * @return The packages, quoted for the shell.
     * @throws IOException If the name is no package name, or sending fails.
     */
    static String installs(AgentLeg.Options options, Candidates candidates) throws IOException {
        if (options.candidate() != null) {
            return candidates.send(options.candidate());
        }
        return LegCandidates.packageArgument(options.packageName());
    }

    /**
     * What a prepared machine always has beside Porelo, as the setup script installs it: the
     * message filter, without which nothing leaves a task. A transport is the machine's choice, and
     * the local one is retired (2026-09-30), so none is installed by default.
     */
    static final List<String> ALWAYS = List.of("porelo-message-sluice-filter");

    /**
     * Returns how a distribution installs Porelo and the agent, in one command, and then what a
     * prepared machine always has.
     *
     * <p><strong>After, and only where nothing brought it yet.</strong> A candidate may be the
     * filter or the transport itself: installing the published one beside it would leave the
     * package manager to choose between the two, and a leg meant to test the candidate could test
     * the published one. And only where the repository offers it, as the setup script does, saying
     * so when it does not.
     *
     * @param os Which operating system.
     * @param artifactory Where the packages are published.
     * @param installs The agent package, by name or by path.
     * @return A script.
     */
    static String install(String os, String artifactory, String installs) {
        return install(os, artifactory, AgentLeg.SNAPSHOTS, installs);
    }

    /**
     * The script that installs Porelo and the given packages from one channel of the repository.
     *
     * @param os The operating system.
     * @param artifactory Where the packages are published.
     * @param channel {@code snapshots} or {@code releases}: a release's leg installs the release.
     * @param installs The packages, quoted for the shell.
     * @return The script.
     */
    static String install(String os, String artifactory, String channel, String installs) {
        channel(channel);
        if ("fedora".equals(os)) {
            return """
                set -eux
                cat > /etc/yum.repos.d/porelo.repo <<'EOF'
                [porelo]
                name=Porelo
                baseurl=@BASE@/porelo-dist-rpm/@CHANNEL@
                enabled=1
                gpgcheck=0
                timeout=30
                minrate=1024
                retries=2
                EOF
                @FETCH_TOOLS@
                @PODMAN@
                @PORELO@
                for p in @ALWAYS@; do
                    rpm -q "$p" >/dev/null 2>&1 && continue
                    if dnf -q info "$p" >/dev/null 2>&1; then @ALSO@
                    else echo "$p is not offered by the repository - this machine will pass no message"; fi
                done
                """
                    .replace("@BASE@", artifactory)
                    .replace("@CHANNEL@", channel)
                    .replace("@FETCH_TOOLS@", SnapshotRecipe.fetchTools())
                    .replace(
                            "@PODMAN@",
                            SnapshotRecipe.retried("the packages", "dnf install -y -q podman"))
                    .replace(
                            "@PORELO@",
                            SnapshotRecipe.retried(
                                    "the Porelo packages", "dnf install -y -q porelo @PACKAGE@"))
                    .replace(
                            "@ALSO@",
                            SnapshotRecipe.retried(
                                    "the Porelo packages", "dnf install -y -q \"$p\""))
                    .replace("@PACKAGE@", installs)
                    .replace("@ALWAYS@", String.join(" ", ALWAYS));
        }
        return """
            set -eux
            export DEBIAN_FRONTEND=noninteractive
            @FETCH_TOOLS@
            @UPDATE@
            @PODMAN@
            bash -c '. @FETCH_DIR@/pinned.sh && pinned_fetch "$@"' fetch @KEY@ @KEY_SHA256@ /root/porelo-key.asc
            gpg --dearmor < /root/porelo-key.asc > /usr/share/keyrings/porelo.gpg
            echo "deb [signed-by=/usr/share/keyrings/porelo.gpg] @BASE@/porelo-dist-deb @CHANNEL@ main" \\
                > /etc/apt/sources.list.d/porelo.list
            @UPDATE@
            @PORELO@
            for p in @ALWAYS@; do
                dpkg -s "$p" >/dev/null 2>&1 && continue
                if apt-cache show "$p" >/dev/null 2>&1; then @ALSO@
                else echo "$p is not offered by the repository - this machine will pass no message"; fi
            done
            """
                .replace("@FETCH_TOOLS@", SnapshotRecipe.fetchTools())
                .replace("@UPDATE@", SnapshotRecipe.retried("the apt lists", "apt-get update -qq"))
                .replace(
                        "@PODMAN@",
                        SnapshotRecipe.retried(
                                "the packages",
                                "apt-get install -y -qq ca-certificates curl gnupg podman"))
                .replace(
                        "@PORELO@",
                        SnapshotRecipe.retried(
                                "the Porelo packages", "apt-get install -y -qq porelo @PACKAGE@"))
                .replace(
                        "@ALSO@",
                        SnapshotRecipe.retried(
                                "the Porelo packages", "apt-get install -y -qq \"$p\""))
                .replace("@FETCH_DIR@", SnapshotRecipe.FETCH_DIR)
                .replace("@ALWAYS@", String.join(" ", ALWAYS))
                .replace("@KEY@", artifactory + "/api/security/keypair/porelo-packages/public")
                .replace("@KEY_SHA256@", KEY_SHA256)
                .replace("@BASE@", artifactory)
                .replace("@CHANNEL@", channel)
                .replace("@PACKAGE@", installs);
    }
}
