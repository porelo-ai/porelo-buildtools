package org.fuin.porelo.release;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The goal against a deb made by {@code dpkg-deb} and an rpm made by {@code rpmbuild}, so the tool
 * commands are exercised and not only the logic. Where a tool is missing it is skipped with a
 * message, but on the Build it fails: a Build that skips it has not proved the commands.
 */
@Tag("integration")
class CheckPackageNoticesToolsTest {

    private static final String NAME = "porelo-notices-probe";

    private static final List<String> TOOLS =
            List.of("dpkg-deb", "tar", "rpm", "rpm2cpio", "cpio", "rpmbuild");

    private static final String NOTICES =
            NoticeText.render(
                    List.of(
                            new NoticeText.Section(
                                    "org.yaml:snakeyaml:2.4",
                                    "Apache-2.0",
                                    List.of(new NoticeText.Text("LICENSE", "Apache text\n"))),
                            new NoticeText.Section(
                                    "GraalVM runtime 25.0.1",
                                    null,
                                    List.of(new NoticeText.Text("LICENSE", "GPL text\n")))));

    private static final String BILL =
            "{\"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.6\",\"version\":1,\"components\":["
                    + "{\"type\":\"library\",\"group\":\"org.yaml\",\"name\":\"snakeyaml\","
                    + "\"version\":\"2.4\",\"purl\":\"pkg:maven/org.yaml/snakeyaml@2.4\"}]}";

    private static void toolsPresent() {
        final List<String> missing = TOOLS.stream().filter(t -> !onPath(t)).toList();
        if (missing.isEmpty()) {
            return;
        }
        final String message = "missing " + missing + ", so the package tools are not proved";
        if (System.getenv("GITHUB_ACTIONS") != null) {
            fail(message);
        }
        Assumptions.abort(message);
    }

    private static boolean onPath(String tool) {
        final String path = System.getenv("PATH");
        return path != null
                && Stream.of(path.split(File.pathSeparator))
                        .anyMatch(dir -> Files.isExecutable(Path.of(dir, tool)));
    }

    private static void deb(Path work, Path dist, String notices) throws IOException {
        final Path root = work.resolve("deb");
        Files.createDirectories(root.resolve("DEBIAN"));
        Files.writeString(
                root.resolve("DEBIAN/control"),
                "Package: "
                        + NAME
                        + "\nVersion: 0.5.1\nArchitecture: all\nMaintainer: probe <probe@example.org>\n"
                        + "Description: probe\n");
        write(root.resolve("usr/share/doc/" + NAME + "/THIRD-PARTY-NOTICES"), notices);
        write(root.resolve("usr/share/porelo/sbom/" + NAME + ".cdx.json"), BILL);
        Tools.run(
                "dpkg-deb",
                "--root-owner-group",
                "--build",
                root.toString(),
                dist.resolve(NAME + "_0.5.1_all.deb").toString());
    }

    private static void rpm(Path work, Path dist, String notices) throws IOException {
        final Path source = write(work.resolve("rpm-source/THIRD-PARTY-NOTICES"), notices);
        final String in = "/usr/share/licenses/" + NAME;
        final Path spec =
                write(
                        work.resolve("probe.spec"),
                        "Name: "
                                + NAME
                                + "\nVersion: 0.5.1\nRelease: 1\nSummary: probe\nLicense: Apache-2.0\n"
                                + "BuildArch: noarch\n\n%description\nprobe\n\n%install\n"
                                + "mkdir -p %{buildroot}"
                                + in
                                + "\ncp "
                                + source
                                + " %{buildroot}"
                                + in
                                + "/THIRD-PARTY-NOTICES\n\n%files\n%license "
                                + in
                                + "/THIRD-PARTY-NOTICES\n");
        Tools.run(
                "rpmbuild",
                "--define",
                "_topdir " + work.resolve("rpmbuild"),
                "--define",
                "_rpmdir " + dist,
                "--define",
                "_build_name_fmt %%{NAME}-%%{VERSION}-%%{RELEASE}.%%{ARCH}.rpm",
                "-bb",
                spec.toString());
    }

    private static Path write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }

    private static int check(Path dist, ByteArrayOutputStream out, ByteArrayOutputStream err) {
        return new CheckPackageNotices(
                        new PrintStream(out, true, UTF_8),
                        new PrintStream(err, true, UTF_8),
                        CheckPackageNotices.PackageFiles.TOOLS)
                .check(NAME, dist, CheckPackageNotices.OWN, List.of("org.yaml:snakeyaml"));
    }

    @Test
    void readsTheNoticesTheBillAndTheLicenseListFromRealPackages(@TempDir Path work)
            throws IOException {
        toolsPresent();
        final Path dist = Files.createDirectories(work.resolve("dist"));
        deb(work, dist, NOTICES);
        rpm(work, dist, NOTICES);
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();

        assertThat(check(dist, out, err)).as(err.toString(UTF_8)).isZero();
        assertThat(out.toString(UTF_8)).startsWith("OK    ").contains(NAME + "-0.5.1-1.noarch.rpm");
    }

    @Test
    void seesARealRpmWhoseNoticesDifferFromTheDebs(@TempDir Path work) throws IOException {
        toolsPresent();
        final Path dist = Files.createDirectories(work.resolve("dist"));
        deb(work, dist, NOTICES);
        rpm(work, dist, NOTICES + "one more line\n");
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();

        assertThat(check(dist, out, err)).isEqualTo(Stop.REFUSED);
        assertThat(err.toString(UTF_8)).contains("differs from the deb's");
    }
}
