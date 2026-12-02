package org.fuin.porelo.machines;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Building the images a test leg boots from.
 *
 * <p><strong>Why this exists at all.</strong> The images it replaces were made by hand and the
 * recipe was written down nowhere - the code that used them said "build one with the snapshot
 * provisioner" and no such thing was in the repository. An image nobody can rebuild is one nobody
 * can change, and it quietly decides things: the first pair were taken on a 320 GB machine to hold
 * 1.6 GB of content, and a snapshot only restores onto a disk at least as big as the one it came
 * from, so every leg had to rent the one server type big enough - at 0.1114 EUR/h against 0.0136
 * for one that does the work in about the same money.
 *
 * <p><strong>What is in one, and why.</strong> Only what a leg cannot install for itself in less
 * time than booting costs: the JDK it builds with, the C toolchain that JDK links against, the
 * container runtime and the pieces rootless podman needs, an unprivileged {@code build} user that
 * lingers so a user systemd session survives, and the two base images every task starts from.
 * Porelo itself is deliberately absent - building it is what a leg is for.
 */
public final class Snapshots {

    /**
     * What a renewal did.
     *
     * @param built Whether a snapshot was built, and the older ones pruned.
     * @param inputs What it was judged by, as {@link #inputs(String)} names it.
     */
    record Renewal(boolean built, String inputs) {}

    /** Builds one snapshot, as the build this class runs does; tests record instead of renting. */
    @FunctionalInterface
    interface Builder {

        /**
         * Builds it.
         *
         * @param machines Where the machine comes from.
         * @param os The system.
         * @param kind The kind of machine.
         * @param types Providers to ask instead of the kind's own.
         * @param credential The login key.
         * @param archive The tree to build once, or {@code null}.
         * @param musl The musl installer.
         * @return The image's id.
         * @throws IOException If a step failed.
         */
        long build(
                Machines machines,
                String os,
                Kind kind,
                List<String> types,
                Credential credential,
                java.nio.file.@Nullable Path archive,
                String musl)
                throws IOException;
    }

    /**
     * Makes the newest snapshot of a system current: when asked to keep a current one, nothing is
     * rented if the newest was made from these inputs; otherwise one is built and the older ones
     * are pruned, keeping it.
     *
     * @param machines Where the machine comes from.
     * @param os The system.
     * @param types Providers to ask instead of the kind's own.
     * @param credential The login key.
     * @param repo The working tree to build once, or {@code null}.
     * @param unlessCurrent Whether a current snapshot is kept.
     * @return What was done.
     * @throws IOException If a step failed.
     */
    static Renewal renew(
            Machines machines,
            String os,
            List<String> types,
            Credential credential,
            java.nio.file.@Nullable Path repo,
            boolean unlessCurrent)
            throws IOException {
        return renew(machines, os, types, credential, repo, unlessCurrent, Snapshots::build);
    }

    /**
     * Makes the newest snapshot current with the given builder.
     *
     * @param machines Where the machine comes from.
     * @param os The system.
     * @param types Providers to ask instead of the kind's own.
     * @param credential The login key.
     * @param repo The working tree to build once, or {@code null}.
     * @param unlessCurrent Whether a current snapshot is kept.
     * @param builder What builds one.
     * @return What was done.
     * @throws IOException If a step failed.
     */
    static Renewal renew(
            Machines machines,
            String os,
            List<String> types,
            Credential credential,
            java.nio.file.@Nullable Path repo,
            boolean unlessCurrent,
            Builder builder)
            throws IOException {
        // The toolchain comes with this tooling, so a snapshot has it whether or not a checkout
        // proves it.
        final String musl = muslInstaller();
        final java.nio.file.Path archive = repo == null ? null : archiveOf(repo);
        // Asked before anything is rented: a snapshot already made from what this one would be
        // made from is the image a leg boots, and building it again only bills.
        final String inputs = inputs(os);
        if (unlessCurrent && current(machines, os, inputs)) {
            return new Renewal(false, inputs);
        }
        final long taken =
                builder.build(machines, os, Kind.AMD64_SNAPSHOT, types, credential, archive, musl);
        machines.pruneSnapshots(os, taken);
        return new Renewal(true, inputs);
    }

    /**
     * Returns a tar of what is checked out.
     *
     * <p>{@code git archive} of the working tree rather than a clone: it sends exactly what is
     * here, which is what somebody testing a change needs.
     *
     * @param root The repository.
     * @return A temporary tar, which the caller may leave for the system to clean up.
     * @throws IOException If it cannot be made.
     */
    private static java.nio.file.Path archiveOf(java.nio.file.Path root) throws IOException {
        final java.nio.file.Path archive =
                java.nio.file.Files.createTempFile("porelo-tree", ".tar");
        final Process tar =
                new ProcessBuilder("git", "archive", "--format=tar", "HEAD")
                        .directory(root.toFile())
                        .redirectOutput(archive.toFile())
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
        try {
            if (tar.waitFor() != 0) {
                throw new IOException("could not archive the working tree at " + root);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted archiving the working tree", ex);
        }
        return archive;
    }

    /** Which stock image each operating system starts from. */
    private static final Map<String, String> STOCK =
            Map.of(
                    "ubuntu", "ubuntu-26.04",
                    "fedora", "fedora-44");

    /** The unprivileged user a leg connects as. */
    private static final String USER = "build";

    /** Where the JDK goes, because that is where the remote build looks for it. */
    private static final String GRAALVM_HOME = "/opt/graalvm";

    /**
     * Swap for that one build: a snapshot keeps a small disk only on a small machine, whose memory
     * the native image has outgrown. Written, not allocated, since a file system may refuse holes.
     */
    static final String SWAP_ON =
            "dd if=/dev/zero of=/swap.prepare bs=1M count=4096 status=none "
                    + "&& chmod 600 /swap.prepare && mkswap /swap.prepare >/dev/null "
                    + "&& swapon /swap.prepare";

    /** The swap gone again, so the image holds none of it. */
    static final String SWAP_OFF = "swapoff /swap.prepare && rm -f /swap.prepare";

    /**
     * How the product is built once to prove an image can: every module the legs build, on the JVM,
     * which fills the repository with what they need, then one native image, the stub agent's,
     * which proves GraalVM, its toolchain and the native plugins work here. All seven images took
     * about 11 minutes each on the snapshot's machine (2 CPUs, 3.8 GB, swapping), and the step's 60
     * minutes ended both snapshots of 7b37e81; the legs build the images on machines of their own.
     * The JVM part is the tree's own {@code ci/leg-build.sh}, its native profile switched off, so a
     * regrouping there needs no release here; a tree from before the script gets the module list it
     * had, with the app where that tree keeps it. Shell, run from the checkout with the JDK on the
     * PATH; no single quote, since it is passed inside one.
     */
    static final String TREE_BUILD =
            "export NATIVE_IMAGE_OPTIONS=-J-Xmx5g; "
                    // Maven reads MAVEN_ARGS before the script's own arguments; a profile switched
                    // off stays off whatever else asks for it.
                    + "if [ -f ci/leg-build.sh ]; then MAVEN_ARGS=-P!native sh ci/leg-build.sh; "
                    // porelo's settings.xml, where the build tooling's snapshots come from.
                    + "else ./mvnw -B -s settings.xml -DskipTests package "
                    + "-pl $(test -d apps/app && echo apps/app || echo app),daemon,hooks,agents/stub"
                    + "$(test -d builds/stub && echo ,builds/stub) -am; fi"
                    + " && ./mvnw -B -s settings.xml -Pnative -DskipTests -Dspotless.check.skip=true"
                    + " package -pl agents/stub -am";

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
     * @param graalvmWindowsUrl where the same release's Windows x64 zip is downloaded
     * @param graalvmWindowsSha256 that zip's digest
     * @param images the base images, pulled once here rather than per run
     * @param registry the image the machine's pull-through cache of {@code docker.io} runs
     */
    record Contents(
            String graalvmVersion,
            String graalvmUrl,
            String graalvmSha256,
            String graalvmWindowsUrl,
            String graalvmWindowsSha256,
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
            try (java.io.InputStream in = Snapshots.class.getResourceAsStream(RESOURCE)) {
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
            final String windowsUrl = address(values, "graalvm.windows.url");
            final String windowsSha256 = digest(values, "graalvm.windows.sha256");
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
                    windowsUrl,
                    windowsSha256,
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

    private Snapshots() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Builds a snapshot requested by kind.
     *
     * @param machines The configured source.
     * @param os The operating system.
     * @param kind The capacity and lifecycle.
     * @param credential The connection key.
     * @return The snapshot id.
     * @throws IOException If any build step fails.
     */
    public static long build(Machines machines, String os, Kind kind, Credential credential)
            throws IOException {
        return build(machines, os, kind, credential, null, null);
    }

    /**
     * Builds and optionally proves a snapshot requested by kind.
     *
     * @param machines The configured source.
     * @param os The operating system.
     * @param kind The capacity and lifecycle.
     * @param credential The key.
     * @param archive The product checkout to build, or null.
     * @param musl The toolchain installer, or null.
     * @return The snapshot id.
     * @throws IOException If any build step fails.
     */
    public static long build(
            Machines machines,
            String os,
            Kind kind,
            Credential credential,
            java.nio.file.@Nullable Path archive,
            @Nullable String musl)
            throws IOException {
        return build(machines, os, kind, List.of(), credential, archive, musl);
    }

    static long build(
            Machines machines,
            String os,
            Kind kind,
            List<String> providerOverride,
            Credential credential,
            java.nio.file.@Nullable Path archive,
            @Nullable String musl)
            throws IOException {
        return build(
                machines, os, kind, providerOverride, credential, archive, musl, Waiting.SYSTEM);
    }

    /**
     * Builds a snapshot, its proof build looked at by the given clock.
     *
     * @param machines Where the machine comes from.
     * @param os The system.
     * @param kind The kind of machine.
     * @param providerOverride Providers to ask instead of the kind's own.
     * @param credential The login key.
     * @param archive The tree to build once, or {@code null}.
     * @param musl The musl installer, or {@code null}.
     * @param waiting The clock and the pause between looks at the proof build.
     * @return The image's id.
     * @throws IOException If a step failed.
     */
    static long build(
            Machines machines,
            String os,
            Kind kind,
            List<String> providerOverride,
            Credential credential,
            java.nio.file.@Nullable Path archive,
            @Nullable String musl,
            Waiting waiting)
            throws IOException {
        if (kind != Kind.AMD64_SNAPSHOT) {
            throw new IllegalArgumentException(
                    "Snapshot provisioning needs amd64-snapshot; reusable kinds cannot supply a boot image.");
        }
        final String stock = STOCK.get(os);
        if (stock == null) {
            throw new IOException("No stock image for '" + os + "'. Known: " + STOCK.keySet());
        }
        final String stamp =
                DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                        .format(ZonedDateTime.now(ZoneOffset.UTC));
        final String description = "porelo-ci " + stock + " " + stamp;

        // root, because this is the machine being prepared rather than one being used.
        final Spec spec =
                new Spec(
                        "porelo-snapshot-" + os + "-" + stamp,
                        os,
                        kind,
                        "root",
                        credential,
                        false,
                        1,
                        providerOverride);
        try (Lease lease = machines.acquireFromStock(spec, stock)) {
            lease.awaitSsh();
            System.out.println("preparing " + os);
            final Ssh.Output prepared = lease.ssh().run(lease.asRoot(recipe(os)));
            if (prepared.status() != 0) {
                throw new IOException("could not prepare " + os + ": " + prepared.all());
            }
            System.out.println(prepared.out().strip());
            if (musl != null) {
                System.out.println("installing the musl toolchain");
                run(lease, "cat > /tmp/install-musl.sh && chmod +x /tmp/install-musl.sh", musl);
                run(lease, "su - " + USER + " -c 'bash /tmp/install-musl.sh'", null);
            }
            if ("fedora".equals(os)) {
                // The stock Fedora image ships SELinux permissive. Everything above was installed
                // in that state, so the relabel is not optional - and a relabel needs a reboot.
                System.out.println("turning SELinux on, and relabelling");
                run(
                        lease,
                        "sed -i 's/^SELINUX=.*/SELINUX=enforcing/' /etc/selinux/config "
                                + "&& touch /.autorelabel",
                        null);
                lease.restart();
                run(lease, "getenforce | grep -qx Enforcing", null);
            }
            if (archive != null) {
                System.out.println("building the product once, to prove this image can");
                lease.ssh().upload(archive, "/tmp/tree.tar");
                run(lease, SWAP_ON, null);
                run(
                        lease,
                        "su - "
                                + USER
                                + " -c 'rm -rf ~/porelo && mkdir -p ~/porelo "
                                + "&& tar -x -C ~/porelo -f /tmp/tree.tar'",
                        null);
                proofBuild(
                        lease,
                        "su - "
                                + USER
                                + " -c 'cd ~/porelo && "
                                + "export JAVA_HOME="
                                + GRAALVM_HOME
                                + " GRAALVM_HOME="
                                + GRAALVM_HOME
                                + " PATH="
                                + GRAALVM_HOME
                                + "/bin:$PATH && "
                                + TREE_BUILD
                                + "'",
                        PROOF_LIMIT,
                        waiting);
                run(lease, SWAP_OFF, null);
                if ("fedora".equals(os)) {
                    // Compiled here rather than shipped compiled - a .pp is tied to the policy
                    // version of the machine that built it - and while the checkout is still there.
                    // Without porelo_socket a task is denied connectto on its own vault socket, the
                    // denial is dontaudit'ed, and it presents as an agent that cannot authenticate
                    // with nothing in the audit log.
                    System.out.println("loading Porelo's SELinux policy");
                    run(
                            lease,
                            "cd /home/"
                                    + USER
                                    + "/porelo "
                                    + "&& bash selinux/install-selinux-policy.sh",
                            null);
                    run(lease, "semodule -l | grep -qx porelo_socket", null);
                }
                // The tree goes, the dependencies stay: what a leg wants is a warm repository, not
                // somebody else's checkout.
                run(lease, "su - " + USER + " -c 'rm -rf ~/porelo' && rm -f /tmp/tree.tar", null);
            }
            // Stopped first: an image of a running machine is a picture of a half-written disk.
            System.out.println("stopping and taking the image");
            machines.shutdown(lease.id());
            final long image = machines.snapshot(lease.id(), description, os, inputs(os));
            System.out.println("snapshot " + image + ": " + description);
            return image;
        }
    }

    /**
     * How long the proof build may take: the step has 60 minutes, about 5 go before the build and
     * up to 15 after it, to the policy, the shutdown and the image. Fedora's first build of 46f0cde
     * said nothing for 56 minutes after it began, and the step's own timeout ended it. The JVM
     * build and the one image are expected in about 20 minutes: the JVM part reached the first
     * image in 3 minutes and the stub's image took 4 in 7b37e81's run, so 40 leave twice that.
     */
    static final Duration PROOF_LIMIT = Duration.ofMinutes(40);

    /** How often the proof build is looked at. */
    static final Duration PROOF_LOOK = Duration.ofSeconds(30);

    /** How often a look says the build is still where it was. */
    static final Duration PROOF_STILL = Duration.ofMinutes(5);

    /** What the proof build writes, on the machine. */
    static final String PROOF_LOG = "/tmp/proof-build.log";

    /** Its exit status, written once it has ended. */
    static final String PROOF_STATUS = "/tmp/proof-build.status";

    /** Where it stands: Maven's module, and native-image's stage. */
    static final String PROOF_WHERE =
            "tr -d '\\r' 2>/dev/null < "
                    + PROOF_LOG
                    + " | sed 's/\\x1b\\[[0-9;]*m//g'"
                    + " | grep -aE '^\\[INFO\\] Building [^ :]+ .*\\[[0-9]+/[0-9]+\\]$|^\\[[0-9]+/[0-9]+\\] '"
                    + " | tail -n 1";

    /** How long one look may take before it counts as no answer. */
    static final Duration PROOF_ANSWER = Duration.ofSeconds(30);

    /** What the machine shows when the build ran out of time: the log's end, load, memory, AVCs. */
    static final String PROOF_STATE =
            "tail -n 60 "
                    + PROOF_LOG
                    + "; echo '--- load, memory'; uptime; free -m"
                    + "; echo '--- busiest'; ps -eo pid,etimes,pcpu,rss,args --sort=-pcpu | head -n 8"
                    + "; echo '--- SELinux denials'; ausearch -m avc -ts today 2>/dev/null | tail -n 20"
                    + "; true";

    /**
     * Runs the proof build apart from the connection, saying where it stands, and stops at the
     * limit with what the machine shows rather than at the step's timeout with nothing.
     *
     * @param lease The machine.
     * @param build The build, a shell command run as root.
     * @param limit How long it may take.
     * @param waiting The clock and the pause between looks.
     * @throws IOException If it failed, or ran past the limit.
     */
    static void proofBuild(Lease lease, String build, Duration limit, Waiting waiting)
            throws IOException {
        run(
                lease,
                "rm -f " + PROOF_LOG + " " + PROOF_STATUS + " && cat > /tmp/proof-build.sh",
                build
                        + "\necho $? > "
                        + PROOF_STATUS
                        + ".part && mv "
                        + PROOF_STATUS
                        + ".part "
                        + PROOF_STATUS
                        + "\n");
        run(
                lease,
                "setsid nohup sh /tmp/proof-build.sh > " + PROOF_LOG + " 2>&1 < /dev/null &",
                null);
        final Instant began = waiting.now();
        @Nullable String where = null;
        Instant said = began;
        while (true) {
            final @Nullable String answer =
                    answered(
                            lease,
                            "cat " + PROOF_STATUS + " 2>/dev/null; echo '|'; " + PROOF_WHERE);
            final Duration taken = Duration.between(began, waiting.now());
            if (answer == null) {
                // A machine that thrashes, or a dropped connection, is no reason to stop looking:
                // the limit still holds, and the build goes on apart from the connection.
                System.out.println(taken.toMinutes() + " min: the machine did not answer");
                if (taken.compareTo(limit) >= 0) {
                    throw new IOException(
                            "the proof build ran past "
                                    + limit.toMinutes()
                                    + " min, and the machine no longer answered");
                }
                pause(waiting);
                continue;
            }
            final String[] look = answer.split("\\|", 2);
            final String status = look[0].strip();
            final String now = look.length > 1 ? look[1].strip() : "";
            if (!status.isEmpty()) {
                if ("0".equals(status)) {
                    System.out.println("the proof build ended after " + taken.toMinutes() + " min");
                    return;
                }
                throw new IOException(
                        "the proof build failed with exit "
                                + status
                                + " after "
                                + taken.toMinutes()
                                + " min:\n"
                                + said(answered(lease, "tail -n 60 " + PROOF_LOG)));
            }
            if (!now.equals(where)
                    || Duration.between(said, waiting.now()).compareTo(PROOF_STILL) >= 0) {
                System.out.println(
                        taken.toMinutes()
                                + " min: "
                                + (now.isEmpty() ? "resolving, nothing built yet" : now));
                where = now;
                said = waiting.now();
            }
            if (taken.compareTo(limit) >= 0) {
                throw new IOException(
                        "the proof build ran past "
                                + limit.toMinutes()
                                + " min, at: "
                                + (now.isEmpty() ? "nothing built yet" : now)
                                + "\n"
                                + said(answered(lease, PROOF_STATE)));
            }
            pause(waiting);
        }
    }

    /** What a look answered, or that it did not. */
    private static String said(@Nullable String answer) {
        return answer == null
                ? "(the machine did not answer within " + PROOF_ANSWER.toSeconds() + " s)"
                : answer;
    }

    /**
     * Runs one look at the machine, bounded: an ssh call that hangs or fails is no answer.
     *
     * @param lease The machine.
     * @param command What to run, as root.
     * @return What it wrote, or {@code null} without an answer in time.
     * @throws IOException If the wait is interrupted.
     */
    private static @Nullable String answered(Lease lease, String command) throws IOException {
        final java.util.concurrent.FutureTask<Ssh.Output> look =
                new java.util.concurrent.FutureTask<>(() -> lease.ssh().run(lease.asRoot(command)));
        Thread.ofVirtual().start(look);
        try {
            return look.get(PROOF_ANSWER.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
                    .all();
        } catch (java.util.concurrent.ExecutionException
                | java.util.concurrent.TimeoutException ex) {
            look.cancel(true);
            return null;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted waiting for the proof build", ex);
        }
    }

    /** The pause between two looks. */
    private static void pause(Waiting waiting) throws IOException {
        try {
            waiting.sleep(PROOF_LOOK);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted waiting for the proof build", ex);
        }
    }

    /**
     * Runs one step, and stops the build when it fails.
     *
     * @param lease The machine.
     * @param command What to run.
     * @param stdin What to feed it, or {@code null}.
     * @throws IOException If the step failed.
     */
    private static void run(Lease lease, String command, @Nullable String stdin)
            throws IOException {
        final Ssh.Output out = lease.ssh().run(lease.asRoot(command), stdin);
        if (out.status() != 0) {
            throw new IOException("preparing the image failed at: " + command + "\n" + out.all());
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
    public static String muslInstaller() {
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
        try (java.io.InputStream in = Snapshots.class.getResourceAsStream(name)) {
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
                            "dnf install -y -q podman nftables git curl gnupg2 ca-certificates "
                                    + "shadow-utils slirp4netns passt fuse-overlayfs crun dnsmasq skopeo "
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
                                + "uidmap slirp4netns passt fuse-overlayfs crun dnsmasq-base skopeo "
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
            # Not merely present: a dnsmasq without nftset support opens nothing while
            # resolving everything, which is a firewall that answers every question and admits
            # nobody - and it fails as a task that cannot reach a host the project declared.
            dnsmasq --version | head -1
            dnsmasq --version | grep -q nftset || { echo 'dnsmasq has no nftset support'; exit 1; }
            echo '### prepared'
            df -h / | tail -1
            @GRAALVM@/bin/java --version | head -1
            su - @USER@ -c 'podman images'
            """;
}
