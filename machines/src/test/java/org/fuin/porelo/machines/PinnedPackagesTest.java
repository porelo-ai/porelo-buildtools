package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@code .github/actions/porelo-fetch/porelo-packages.sh}: pinned packages installed
 * through the shared mirror lists and a cache that is checked against its own list.
 *
 * <p>apt-get, apt-cache, dpkg-query, dnf, rpm, sudo and id are stand-ins on the PATH that log each
 * call and answer from files the test writes, so what is observed is the script's own choices. The
 * files of /etc go under a folder of the test through {@code PORELO_PACKAGES_ROOT}, written by the
 * stand-in sudo as the script asks.
 */
@Tag("integration")
class PinnedPackagesTest {

    private static final Path SHARED = Path.of("../.github/actions/porelo-fetch");

    @TempDir Path dir;

    // Prevents the sources of another release or distribution from being written onto a machine.
    @Test
    void refusesAnotherDistributionThanTheMachinesBeforeAnyCall() throws Exception {
        machine("ubuntu", "24.04", "noble");

        for (final List<String> args :
                List.of(
                        List.of("install", "ubuntu-22.04", "foo=1.0"),
                        List.of("install", "debian-13", "foo=1.0"),
                        List.of("mirrors", "debian-13"),
                        List.of("download", "fedora-41", "foo=1.0"),
                        List.of("install", "ubuntu-20.04", "foo=1.0"),
                        List.of("mirrors", "ubuntu-24.04;echo marker"))) {
            final Ran ran = run(args.toArray(String[]::new));

            assertThat(ran.exit()).as(args + "\n" + ran.out()).isNotZero();
            assertThat(ran.out()).as(args.toString()).contains("porelo-packages:");
            assertThat(calls()).as("nothing was called for " + args).isEmpty();
            assertThat(dir.resolve("root")).as("nothing was written for " + args).doesNotExist();
        }
        assertThat(run("install", "ubuntu-22.04", "foo=1.0").out())
                .contains("this machine is ubuntu-24.04, not ubuntu-22.04");
    }

    // Prevents a star, an option or a missing version from reaching the package manager as
    // something other than one exact package.
    @Test
    void refusesWhatIsNoPinBeforeAnyCall() throws Exception {
        machine("ubuntu", "24.04", "noble");

        for (final String pin :
                List.of(
                        "foo=*",
                        "foo=1.*",
                        "foo",
                        "foo=",
                        "=1.0",
                        "-oAPT::Get::x=1.0",
                        "--reinstall=1.0",
                        "foo=-1.0",
                        "foo=1.0;echo marker",
                        "foo=1.0 bar=2.0",
                        "foo/noble=1.0",
                        "")) {
            final Ran ran = run("install", "ubuntu-24.04", pin);

            assertThat(ran.exit()).as("'" + pin + "'\n" + ran.out()).isNotZero();
            assertThat(ran.out()).as(pin).contains("is no <name>=<version>");
            assertThat(calls()).as("nothing was called for '" + pin + "'").isEmpty();
            assertThat(dir.resolve("root")).as("nothing was written").doesNotExist();
        }
        final Ran none = run("install", "ubuntu-24.04");
        assertThat(none.exit()).isNotZero();
        assertThat(none.out()).contains("no package is named");
        assertThat(calls()).isEmpty();
    }

    // Prevents a list one version behind from installing whatever the index serves instead, or
    // from installing some of the pins before the others are found stale.
    @Test
    void failsNamingEachPinTheIndexDoesNotNameAndInstallsNothing() throws Exception {
        machine("ubuntu", "24.04", "noble");
        index("foo", "1.1");
        index("bar", "2.0");

        final Ran ran = run("install", "ubuntu-24.04", "foo=1.0", "bar=2.0", "baz=3.0");

        assertThat(ran.exit()).as(ran.out()).isNotZero();
        assertThat(ran.out())
                .contains("the index no longer names foo=1.0; it serves 1.1")
                .contains("the index no longer names baz=3.0; it serves no version of it")
                .doesNotContain("names bar=2.0")
                .contains("nothing was installed");
        assertThat(calls())
                .as("the index was read, and nothing was fetched or installed")
                .anyMatch(call -> call.startsWith("apt-get update"))
                .noneMatch(call -> call.startsWith("apt-get install"));
        assertThat(dir.resolve("installed")).doesNotExist();
        assertThat(dir.resolve("cache")).as("no cache was made of a stale list").doesNotExist();
    }

    // Prevents an install from reaching a mirror before the sources name the shared lists, and a
    // miss from leaving the cache without what was installed.
    @Test
    void setsTheSourcesFirstThenFillsTheCacheAndInstallsOnAMiss() throws Exception {
        machine("ubuntu", "24.04", "noble");
        index("foo", "1.0");
        index("bar", "2.0");

        final Ran ran = run("install", "ubuntu-24.04", "foo=1.0", "bar=2.0");

        assertThat(ran.exit()).as(ran.out()).isZero();
        final List<String> calls = calls();
        assertThat(
                        calls.indexOf(
                                calls.stream()
                                        .filter(c -> c.contains("sources.list.d"))
                                        .findFirst()
                                        .orElseThrow()))
                .as("the sources are written before the index is read")
                .isLessThan(calls.indexOf("apt-get update -qq -o APT::Update::Error-Mode=any"));
        assertThat(installed()).containsExactlyInAnyOrder("foo=1.0", "bar=2.0");
        assertThat(cached()).as("the cache holds the packages and its list").hasSize(3);
    }

    // Prevents a mirror outage, or a changed index, from reaching an install whose cache is full.
    @Test
    void installsFromAFilledCacheWithTheIndexAndTheMirrorsOutOfReach() throws Exception {
        machine("ubuntu", "24.04", "noble");
        index("foo", "1.0");
        assertThat(run("download", "ubuntu-24.04", "foo=1.0").exit()).isZero();
        Files.delete(dir.resolve("calls"));
        // Each of these fails the run if it is asked for.
        Files.createFile(dir.resolve("index-down"));
        Files.createFile(dir.resolve("fail-download"));
        Files.delete(dir.resolve("index/foo"));

        final Ran ran = run("install", "ubuntu-24.04", "foo=1.0");

        assertThat(ran.exit()).as(ran.out()).isZero();
        assertThat(installed()).containsExactly("foo=1.0");
        assertThat(calls())
                .as("no index and no mirror was asked, and no source was written")
                .noneMatch(call -> call.startsWith("apt-cache"))
                .noneMatch(call -> call.startsWith("apt-get update"))
                .noneMatch(call -> call.contains("--download-only"))
                .noneMatch(call -> call.contains("install -D"));
        assertThat(calls())
                .as("the install reads no source and no list")
                .anyMatch(
                        call ->
                                call.contains("apt-get install")
                                        && call.contains("Dir::Etc::sourcelist=/dev/null"));
    }

    // Prevents a package whose bytes changed in the cache from being installed on the strength of
    // the cache's name.
    @Test
    void doesNotInstallAFileTheCacheListNamesWithOtherBytes() throws Exception {
        final Path deb = filledCache();
        Files.writeString(deb, "evil=9.9\n");

        final Ran ran = run("install", "ubuntu-24.04", "foo=1.0");

        assertThat(ran.exit()).as(ran.out()).isNotZero();
        assertThat(ran.out()).contains("FAILED").contains("fetching again");
        assertThat(dir.resolve("installed")).as("nothing was installed").doesNotExist();
    }

    // Prevents a file somebody added to the cache from being installed with the rest.
    @Test
    void doesNotInstallAFileTheCacheListDoesNotName() throws Exception {
        final Path deb = filledCache();
        final String listed = deb.getFileName().toString();
        for (final String added :
                List.of("extra.deb", listed.substring(0, listed.length() - ".deb".length()), "x")) {
            final Path file = deb.resolveSibling(added);
            Files.writeString(file, "evil=9.9\n");

            final Ran ran = run("install", "ubuntu-24.04", "foo=1.0");

            assertThat(ran.exit()).as(added + "\n" + ran.out()).isNotZero();
            assertThat(ran.out()).as(added).contains("fetching again");
            assertThat(dir.resolve("installed"))
                    .as("nothing was installed: " + added)
                    .doesNotExist();
            Files.delete(file);
        }
    }

    // Prevents a link in the cache from reaching a file the cache's list never covered.
    @Test
    void doesNotInstallThroughALinkInTheCache() throws Exception {
        final Path deb = filledCache();
        final Path outside = dir.resolve("outside.deb");
        // The same bytes, so that only the link itself is refused, never a digest.
        Files.move(deb, outside);
        Files.createSymbolicLink(deb, outside);

        final Ran ran = run("install", "ubuntu-24.04", "foo=1.0");

        assertThat(ran.exit()).as(ran.out()).isNotZero();
        assertThat(dir.resolve("installed")).as("nothing was installed").doesNotExist();
    }

    // Prevents a mirror list that its user can change, and a machine's own other sources lost.
    @Test
    void writesTheMirrorListsAsRootAndKeepsTheLinesThatAreNotTheDistributions() throws Exception {
        machine("ubuntu", "24.04", "noble");
        final Path sources = dir.resolve("root/etc/apt/sources.list");
        Files.createDirectories(sources.getParent());
        Files.writeString(
                sources,
                """
                deb http://archive.ubuntu.com/ubuntu noble main
                deb-src http://azure.archive.ubuntu.com/ubuntu noble main
                deb [arch=amd64] http://security.ubuntu.com/ubuntu noble-security main
                deb http://deb.example.test/own stable main
                # http://archive.ubuntu.com/ubuntu stays, as a comment
                """);

        final Ran ran = run("mirrors", "ubuntu-24.04");

        assertThat(ran.exit()).as(ran.out()).isZero();
        assertThat(Files.readString(sources))
                .contains("deb http://deb.example.test/own stable main")
                .contains("# http://archive.ubuntu.com/ubuntu stays, as a comment")
                .doesNotContain("deb http://archive.ubuntu.com")
                .doesNotContain("azure.archive")
                .doesNotContain("security.ubuntu.com");
        assertThat(Files.readString(dir.resolve("root/etc/apt/porelo-mirrors/ubuntu.list")))
                .isEqualTo(Files.readString(dir.resolve("fetch/mirrors/ubuntu.list")));
        assertThat(Files.readString(dir.resolve("root/etc/apt/sources.list.d/ubuntu.sources")))
                .contains("URIs: mirror+file:/etc/apt/porelo-mirrors/ubuntu.list")
                .contains("Suites: noble noble-updates noble-security")
                .contains("Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg");
        assertThat(Files.readString(dir.resolve("root/etc/apt/apt.conf.d/80porelo-fetch")))
                .contains("Acquire::http::Timeout \"30\"")
                .contains("Acquire::Retries \"2\"");
        for (final String written :
                List.of(
                        "root/etc/apt/porelo-mirrors/ubuntu.list",
                        "root/etc/apt/sources.list.d/ubuntu.sources",
                        "root/etc/apt/apt.conf.d/80porelo-fetch",
                        "root/etc/apt/sources.list")) {
            assertThat(calls())
                    .as(written + " is written by root")
                    .anyMatch(
                            call ->
                                    call.startsWith("sudo install -D -m 0644 ")
                                            && call.endsWith(" " + dir.resolve(written)));
        }
        assertThat(calls())
                .as("nothing but the sources was touched")
                .noneMatch(c -> c.startsWith("apt-get"));
    }

    // Prevents an arm64 machine from being pointed at an archive that serves x86-64 alone.
    @Test
    void onArm64UbuntuTakesThePortsListAndFedoraItsOwnPaths() throws Exception {
        machine("ubuntu", "24.04", "noble");
        uname("aarch64");

        final Ran ubuntu = run("mirrors", "ubuntu-24.04");

        assertThat(ubuntu.exit()).as(ubuntu.out()).isZero();
        assertThat(Files.readString(dir.resolve("root/etc/apt/porelo-mirrors/ubuntu-arm64.list")))
                .isEqualTo(Files.readString(dir.resolve("fetch/mirrors/ubuntu-arm64.list")));
        assertThat(dir.resolve("root/etc/apt/porelo-mirrors/ubuntu.list")).doesNotExist();
        assertThat(Files.readString(dir.resolve("root/etc/apt/sources.list.d/ubuntu.sources")))
                .contains("URIs: mirror+file:/etc/apt/porelo-mirrors/ubuntu-arm64.list");

        machine("fedora", "41", "");
        uname("aarch64");
        final Ran fedora = run("mirrors", "fedora-41");

        assertThat(fedora.exit()).as(fedora.out()).isZero();
        assertThat(Files.readAllLines(dir.resolve("root/etc/dnf/porelo-mirrors/fedora.list")))
                .isNotEmpty()
                .allSatisfy(
                        line -> assertThat(line).endsWith("/releases/41/Everything/aarch64/os/"));
        assertThat(Files.readAllLines(dir.resolve("root/etc/dnf/porelo-mirrors/updates.list")))
                .isNotEmpty()
                .allSatisfy(line -> assertThat(line).endsWith("/updates/41/Everything/aarch64/"));
        assertThat(Files.readString(dir.resolve("root/etc/yum.repos.d/porelo-fetch.repo")))
                .contains("RPM-GPG-KEY-fedora-41-aarch64")
                .doesNotContain("x86_64");
    }

    // Prevents packages of one processor from being restored for the other, and every x86-64 cache
    // from being fetched anew because of a list that processor never reads.
    @Test
    void theCacheIsNamedForArm64AndX8664sNameIgnoresTheArm64List() throws Exception {
        machine("ubuntu", "24.04", "noble");
        final String x64 = run("key", "ubuntu-24.04", "foo=1.0").out().strip();
        list("ubuntu-arm64", "http://127.0.0.1:3/");

        assertThat(run("key", "ubuntu-24.04", "foo=1.0").out().strip()).isEqualTo(x64);
        assertThat(x64).matches("ubuntu-24\\.04-[0-9a-f]{32}");
        uname("aarch64");
        assertThat(run("key", "ubuntu-24.04", "foo=1.0").out().strip())
                .matches("ubuntu-24\\.04-arm64-[0-9a-f]{32}");
    }

    // Prevents a processor without lists from being given another one's packages.
    @Test
    void refusesAProcessorThatIsNeitherBeforeAnyCall() throws Exception {
        machine("ubuntu", "24.04", "noble");
        uname("riscv64");

        final Ran ran = run("install", "ubuntu-24.04", "foo=1.0");

        assertThat(ran.exit()).as(ran.out()).isNotZero();
        assertThat(ran.out()).contains("not riscv64");
        assertThat(calls()).isEmpty();
    }

    // Prevents Debian's security archive from being left out, or its sources from naming Ubuntu's.
    @Test
    void writesDebiansSourcesAndItsSecurityListAsRoot() throws Exception {
        machine("debian", "13", "trixie");

        final Ran ran = run("mirrors", "debian-13");

        assertThat(ran.exit()).as(ran.out()).isZero();
        assertThat(
                        Files.readString(
                                dir.resolve("root/etc/apt/porelo-mirrors/debian-security.list")))
                .isEqualTo(Files.readString(dir.resolve("fetch/mirrors/debian-security.list")));
        assertThat(Files.readString(dir.resolve("root/etc/apt/sources.list.d/debian.sources")))
                .contains("URIs: mirror+file:/etc/apt/porelo-mirrors/debian.list")
                .contains("URIs: mirror+file:/etc/apt/porelo-mirrors/debian-security.list")
                .contains("Suites: trixie trixie-updates")
                .contains("Suites: trixie-security")
                .doesNotContain("ubuntu");
        assertThat(calls())
                .allSatisfy(call -> assertThat(call).startsWith("sudo "))
                .anyMatch(call -> call.endsWith("etc/apt/porelo-mirrors/debian-security.list"));
    }

    // Prevents Fedora's own repositories from standing beside the shared lists, and a repository
    // that is not checked by its signature.
    @Test
    void writesFedorasRepositoryFromTheSharedListAndEmptiesTheDistributionsOwn() throws Exception {
        machine("fedora", "41", "");

        final Ran ran = run("mirrors", "fedora-41");

        assertThat(ran.exit()).as(ran.out()).isZero();
        assertThat(Files.readAllLines(dir.resolve("root/etc/dnf/porelo-mirrors/fedora.list")))
                .isNotEmpty()
                .allSatisfy(
                        line -> assertThat(line).endsWith("/releases/41/Everything/x86_64/os/"));
        assertThat(Files.readAllLines(dir.resolve("root/etc/dnf/porelo-mirrors/updates.list")))
                .isNotEmpty()
                .allSatisfy(line -> assertThat(line).endsWith("/updates/41/Everything/x86_64/"));
        assertThat(Files.readString(dir.resolve("root/etc/yum.repos.d/porelo-fetch.repo")))
                .contains("mirrorlist=file:///etc/dnf/porelo-mirrors/fedora.list")
                .contains("mirrorlist=file:///etc/dnf/porelo-mirrors/updates.list")
                .contains("gpgcheck=1")
                .contains("minrate=1024");
        assertThat(Files.readString(dir.resolve("root/etc/yum.repos.d/fedora.repo"))).isEmpty();
        assertThat(Files.readString(dir.resolve("root/etc/yum.repos.d/fedora-updates.repo")))
                .isEmpty();
    }

    // Prevents an rpm from a cache that dnf does not know from being installed without its
    // signature checked, and a cache hit from asking any repository.
    @Test
    void installsFedorasCacheOnlyWithTheSignaturesCheckedAgain() throws Exception {
        machine("fedora", "41", "");
        final String key = run("key", "fedora-41", "foo=1.0").out().strip();
        final Path cache = Files.createDirectories(dir.resolve("cache/" + key));
        final Path rpm = cache.resolve("foo-1.0.x86_64.rpm");
        Files.writeString(rpm, "foo=1.0\n");
        Files.writeString(cache.resolve("SHA256SUMS"), sha(rpm) + "  foo-1.0.x86_64.rpm\n");

        final Ran ran = run("install", "fedora-41", "foo=1.0");

        assertThat(ran.exit()).as(ran.out()).isZero();
        assertThat(calls())
                .anyMatch(
                        call ->
                                call.startsWith("dnf -q install -y --disablerepo=*")
                                        && call.contains("--setopt=localpkg_gpgcheck=1")
                                        && call.endsWith(rpm.toString()))
                .noneMatch(call -> call.contains("makecache") || call.contains("repoquery"));
        assertThat(installed()).containsExactly("foo=1.0");
    }

    // --- fixtures ---

    /** A machine of a distribution, as its os-release says, with the stand-ins that serve it. */
    private void machine(String id, String version, String codename) throws IOException {
        Files.writeString(
                dir.resolve("os-release"),
                "ID="
                        + id
                        + "\nVERSION_ID=\""
                        + version
                        + "\"\nVERSION_CODENAME="
                        + codename
                        + "\n");
        Files.createDirectories(dir.resolve("tmp"));
        Files.createDirectories(dir.resolve("home"));
        final String d = dir.toString();
        // The tests' lists are x86-64's wherever they run, unless a test asks for the other.
        uname("x86_64");
        program("sleep", "");
        program("id", "case \"$1\" in -u | -g) echo 1000 ;; *) exec /usr/bin/id \"$@\" ;; esac");
        // The script's own chown to its user would fail for a user that is not 1000.
        program(
                "sudo",
                "echo \"sudo $*\" >> "
                        + d
                        + "/calls\ncase \"$1\" in chown) exit 0 ;; esac\nexec \"$@\"");
        program(
                "apt-get",
                "echo \"apt-get $*\" >> "
                        + d
                        + "/calls\n"
                        + """
                        case " $* " in
                        *" update "*)
                            [ ! -e @D@/index-down ] || { echo 'could not fetch the lists' >&2; exit 1; }
                            exit 0 ;;
                        *" --download-only "*)
                            [ ! -e @D@/fail-download ] || { echo 'could not fetch the packages' >&2; exit 1; }
                            prev=; to=
                            for a in "$@"; do
                                case $prev in -o) case $a in Dir::Cache::archives=*) to=${a#*=} ;; esac ;; esac
                                prev=$a
                            done
                            prev=
                            for a in "$@"; do
                                case $prev in -o) ;; *) case $a in -* | install) ;; *)
                                    printf '%s\\n' "$a" > "$to/${a%%=*}_${a#*=}_amd64.deb" ;; esac ;; esac
                                prev=$a
                            done ;;
                        *)
                            for a in "$@"; do case $a in /*) cat "$a" >> @D@/installed
                                mkdir -p @D@/dpkg; while read -r spec; do echo "${spec#*=}" > "@D@/dpkg/${spec%%=*}"; done < "$a" ;; esac; done ;;
                        esac
                        """
                                .replace("@D@", d));
        program(
                "apt-cache",
                "echo \"apt-cache $*\" >> "
                        + d
                        + "/calls\n"
                        + """
                        [ -f @D@/index/$2 ] || exit 0
                        case $1 in
                        madison) while read -r v; do printf "%10s | %10s | %s\\n" "$2" "$v" "http://mirror.test/ubuntu noble/main amd64 Packages"; done < @D@/index/$2 ;;
                        policy) echo "$2:"; echo "  Candidate: $(head -n 1 @D@/index/$2)" ;;
                        esac
                        """
                                .replace("@D@", d));
        program(
                "dpkg-query",
                """
                for a in "$@"; do name=$a; done
                [ -f @D@/dpkg/$name ] || exit 1
                echo "installed $(cat @D@/dpkg/$name)"
                """
                        .replace("@D@", d));
        program(
                "dnf",
                "echo \"dnf $*\" >> "
                        + d
                        + "/calls\nfor a in \"$@\"; do case $a in /*) cat \"$a\" >> "
                        + d
                        + "/installed; mkdir -p "
                        + d
                        + "/rpm; while read -r spec; do : > \""
                        + d
                        + "/rpm/${spec%%=*}-${spec#*=}\"; done < \"$a\" ;; esac; done");
        program("rpm", "[ -e " + d + "/rpm/\"$2\" ]");
    }

    /** What the machine says its processor is. */
    private void uname(String processor) throws IOException {
        program("uname", "[ \"$1\" != -s ] || { echo Linux; exit; }; echo " + processor);
    }

    /** The versions the index serves of a package, the first being the candidate. */
    private void index(String name, String... versions) throws IOException {
        Files.createDirectories(dir.resolve("index"));
        Files.writeString(dir.resolve("index/" + name), String.join("\n", versions) + "\n");
    }

    /** A cache made by a download of foo=1.0, and the one package file in it. */
    private Path filledCache() throws Exception {
        machine("ubuntu", "24.04", "noble");
        index("foo", "1.0");
        assertThat(run("download", "ubuntu-24.04", "foo=1.0").exit()).isZero();
        Files.delete(dir.resolve("calls"));
        // A fill that is asked for fails, so that what is refused is seen and never mended.
        Files.createFile(dir.resolve("index-down"));
        Files.createFile(dir.resolve("fail-download"));
        final List<Path> debs = new ArrayList<>(cached());
        debs.removeIf(path -> !path.toString().endsWith(".deb"));
        assertThat(debs).hasSize(1);
        return debs.get(0);
    }

    private List<Path> cached() throws IOException {
        try (var keys = Files.list(dir.resolve("cache"))) {
            final Path key = keys.findFirst().orElseThrow();
            try (var files = Files.list(key)) {
                return files.sorted().toList();
            }
        }
    }

    private static String sha(Path file) throws Exception {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    /** A program on the PATH ahead of the real ones. */
    private void program(String name, String body) throws IOException {
        final Path bin = Files.createDirectories(dir.resolve("bin"));
        Files.writeString(bin.resolve(name), "#!/bin/sh\n" + body + "\n");
        bin.resolve(name).toFile().setExecutable(true);
    }

    private List<String> calls() throws IOException {
        final Path log = dir.resolve("calls");
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }

    private List<String> installed() throws IOException {
        return Files.readAllLines(dir.resolve("installed")).stream()
                .filter(line -> !line.isBlank())
                .toList();
    }

    private record Ran(String out, int exit) {}

    /** A copy whose mirrors are closed local ports, so no test asks a real one. */
    private Path script() throws IOException {
        final Path folder = dir.resolve("fetch");
        if (!Files.exists(folder)) {
            Files.createDirectories(folder.resolve("mirrors"));
            for (final String name : List.of("pinned.sh", "porelo-packages.sh")) {
                Files.copy(SHARED.resolve(name), folder.resolve(name));
            }
            for (final String name :
                    List.of("ubuntu", "ubuntu-arm64", "debian", "debian-security", "fedora")) {
                list(name, "http://127.0.0.1:1/", "http://127.0.0.1:2/");
            }
        }
        return folder.resolve("porelo-packages.sh").toAbsolutePath();
    }

    private void list(String name, String... mirrors) throws IOException {
        final StringBuilder lines = new StringBuilder();
        for (int i = 0; i < mirrors.length; i++) {
            lines.append(mirrors[i]).append("\tpriority:").append(i + 1).append('\n');
        }
        Files.writeString(dir.resolve("fetch/mirrors/" + name + ".list"), lines.toString());
    }

    // Prevents a mirror that accepts and never answers from holding every apt call for minutes.
    @Test
    void aMirrorThatStallsIsAskedLast() throws Exception {
        machine("ubuntu", "24.04", "noble");
        script();
        try (java.net.ServerSocket stalled =
                        new java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress());
                java.net.ServerSocket good =
                        new java.net.ServerSocket(
                                0, 5, java.net.InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> answerEachRequest(good));
            final String first = "http://127.0.0.1:" + stalled.getLocalPort() + "/";
            final String second = "http://127.0.0.1:" + good.getLocalPort() + "/";
            list("ubuntu", first, second);

            final Ran ran = run("mirrors", "ubuntu-24.04");

            assertThat(ran.exit()).as(ran.out()).isZero();
            assertThat(Files.readString(dir.resolve("root/etc/apt/porelo-mirrors/ubuntu.list")))
                    .as("the mirror that answers first")
                    .isEqualTo(second + "\tpriority:1\n" + first + "\tpriority:2\n");
        }
    }

    /**
     * Answers each request on a socket with 200 until the socket closes. The whole request is read
     * first: a socket closed with bytes unread sends a reset, which can take the answer from the
     * script before it reads it.
     */
    private static void answerEachRequest(java.net.ServerSocket server) {
        while (!server.isClosed()) {
            try (java.net.Socket socket = server.accept()) {
                socket.setSoTimeout(5_000);
                final java.io.BufferedReader request =
                        new java.io.BufferedReader(
                                new java.io.InputStreamReader(
                                        socket.getInputStream(), StandardCharsets.US_ASCII));
                for (String line = request.readLine();
                        line != null && !line.isEmpty();
                        line = request.readLine()) {
                    // Read to the blank line that ends the request.
                }
                socket.getOutputStream()
                        .write("HTTP/1.1 200 OK\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                socket.shutdownOutput();
            } catch (IOException ex) {
                // Closed at the test's end, or the test fails on the order.
            }
        }
    }

    private Ran run(String... args) throws IOException, InterruptedException {
        if (!Files.exists(dir.resolve("bin"))) {
            // A machine that no test described still gets no real package manager.
            machine("ubuntu", "24.04", "noble");
        }
        final List<String> command = new ArrayList<>(List.of("bash", script().toString()));
        command.addAll(List.of(args));
        final ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("PATH", dir.resolve("bin") + ":" + System.getenv("PATH"));
        builder.environment().put("PORELO_OS_RELEASE", dir.resolve("os-release").toString());
        builder.environment().put("PORELO_PACKAGES_ROOT", dir.resolve("root").toString());
        builder.environment().put("PORELO_PACKAGES_CACHE", dir.resolve("cache").toString());
        builder.environment().put("TMPDIR", dir.resolve("tmp").toString());
        builder.environment().put("HOME", dir.resolve("home").toString());
        final Process bash = builder.start();
        final String out = new String(bash.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(bash.waitFor(120, TimeUnit.SECONDS)).isTrue();
        return new Ran(out, bash.exitValue());
    }
}
