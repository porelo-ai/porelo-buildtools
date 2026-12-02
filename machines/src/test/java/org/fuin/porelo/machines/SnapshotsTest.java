package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Tests for the recipe {@link Snapshots} runs. */
class SnapshotsTest {

    @Test
    void installsTheJdkWhereTheRemoteBuildLooksForIt() {
        // The first rebuild of these snapshots left it out and the build died on "The JAVA_HOME
        // environment variable is not defined correctly" - an inventory taken from dpkg cannot see
        // something unpacked into /opt.
        assertThat(Snapshots.recipe("ubuntu")).contains("/opt/graalvm");
        // The pin's own address, not a version spelled here: the release tooling moves the pin, and
        // a literal here turned its first pull request red.
        assertThat(Snapshots.recipe("ubuntu")).contains(Snapshots.Contents.pinned().graalvmUrl());
        assertThat(Snapshots.recipe("ubuntu")).contains("/opt/graalvm/bin/java --version");
    }

    @Test
    void bringsTheToolchainNativeImageLinksWith() {
        assertThat(Snapshots.recipe("ubuntu")).contains("build-essential").contains("zlib1g-dev");
        assertThat(Snapshots.recipe("fedora")).contains("gcc").contains("zlib-devel");
    }

    @Test
    void bringsTheUnzipTheMavenWrapperChecksItsDownloadWith() {
        // Without unzip, mvnw fetches the .tar.gz and checks it against the .zip's pinned digest:
        // the ubuntu snapshot of f19c556 died on "Failed to validate Maven distribution SHA-256"
        // building the product once.
        assertThat(Snapshots.recipe("ubuntu")).containsPattern("apt-get install [^&]* unzip ");
        assertThat(Snapshots.recipe("fedora")).containsPattern("dnf install [^&]* unzip ");
    }

    @Test
    void usesEachDistributionsOwnPackageManager() {
        assertThat(withoutScripts(Snapshots.recipe("ubuntu")))
                .contains("apt-get")
                .doesNotContain("dnf ");
        assertThat(withoutScripts(Snapshots.recipe("fedora")))
                .contains("dnf ")
                .doesNotContain("apt-get");
    }

    @Test
    void stopsThePackageManagerUpdatingItselfDuringATimedBuild() {
        // The same hello-world native image took 7m38s on one boot and 1m08s on the next, from the
        // same snapshot on the same server type. A leg cannot be timed on a machine that decides to
        // fetch updates while it works.
        assertThat(Snapshots.recipe("ubuntu"))
                .contains("unattended-upgrades")
                .contains("apt-daily.timer");
        assertThat(Snapshots.recipe("fedora")).contains("makecache");
    }

    @Test
    void checksTheJdkAgainstItsPublishedDigest() {
        // Everything else installed here is verified - the agent CLI by SHA-256, musl by digest. A
        // JDK trusted because the host answered was the one exception nobody decided to make.
        assertThat(Snapshots.recipe("ubuntu"))
                .contains(Snapshots.Contents.pinned().graalvmSha256())
                .contains("pinned_fetch \"$@\"' fetch ");
    }

    @Test
    void bringsTheResolverPoreloDrivesTheFirewallWith() {
        // Porelo's package pulls podman, nftables and dnsmasq as dependencies, but a leg builds
        // Porelo from source and installs no package - so nothing pulled dnsmasq and six egress
        // checks failed on a machine whose firewall could open nothing.
        assertThat(Snapshots.recipe("ubuntu")).contains("dnsmasq-base");
        assertThat(Snapshots.recipe("fedora")).contains("dnsmasq");
    }

    @Test
    void refusesAResolverThatCannotOpenAnything() {
        // Present is not enough: a dnsmasq without nftset support resolves everything and opens
        // nothing, which fails later as a task that cannot reach a host the project declared.
        assertThat(Snapshots.recipe("ubuntu")).contains("grep -q nftset");
    }

    @Test
    void leavesNoPlaceholderUnreplaced() {
        // A stray @NAME@ would reach the machine as a literal and fail somewhere unhelpful. An '@'
        // alone is an image pulled by its digest.
        assertThat(Snapshots.recipe("ubuntu")).doesNotContainPattern("@[A-Z0-9]+@");
        assertThat(Snapshots.recipe("fedora")).doesNotContainPattern("@[A-Z0-9]+@");
    }

    @Test
    void makesTheUserThatLingersAndCanBeReached() {
        assertThat(Snapshots.recipe("ubuntu")).contains("useradd -m -s /bin/bash build");
        assertThat(Snapshots.recipe("ubuntu")).contains("loginctl enable-linger build");
        assertThat(Snapshots.recipe("ubuntu")).contains("authorized_keys");
    }

    @Test
    void loadsTheBaseImagesAsTheUserThatWillRunThem() {
        // Rootless podman keeps its own store per user; loaded as root they would be invisible.
        assertThat(Snapshots.recipe("ubuntu", contents()))
                .contains(
                        "su - build -c 'bash /usr/local/lib/porelo-fetch/porelo-image.sh load"
                                + " docker.io/library/ubuntu@"
                                + UBUNTU
                                + " /var/cache/porelo-images --tag docker.io/library/ubuntu:24.04'");
    }

    @Test
    void fetchesEachImageByItsDigestAndGivesItTheNameTasksAskFor() {
        // By tag alone, two snapshots a week apart hold different bytes under one name; by digest
        // alone, a task naming the tag pulls it again.
        assertThat(Snapshots.recipe("fedora", contents()))
                .contains(
                        "bash /usr/local/lib/porelo-fetch/porelo-image.sh fetch"
                                + " docker.io/library/alpine@"
                                + ALPINE
                                + " /var/cache/porelo-images")
                .contains(
                        "load docker.io/library/alpine@"
                                + ALPINE
                                + " /var/cache/porelo-images --tag docker.io/library/alpine:3.20")
                .doesNotContain("podman pull")
                .doesNotContain("docker.io/library/ubuntu:24.04@");
    }

    @Test
    void carriesTheImageScriptAndTheRuleItSourcesWhereEveryAccountReadsThem() {
        final String recipe = Snapshots.recipe("ubuntu", contents());

        assertThat(recipe)
                .containsOnlyOnce(
                        "cat > /usr/local/lib/porelo-fetch/pinned.sh <<'PORELO_PINNED_RULE'")
                .doesNotContain("/root/porelo-pinned.sh")
                .contains("cat > /usr/local/lib/porelo-fetch/porelo-image.sh <<'PORELO_IMAGE_TOOL'")
                .contains("porelo_image() {");
        assertThat(recipe.indexOf("/usr/local/lib/porelo-fetch/pinned.sh"))
                .as("the rule is in place before the fetches")
                .isLessThan(recipe.indexOf("porelo-image.sh fetch docker.io/"));
        assertThat(Snapshots.recipe("fedora", contents())).contains(" skopeo ");
        assertThat(recipe).contains(" skopeo ");
    }

    /** The recipe's own commands, without the scripts and lists it writes onto the machine. */
    private static String withoutScripts(String recipe) {
        return recipe.replaceAll("(?s)<<'(PORELO_[A-Z_]+)'\n.*?\n\\1\n", "<<'$1'\n$1\n");
    }

    // Prevents a snapshot that reaches a mirror no list orders, or a package call that one stalled
    // mirror holds for the whole job.
    @Test
    void pointsTheSourcesAtTheMirrorListsBeforeTheFirstPackageCallAndRetriesEach() {
        for (final String os : List.of("ubuntu", "fedora")) {
            final String recipe = Snapshots.recipe(os, contents());
            final String mirrors =
                    "bash /usr/local/lib/porelo-fetch/porelo-packages.sh mirrors \"$(. /etc/os-release";

            assertThat(recipe)
                    .as(os)
                    .contains(mirrors)
                    .contains("cat > /usr/local/lib/porelo-fetch/porelo-packages.sh <<'")
                    .contains("cat > /usr/local/lib/porelo-fetch/mirrors/ubuntu.list <<'")
                    .contains("cat > /usr/local/lib/porelo-fetch/mirrors/debian-security.list <<'")
                    .contains("cat > /usr/local/lib/porelo-fetch/mirrors/debian.list <<'")
                    .contains("cat > /usr/local/lib/porelo-fetch/mirrors/fedora.list <<'");
            assertThat(recipe.indexOf(mirrors))
                    .as(os + ": the sources are set before any package call")
                    .isLessThan(recipe.indexOf("&& pinned_retry"));
            assertThat(recipe.indexOf("/mirrors/fedora.list <<'"))
                    .as(os + ": the lists lie there before the script reads them")
                    .isLessThan(recipe.indexOf(mirrors));
            assertThat(
                            withoutScripts(recipe)
                                    .lines()
                                    .filter(
                                            line ->
                                                    line.contains("-get install")
                                                            || line.contains("dnf install")))
                    .as(os + ": every install runs under the rule")
                    .isNotEmpty()
                    .allSatisfy(line -> assertThat(line).contains("pinned_retry"));
            assertThat(
                            withoutScripts(recipe)
                                    .lines()
                                    .filter(line -> line.contains("apt-get update")))
                    .as(os)
                    .allSatisfy(line -> assertThat(line).contains("pinned_retry"));
        }
    }

    @Test
    void installsTheImageCacheBeforeThePullsSoTheyFillIt() {
        final String recipe = Snapshots.recipe("ubuntu", contents());

        // A system service, started at boot, running the pinned registry as a proxy of docker.io on
        // loopback.
        assertThat(recipe)
                .contains("/etc/systemd/system/porelo-mirror.service")
                .contains("systemctl enable --now porelo-mirror.service")
                .contains("-p 127.0.0.1:5000:5000")
                .contains("REGISTRY_PROXY_REMOTEURL=https://registry-1.docker.io")
                .contains("docker.io/library/registry@sha256:" + "e".repeat(64));
        // Named a mirror system-wide: rootless podman reads registries.conf.d, and so every account
        // uses it. Every question to the cache ends: a probe that connected through the port
        // forward before the registry listened never did, and held a leg for 15 minutes (measured
        // 2026-10-01).
        assertThat(
                        java.util.regex.Pattern.compile(
                                        "curl [^\\n]*"
                                                + java.util.regex.Pattern.quote(Snapshots.MIRROR))
                                .matcher(recipe)
                                .results()
                                .map(java.util.regex.MatchResult::group)
                                .toList())
                .isNotEmpty()
                .allSatisfy(call -> assertThat(call).contains("--max-time"));
        assertThat(Snapshots.mirror(Snapshots.Contents.pinned().registry()))
                .contains("--max-time 5");
        assertThat(recipe)
                .contains("/etc/containers/registries.conf.d/99-porelo-mirror.conf")
                .contains("'location = \"127.0.0.1:5000\"' 'insecure = true'");
        assertThat(recipe.indexOf("porelo-mirror.service"))
                .as("the cache is up before anything is pulled")
                .isLessThan(recipe.indexOf("porelo-image.sh fetch docker.io/"));
    }

    @Test
    void refusesASnapshotWhoseCacheWasNotFilled() {
        // Checked rather than assumed: pulls that went round the cache would ship it empty and say
        // nothing.
        assertThat(Snapshots.recipe("fedora", contents()))
                .contains(
                        "grep -q '\"library/ubuntu\"' || { echo 'the image cache holds no library/ubuntu'; exit 1; }")
                .contains(
                        "grep -q '\"library/alpine\"' || { echo 'the image cache holds no library/alpine'; exit 1; }");
    }

    @Test
    void takesTheJdkFromWhatThePomPins() {
        assertThat(Snapshots.recipe("ubuntu", contents()))
                .contains(
                        "pinned_fetch \"$@\"' fetch https://github.example/graalvm-community-jdk-25i4_linux-x64_bin.tar.gz "
                                + "b".repeat(64)
                                + " /tmp/graalvm.tar.gz")
                .contains("pinned_fetch() {");
    }

    @Test
    void theBuiltContentsAreThePomsFiltered() {
        // The resource the build filters, read the way a snapshot build reads it.
        final Snapshots.Contents pinned = Snapshots.Contents.pinned();

        assertThat(pinned.graalvmSha256()).matches("[0-9a-f]{64}");
        assertThat(pinned.images())
                .extracting(Snapshots.Image::name)
                .containsExactly("docker.io/library/ubuntu:24.04", "docker.io/library/alpine:3.20");
    }

    @Test
    void carriesTheMuslInstallerItselfPinnedByDigest() {
        // Read from the classpath, so building a snapshot needs no porelo checkout for it.
        final String script = Snapshots.muslInstaller();

        assertThat(script)
                .startsWith("#!/usr/bin/env bash")
                .containsPattern("(?m)^MUSL_SHA256=[0-9a-f]{64}$")
                .containsPattern("(?m)^ZLIB_SHA256=[0-9a-f]{64}$")
                // The digest is what is trusted, so nothing in the environment moves it.
                .doesNotContain("${MUSL_SHA256")
                .doesNotContain("${ZLIB_SHA256")
                // Fetched by the rule for pinned downloads, which it carries, so a source that
                // does not serve the file gives way to the mirror.
                .contains("pinned_fetch \"$MUSL_URL\" \"$MUSL_SHA256\"")
                .contains("pinned_fetch \"$ZLIB_URL\" \"$ZLIB_SHA256\"")
                .containsOnlyOnce("\npinned_fetch() {")
                .doesNotContain(Snapshots.PINNED_RULE_LINE);
    }

    @Test
    void refusesContentsTheBuildDidNotFilter() {
        final Map<String, String> values = new HashMap<>(values());
        values.put("graalvm.sha256", "${machines.graalvm.sha256}");

        assertThatThrownBy(() -> Snapshots.Contents.of(values::get))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("was it filtered");
    }

    @Test
    void refusesAJdkWithoutADigestOrOverPlainHttp() {
        final Map<String, String> digest = new HashMap<>(values());
        digest.put("graalvm.sha256", "latest");
        final Map<String, String> http = new HashMap<>(values());
        http.put("graalvm.url", "http://github.example/jdk.tar.gz");

        assertThatThrownBy(() -> Snapshots.Contents.of(digest::get))
                .hasMessageContaining("not a SHA-256 digest");
        assertThatThrownBy(() -> Snapshots.Contents.of(http::get))
                .hasMessageContaining("not an https address");
    }

    @Test
    void refusesAnImageWithoutADigestOrWithoutATag() {
        final Map<String, String> digest = new HashMap<>(values());
        digest.put("image.ubuntu.digest", "24.04");
        final Map<String, String> tag = new HashMap<>(values());
        tag.put("image.alpine", "docker.io/library/alpine");

        assertThatThrownBy(() -> Snapshots.Contents.of(digest::get))
                .hasMessageContaining("not an image digest");
        assertThatThrownBy(() -> Snapshots.Contents.of(tag::get))
                .hasMessageContaining("names no tag");
    }

    private static final String UBUNTU = "sha256:" + "c".repeat(64);

    private static final String ALPINE = "sha256:" + "d".repeat(64);

    private static Map<String, String> values() {
        return pairs(
                "graalvm.version",
                "25.4.4.1.1",
                "graalvm.url",
                "https://github.example/graalvm-community-jdk-25i4_linux-x64_bin.tar.gz",
                "graalvm.sha256",
                "b".repeat(64),
                "graalvm.windows.url",
                "https://github.example/graalvm-community-jdk-25i4_windows-x64_bin.zip",
                "graalvm.windows.sha256",
                "f".repeat(64),
                "image.ubuntu",
                "docker.io/library/ubuntu:24.04",
                "image.ubuntu.digest",
                UBUNTU,
                "image.alpine",
                "docker.io/library/alpine:3.20",
                "image.alpine.digest",
                ALPINE,
                "image.registry",
                "docker.io/library/registry:2",
                "image.registry.digest",
                "sha256:" + "e".repeat(64));
    }

    // More pairs than Map.of takes.
    private static Map<String, String> pairs(String... pairs) {
        final Map<String, String> map = new java.util.LinkedHashMap<>();
        for (int at = 0; at < pairs.length; at += 2) {
            map.put(pairs[at], pairs[at + 1]);
        }
        return Map.copyOf(map);
    }

    private static Snapshots.Contents contents() {
        return Snapshots.Contents.of(values()::get);
    }

    @Test
    void namesWhatAnImageIsMadeFromByOneHash() {

        // Each push rebuilt both images, about 40 minutes of rented machines, though nothing an
        // image
        // is made from had moved (2026-10-18): what it is made from is named, so a snapshot that
        // already holds it is not built again.
        assertThat(Snapshots.inputs("ubuntu")).as("the inputs' name").matches("[0-9a-f]{16}");
        assertThat(Snapshots.inputs("ubuntu"))
                .as("asked twice")
                .isEqualTo(Snapshots.inputs("ubuntu"));
        assertThat(Snapshots.inputs("ubuntu"))
                .as("against fedora's")
                .isNotEqualTo(Snapshots.inputs("fedora"));
        assertThat(Snapshots.inputs("a recipe", "a toolchain", new byte[] {1}))
                .as("with the recipe changed")
                .isNotEqualTo(Snapshots.inputs("another recipe", "a toolchain", new byte[] {1}))
                .as("with the code changed")
                .isNotEqualTo(Snapshots.inputs("a recipe", "a toolchain", new byte[] {2}));
    }

    @Test
    void theSnapshotBuilderAsksItsConfiguredSourceForSnapshotCapacity() {
        // The source must choose a snapshot disk before any provisioning starts.
        final RecordingMachines source = new RecordingMachines();
        assertThatThrownBy(
                        () ->
                                Snapshots.build(
                                        source, "ubuntu", Kind.AMD64_SNAPSHOT, Keys.generated()))
                .as("the builder reaches the configured source")
                .hasMessage("acquisition recorded");
        assertThat(source.requested.getFirst().kind())
                .as("the snapshot lifecycle reaches acquisition")
                .isEqualTo(Kind.AMD64_SNAPSHOT);
        assertThat(source.requested.getFirst().keep())
                .as("the builder must release its machine")
                .isFalse();
    }

    @Test
    void snapshotProvisioningRefusesReusableKindsBeforeAcquisition() {
        // Provisioning rewrites a disk, so a reusable local VM must never reach the recipe.
        for (final Kind kind : List.of(Kind.AMD64, Kind.AMD64_BUILD)) {
            final RecordingMachines source = new RecordingMachines();
            assertThatThrownBy(() -> Snapshots.build(source, "ubuntu", kind, Keys.generated()))
                    .as("snapshot provisioning requires its own lifecycle")
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("amd64-snapshot");
            assertThat(source.requested)
                    .as("the refusal comes before acquiring a reusable machine")
                    .isEmpty();
        }
    }
}
