package org.fuin.porelo.machines;

import java.io.IOException;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What a snapshot's image is made from: the recipe a fresh machine runs, the pins and base images
 * it holds, the shared fetch scripts it carries, and the hash of all of it that a snapshot is
 * judged current by.
 *
 * <p><strong>What is in one, and why.</strong> Only what a leg cannot install for itself in less
 * time than booting costs: the JDK it builds with, the C toolchain that JDK links against, the
 * container runtime and the pieces rootless podman needs, an unprivileged {@code build} user that
 * lingers so a user systemd session survives, and the two base images every task starts from.
 * Porelo itself is deliberately absent - building it is what a leg is for.
 *
 * <p>Nothing here rents a machine, holds a lease or waits; {@link Snapshots} runs the recipe.
 */
final class SnapshotRecipe {

    private SnapshotRecipe() {
        throw new UnsupportedOperationException("Utility class");
    }

    /** The unprivileged user a leg connects as. */
    static final String USER = "build";

    /** Where the JDK goes, because that is where the remote build looks for it. */
    static final String GRAALVM_HOME = "/opt/graalvm";

    /**
     * What a snapshot is made of, as the pom pins it: the JDK a leg builds with and the base images
     * every task starts from.
     *
     * <p><strong>The JDK is not on the PATH, deliberately.</strong> The remote build names it -
     * {@code JAVA_HOME=/opt/graalvm} - so a machine where somebody installed a different java does
     * not quietly build with that one instead. Left out of the first rebuild of these snapshots and
     * found the hard way: the build died on "The JAVA_HOME environment variable is not defined
     * correctly", because an inventory that asked dpkg what was installed never thought to look in
     * {@code /opt}.
     *
     * <p><strong>Everything here is verified.</strong> The JDK by its published digest - the agent
     * CLI is checked by SHA-256, npm by lockfile integrity, the musl toolchain by digest, and a JDK
     * trusted because the host answered was the one exception nobody decided to make. The base
     * images by digest too: a tag is rebuilt in place, so two snapshots built a week apart would
     * otherwise hold different bytes under one name.
     *
     * @param graalvmVersion the JDK's version, as the release tooling moves it
     * @param graalvmUrl where the JDK archive is downloaded
     * @param graalvmSha256 its digest
     * @param graalvmArm64Url where the same release's Linux arm64 archive is downloaded
     * @param graalvmArm64Sha256 that archive's digest
     * @param graalvmWindowsUrl where the same release's Windows x64 zip is downloaded
     * @param graalvmWindowsSha256 that zip's digest
     * @param graalvmMacosArm64Url where the same release's archive for Apple silicon is downloaded
     * @param graalvmMacosArm64Sha256 that archive's digest
     * @param images the base images, pulled once here rather than per run
     * @param registry the image the machine's pull-through cache of {@code docker.io} runs
     */
    record Contents(
            String graalvmVersion,
            String graalvmUrl,
            String graalvmSha256,
            String graalvmArm64Url,
            String graalvmArm64Sha256,
            String graalvmWindowsUrl,
            String graalvmWindowsSha256,
            String graalvmMacosArm64Url,
            String graalvmMacosArm64Sha256,
            List<Image> images,
            Image registry) {

        /** The resource the pom's pins are filtered into. */
        static final String RESOURCE = "machines.properties";

        /**
         * Reads what the pom pins.
         *
         * @return the contents
         * @throws IllegalStateException when the resource is missing, unfiltered or pins something
         *     malformed - a build fault, never a machine's
         */
        static Contents pinned() {
            final java.util.Properties read = new java.util.Properties();
            try (java.io.InputStream in = SnapshotRecipe.class.getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    throw new IllegalStateException(RESOURCE + " is not on the classpath");
                }
                read.load(in);
            } catch (IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
            return of(read::getProperty);
        }

        /**
         * Reads contents from named values.
         *
         * @param values the value of each name, or null
         * @return the contents
         * @throws IllegalStateException when a value is missing, left unfiltered or malformed
         */
        static Contents of(java.util.function.Function<String, @Nullable String> values) {
            final String url = address(values, "graalvm.url");
            final String sha256 = digest(values, "graalvm.sha256");
            final String arm64Url = address(values, "graalvm.linux-arm64.url");
            final String arm64Sha256 = digest(values, "graalvm.linux-arm64.sha256");
            final String windowsUrl = address(values, "graalvm.windows.url");
            final String windowsSha256 = digest(values, "graalvm.windows.sha256");
            final String macosArm64Url = address(values, "graalvm.macos-arm64.url");
            final String macosArm64Sha256 = digest(values, "graalvm.macos-arm64.sha256");
            final List<Image> images = new java.util.ArrayList<>();
            for (final String image : List.of("ubuntu", "alpine")) {
                images.add(
                        new Image(
                                value(values, "image." + image),
                                value(values, "image." + image + ".digest")));
            }
            return new Contents(
                    value(values, "graalvm.version"),
                    url,
                    sha256,
                    arm64Url,
                    arm64Sha256,
                    windowsUrl,
                    windowsSha256,
                    macosArm64Url,
                    macosArm64Sha256,
                    List.copyOf(images),
                    new Image(
                            value(values, "image.registry"),
                            value(values, "image.registry.digest")));
        }

        private static String address(
                java.util.function.Function<String, @Nullable String> values, String name) {
            final String url = value(values, name);
            if (!url.startsWith("https://")) {
                throw new IllegalStateException(name + " is not an https address: " + url);
            }
            return url;
        }

        private static String digest(
                java.util.function.Function<String, @Nullable String> values, String name) {
            final String sha256 = value(values, name);
            if (!sha256.matches("[0-9a-f]{64}")) {
                throw new IllegalStateException(name + " is not a SHA-256 digest: " + sha256);
            }
            return sha256;
        }

        private static String value(
                java.util.function.Function<String, @Nullable String> values, String name) {
            final String value = values.apply(name);
            if (value == null || value.isBlank() || value.contains("${")) {
                throw new IllegalStateException(
                        RESOURCE + " pins no " + name + " - was it filtered? found: " + value);
            }
            return value.strip();
        }
    }

    /**
     * A base image, by the name tasks use and the digest it is pulled by.
     *
     * @param name the name with its tag, for example {@code docker.io/library/ubuntu:24.04}
     * @param digest what that tag named when it was pinned
     */
    record Image(String name, String digest) {

        /**
         * Checks the two.
         *
         * @param name the name
         * @param digest the digest
         */
        Image {
            if (!digest.matches("sha256:[0-9a-f]{64}")) {
                throw new IllegalStateException(
                        name + " is pinned to '" + digest + "', which is not an image digest");
            }
            if (repository(name).equals(name)) {
                throw new IllegalStateException(
                        name + " names no tag, and a task asks for a tagged image");
            }
        }

        /**
         * The reference it is pulled by.
         *
         * @return the repository and the digest
         */
        String pinned() {
            return repository(name) + "@" + digest;
        }

        private static String repository(String name) {
            final int colon = name.lastIndexOf(':');
            return colon > name.lastIndexOf('/') ? name.substring(0, colon) : name;
        }
    }

    /**
     * The musl installer, beside the pins on the classpath rather than read from a porelo checkout.
     */
    static final String MUSL_INSTALLER = "install-musl.sh";

    /**
     * The rule for pinned downloads, {@code .github/actions/porelo-fetch/pinned.sh}, as built in.
     */
    static final String PINNED_RULE = "pinned.sh";

    /** The script that fetches and loads a pinned image by the rule, as built in. */
    static final String IMAGE_TOOL = "porelo-image.sh";

    /** The script that installs pinned packages by the shared mirror lists, as built in. */
    static final String PACKAGES_TOOL = "porelo-packages.sh";

    /** The shared mirror lists, as built in, which the packages script reads beside itself. */
    static final List<String> MIRROR_LISTS =
            List.of("debian-security.list", "debian.list", "fedora.list", "ubuntu.list");

    /**
     * Where a machine being prepared keeps the shared scripts and mirror lists, one copy for every
     * account and every later step.
     */
    static final String FETCH_DIR = "/usr/local/lib/porelo-fetch";

    /** Where the archives of the pinned images lie while the snapshot is made. */
    static final String IMAGE_ARCHIVES = "/var/cache/porelo-images";

    /** The installer's line that the rule takes the place of. */
    static final String PINNED_RULE_LINE = "# @pinned.sh@";

    /**
     * Returns the script that installs the musl toolchain and a musl-built zlib, both pinned by
     * digest and fetched by the rule for pinned downloads, which it carries in place of its line
     * {@value #PINNED_RULE_LINE}.
     *
     * @return The script.
     * @throws IllegalStateException When the installer or the rule is not on the classpath, or the
     *     installer has not exactly one place for the rule - a build fault, never a machine's.
     */
    static String muslInstaller() {
        final String installer = resource(MUSL_INSTALLER);
        final String line = "\n" + PINNED_RULE_LINE + "\n";
        final int at = installer.indexOf(line);
        if (at < 0 || installer.indexOf(line, at + 1) >= 0) {
            throw new IllegalStateException(
                    MUSL_INSTALLER + " has not exactly one line " + PINNED_RULE_LINE);
        }
        return installer.substring(0, at + 1)
                + resource(PINNED_RULE)
                + installer.substring(at + line.length() - 1);
    }

    /**
     * A script fragment that puts the shared scripts and mirror lists into {@value #FETCH_DIR},
     * readable by every account, since the pulls load as the user that runs the images. The rule
     * lies there once, for every later step to source.
     *
     * @return The fragment, which also runs under sh.
     */
    static String fetchTools() {
        final StringBuilder out =
                new StringBuilder(
                        "install -d -m 0755 " + FETCH_DIR + " " + FETCH_DIR + "/mirrors\n");
        out.append(file(PINNED_RULE, "PORELO_PINNED_RULE"));
        out.append(file(IMAGE_TOOL, "PORELO_IMAGE_TOOL"));
        out.append(file(PACKAGES_TOOL, "PORELO_PACKAGES_TOOL"));
        for (final String list : MIRROR_LISTS) {
            out.append(file("mirrors/" + list, "PORELO_MIRROR_LIST"));
        }
        return out.toString().stripTrailing();
    }

    private static String file(String name, String end) {
        final String at = FETCH_DIR + "/" + name;
        return "cat > "
                + at
                + " <<'"
                + end
                + "'\n"
                + resource(name)
                + end
                + "\nchmod 0644 "
                + at
                + "\n";
    }

    /**
     * A command that runs another under the rule for pinned downloads, which a machine prepared by
     * {@link #fetchTools()} keeps in {@value #FETCH_DIR}.
     *
     * @param what What it does, for the log.
     * @param command The command, quoted for the shell.
     * @return The command line.
     */
    static String retried(String what, String command) {
        return "bash -c '. "
                + FETCH_DIR
                + "/pinned.sh && pinned_retry \"$@\"' retry '"
                + what
                + "' "
                + command;
    }

    /**
     * A script fragment that ends the run, naming the folder, where a machine lacks the shared
     * scripts: one made by a snapshot older than they are.
     *
     * @return The fragment, which also runs under sh.
     */
    static String requireFetchTools() {
        return "[ -r "
                + FETCH_DIR
                + "/pinned.sh ] || { echo '"
                + FETCH_DIR
                + "/pinned.sh is missing: this machine was made by a snapshot older than the shared"
                + " fetch scripts' >&2; exit 1; }";
    }

    private static String resource(String name) {
        try (java.io.InputStream in = SnapshotRecipe.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException(name + " is not on the classpath");
            }
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
    }

    /**
     * Names what an image is made from: the recipe with its pins, the toolchain it installs, and
     * the code that runs them.
     *
     * <p>A snapshot carries this as its {@code inputs} label, so a push that changes none of it
     * does not build the images again - about 40 minutes of rented machines each time, rebuilt on
     * every push before (2026-10-18).
     *
     * @param os Which operating system.
     * @return Sixteen hex digits.
     */
    static String inputs(String os) {
        // The code that runs them is the build run's: Snapshots, not this class.
        final byte[] code;
        try (java.io.InputStream in = Snapshots.class.getResourceAsStream("Snapshots.class")) {
            if (in == null) {
                throw new IllegalStateException("Snapshots.class is not on the classpath");
            }
            code = in.readAllBytes();
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
        return inputs(recipe(os), muslInstaller(), code);
    }

    /**
     * Names what an image is made from, from its parts.
     *
     * @param recipe the script run on the machine
     * @param musl the toolchain's installer
     * @param code the code that runs them
     * @return Sixteen hex digits.
     */
    static String inputs(String recipe, String musl, byte[] code) {
        final java.security.MessageDigest digest;
        try {
            digest = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
        digest.update(recipe.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(musl.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(code);
        return java.util.HexFormat.of().formatHex(digest.digest()).substring(0, 16);
    }

    /**
     * Tells whether the newest snapshot of a system was made from these inputs.
     *
     * @param machines The configured source.
     * @param os Which operating system.
     * @param inputs what an image is made from, as {@link #inputs(String)} names it
     * @return true when it was; false when it was not, carries no name, or there is none
     * @throws IOException If the API refuses.
     */
    static boolean current(Machines machines, String os, String inputs) throws IOException {
        return machines.snapshotCurrent(os, inputs);
    }

    /**
     * Returns what to run on a fresh machine to make it one a leg can use.
     *
     * @param os Which operating system.
     * @return A script.
     */
    static String recipe(String os) {
        return recipe(os, Contents.pinned());
    }

    /**
     * Returns what to run on a fresh machine to make it one a leg can use, from given contents.
     *
     * @param os Which operating system.
     * @param contents What goes on it.
     * @return A script.
     */
    static String recipe(String os, Contents contents) {
        return TEMPLATE.replace("@PACKAGES@", packages(os))
                .replace("@DOWNLOAD@", contents.graalvmUrl())
                .replace("@GRAALVM@", GRAALVM_HOME)
                .replace("@SHA256@", contents.graalvmSha256())
                .replace("@MIRROR@", mirror(contents.registry()))
                .replace("@PULLS@", pulls(contents.images()))
                .replace("@CACHED@", cached(contents.images()))
                .replace("@USER@", USER)
                .replace("@FETCH_DIR@", FETCH_DIR)
                // Last, so that no other placeholder is looked for in the scripts.
                .replace("@FETCH_TOOLS@", fetchTools());
    }

    /**
     * Returns what to install from the distribution's own packages.
     *
     * <p>The C toolchain is native-image's rather than podman's: it links what it generates, and
     * GraalVM's prerequisites on Linux are a compiler, the glibc headers and zlib.
     *
     * @param os Which operating system.
     * @return A command.
     */
    private static String packages(String os) {
        if ("fedora".equals(os)) {
            return retried(
                            "the packages",
                            "dnf install -y -q podman nftables git git-subtree curl gnupg2 ca-certificates "
                                    + "shadow-utils slirp4netns passt fuse-overlayfs crun skopeo "
                                    + "gcc glibc-devel zlib-devel libstdc++-static unzip")
                    + " && dnf clean all";
        }
        // unzip for the Maven wrapper: without it, mvnw fetches the .tar.gz and refuses it against
        // the .zip's digest.
        return "export DEBIAN_FRONTEND=noninteractive && "
                + retried("the apt lists", "apt-get update -qq")
                + " && "
                + retried(
                        "the packages",
                        "apt-get install -y -qq podman nftables git curl gnupg ca-certificates "
                                + "uidmap slirp4netns passt fuse-overlayfs crun skopeo "
                                + "build-essential zlib1g-dev unzip")
                + " && apt-get clean && rm -rf /var/lib/apt/lists/*";
    }

    // Fetched by digest as an archive that keeps the index's digest, then loaded as the user that
    // will run it and tagged
    // by the name a task asks for: loaded by digest alone it has no name, and a task naming the tag
    // would pull it
    // again - whatever the tag names that day. The fetch goes through the machine's cache, which
    // fills it.
    private static String pulls(List<Image> images) {
        final String tool = "bash " + FETCH_DIR + "/" + IMAGE_TOOL;
        final StringBuilder out = new StringBuilder("install -d -m 0755 " + IMAGE_ARCHIVES + "\n");
        for (final Image image : images) {
            out.append(tool)
                    .append(" fetch ")
                    .append(image.pinned())
                    .append(' ')
                    .append(IMAGE_ARCHIVES)
                    .append("\nchmod -R a+rX ")
                    .append(IMAGE_ARCHIVES)
                    .append("\nsu - ")
                    .append(USER)
                    .append(" -c '")
                    .append(tool)
                    .append(" load ")
                    .append(image.pinned())
                    .append(' ')
                    .append(IMAGE_ARCHIVES)
                    .append(" --tag ")
                    .append(image.name())
                    .append("'\n");
        }
        // The archives are only the way in: the store holds the images, and the snapshot stays
        // small.
        return out.append("rm -rf ").append(IMAGE_ARCHIVES).toString();
    }

    /**
     * Where the machine's image cache listens: loopback only, so it serves this machine's accounts
     * and no one else.
     */
    static final String MIRROR = "127.0.0.1:5000";

    /**
     * Installs the machine's image cache: a registry as a pull-through mirror of {@code docker.io}.
     *
     * <p><strong>Why a leg needs one.</strong> Every account keeps its own image store, so several
     * accounts on one machine would each pull every base image - several times the time, and
     * several times against Docker Hub's limit for anonymous pulls from one address. A mirror named
     * in {@code registries.conf.d} serves all of them, rootless included, and keeps the registry's
     * own digests, so a pin by digest still matches - unlike an image loaded from an archive.
     * Measured on Fedora 44: a second account's pull took 1.3 s against 8.6 s from Docker Hub. A
     * store shared read-only from root was measured too, and cannot be run from by a rootless
     * account.
     *
     * <p>A system service, so it is up after the leg's boot; if it is ever not, podman falls back
     * to Docker Hub. The snapshot's own pulls go through it, which is what ships it filled.
     *
     * @param registry The registry image, by digest.
     * @return A script fragment.
     */
    static String mirror(Image registry) {
        return """
                mkdir -p /var/lib/porelo-mirror
                cat > /etc/systemd/system/porelo-mirror.service <<'UNIT'
                [Unit]
                Description=Porelo image cache: a pull-through mirror of docker.io for every account on this machine
                Wants=network-online.target
                After=network-online.target

                [Service]
                ExecStartPre=-/usr/bin/podman rm -f porelo-mirror
                ExecStart=/usr/bin/podman run --rm --name porelo-mirror -p @MIRROR_ADDRESS@:5000 \
                    -v /var/lib/porelo-mirror:/var/lib/registry:Z \
                    -e REGISTRY_PROXY_REMOTEURL=https://registry-1.docker.io @REGISTRY@
                ExecStop=/usr/bin/podman stop -t 10 porelo-mirror
                Restart=always

                [Install]
                WantedBy=multi-user.target
                UNIT
                systemctl daemon-reload
                systemctl enable --now porelo-mirror.service
                for i in $(seq 1 60); do curl -sf --max-time 5 http://@MIRROR_ADDRESS@/v2/ >/dev/null && break; sleep 1; done
                curl -sf --max-time 5 http://@MIRROR_ADDRESS@/v2/ >/dev/null \
                    || { echo 'the image cache did not come up'; journalctl -u porelo-mirror --no-pager | tail -20; exit 1; }
                mkdir -p /etc/containers/registries.conf.d
                printf '%s\\n' '[[registry]]' 'location = "docker.io"' '' '[[registry.mirror]]' \
                    'location = "@MIRROR_ADDRESS@"' 'insecure = true' > /etc/containers/registries.conf.d/99-porelo-mirror.conf"""
                .replace("@MIRROR_ADDRESS@", MIRROR)
                .replace("@REGISTRY@", registry.pinned());
    }

    // Checked, not assumed: a snapshot whose pulls went round the cache would ship it empty and say
    // nothing.
    private static String cached(List<Image> images) {
        final StringBuilder out = new StringBuilder();
        for (final Image image : images) {
            final String repository =
                    image.name().replaceFirst("^docker\\.io/", "").replaceFirst(":[^/:]*$", "");
            out.append("curl -sf --max-time 30 http://")
                    .append(MIRROR)
                    .append("/v2/_catalog | grep -q '\"")
                    .append(repository)
                    .append("\"' || { echo 'the image cache holds no ")
                    .append(repository)
                    .append("'; exit 1; }\n");
        }
        return out.toString().strip();
    }

    /** What a fresh machine is turned into. Placeholders rather than positional arguments. */
    private static final String TEMPLATE =
            """
            set -eu
            @FETCH_TOOLS@
            # The distribution's sources point at the shared mirror lists before the first package call.
            bash @FETCH_DIR@/porelo-packages.sh mirrors "$(. /etc/os-release && echo "$ID-$VERSION_ID")"
            @PACKAGES@
            bash -c '. @FETCH_DIR@/pinned.sh && pinned_fetch "$@"' fetch @DOWNLOAD@ @SHA256@ /tmp/graalvm.tar.gz
            mkdir -p @GRAALVM@
            tar -xzf /tmp/graalvm.tar.gz -C @GRAALVM@ --strip-components=1
            rm -f /tmp/graalvm.tar.gz
            # Nothing that updates packages in the background. A build is timed, and a machine
            # that decides to fetch security updates five minutes after boot spends a leg's CPU
            # on something nobody asked for. Measured: the same hello-world native image took
            # 7m38s on one boot and 1m08s on the next, same snapshot and same server type.
            systemctl disable --now unattended-upgrades apt-daily.timer apt-daily-upgrade.timer \
                dnf-makecache.timer dnf5-makecache.timer >/dev/null 2>&1 || true
            id -u @USER@ >/dev/null 2>&1 || useradd -m -s /bin/bash @USER@
            loginctl enable-linger @USER@
            install -d -m 0700 -o @USER@ -g @USER@ /home/@USER@/.ssh
            install -m 0600 -o @USER@ -g @USER@ /root/.ssh/authorized_keys \\
                /home/@USER@/.ssh/authorized_keys
            # The machine's image cache first, so that the pulls below go through it and fill it.
            @MIRROR@
            # Loaded as the user that will run them: rootless podman keeps its own store.
            @PULLS@
            @CACHED@
            echo '### prepared'
            df -h / | tail -1
            @GRAALVM@/bin/java --version | head -1
            su - @USER@ -c 'podman images'
            """;
}
