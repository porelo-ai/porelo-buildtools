package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Guards where an agent repository's forge credential and its snapshot repositories may go, against
 * the repository's own {@code settings.xml} and {@code pom.xml}.
 */
class CheckUpstreamSnapshotsTest {

    private static final String SETTINGS =
            """
            <settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
            <servers><server><id>porelo-forge</id></server><server><id>central-sonatype</id></server></servers>
            <profiles>
            <profile><id>forge</id>
            <repositories><repository><id>porelo-forge</id><url>${env.MAVEN_SNAPSHOTS_URL}</url>
            <snapshots><enabled>true</enabled></snapshots></repository></repositories>
            <pluginRepositories><pluginRepository><id>porelo-forge</id><url>${env.MAVEN_SNAPSHOTS_URL}</url>
            <snapshots><enabled>true</enabled></snapshots></pluginRepository></pluginRepositories>
            </profile>
            <profile><id>upstream</id>
            <repositories><repository><id>porelo-upstream-snapshots</id>
            <url>${env.MAVEN_UPSTREAM_SNAPSHOTS_URL}</url>
            <snapshots><enabled>true</enabled></snapshots></repository></repositories>
            <pluginRepositories><pluginRepository><id>porelo-upstream-snapshots</id>
            <url>${env.MAVEN_UPSTREAM_SNAPSHOTS_URL}</url>
            <snapshots><enabled>true</enabled></snapshots></pluginRepository></pluginRepositories>
            </profile>
            <profile><id>standard</id>
            <repositories><repository><id>central.sonatype.snapshots</id>
            <url>https://central.sonatype.com/repository/maven-snapshots</url>
            <snapshots><enabled>true</enabled></snapshots></repository></repositories>
            </profile>
            </profiles>
            </settings>
            """;

    private static final String POM = "<project><modelVersion>4.0.0</modelVersion></project>\n";

    @TempDir Path root;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @BeforeEach
    void aRepositoryInTheShape() throws IOException {
        write("settings.xml", SETTINGS);
        write("pom.xml", POM);
    }

    @Test
    void acceptsARepositoryInTheShape() throws IOException {
        assertThat(check()).as("the shape itself: %s", err).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("OK");
    }

    // Prevents a credential for a server nobody listed, which would go to any repository of its id.
    @Test
    void refusesAServerThatIsNotListed() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replace("</servers>", "<server><id>another</id></server></servers>"));
        assertRefused("settings.xml", "gives credentials for servers [another,");
    }

    // Prevents the forge's token going to an address other than the forge's registry.
    @Test
    void refusesAForgeRepositoryAtAnotherAddress() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replaceFirst(
                        "(<id>porelo-forge</id><url>)\\$\\{env.MAVEN_SNAPSHOTS_URL\\}",
                        "$1https://elsewhere.example.org/"));
        assertRefused(
                "settings.xml",
                "exactly one repository",
                "repository porelo-forge at https://elsewhere");
    }

    // Prevents a third repository, or a missing plugin repository, under the forge's id.
    @Test
    void refusesASecondRepositoryUnderTheForgesId() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replace(
                        "</profiles>",
                        "<profile><id>x</id><repositories><repository><id>porelo-forge</id>"
                                + "<url>${env.MAVEN_SNAPSHOTS_URL}</url></repository></repositories>"
                                + "</profile></profiles>"));
        assertRefused("settings.xml", "exactly one repository");
        assertThat(message()).as("the address is the forge's").doesNotContain("gets server");
    }

    // Prevents the upstream snapshots coming from an address the forge did not name.
    @Test
    void refusesAnUpstreamRepositoryAtAnotherAddress() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replaceFirst(
                        "(<id>porelo-upstream-snapshots</id>\\s*<url>)"
                                + "\\$\\{env.MAVEN_UPSTREAM_SNAPSHOTS_URL\\}",
                        "$1https://elsewhere.example.org/"));
        assertRefused("settings.xml", "exactly one repository", "porelo-upstream-snapshots");
        assertThat(message()).doesNotContain("gets server");
    }

    // Prevents another server's credential being sent to the forge's address.
    @Test
    void refusesAnotherServersCredentialSentToTheForge() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replace(
                        "</profiles>",
                        "<profile><id>x</id><repositories><repository><id>central-sonatype</id>"
                                + "<url>${env.MAVEN_SNAPSHOTS_URL}</url><snapshots><enabled>false"
                                + "</enabled></snapshots></repository></repositories></profile>"
                                + "</profiles>"));
        assertRefused(
                "settings.xml",
                "repository central-sonatype at ${env.MAVEN_SNAPSHOTS_URL} gets server");
        assertThat(message()).doesNotContain("exactly one");
    }

    // Prevents a repository being read before its profile's id, which a line-by-line reader misses.
    @Test
    void seesARepositoryWrittenBeforeItsProfilesId() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replace(
                        "</profiles>",
                        "<profile><repositories><repository><id>porelo-forge</id>"
                                + "<url>https://elsewhere.example.org/</url></repository>"
                                + "</repositories><id>x</id></profile></profiles>"));
        assertRefused("settings.xml", "repository porelo-forge at https://elsewhere");
    }

    // Prevents a mirror taking over a repository's id and address, and with them its credential.
    @Test
    void refusesAMirror() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replace(
                        "<profiles>",
                        "<mirrors><mirror><id>porelo-forge</id><mirrorOf>*</mirrorOf>"
                                + "<url>https://elsewhere.example.org/</url></mirror></mirrors>"
                                + "<profiles>"));
        assertRefused("settings.xml", "it has a mirror");
    }

    // Prevents a pom's own repository, which no profile switch of settings.xml turns off.
    @Test
    void refusesARepositoryInThePom() throws IOException {
        write(
                "pom.xml",
                """
                <project><repositories><repository><id>any</id>
                <url>https://elsewhere.example.org/</url></repository></repositories></project>
                """);
        assertRefused("pom.xml", "repository any");
    }

    // A pom deploying to the forge's registry reads nothing from it, so it stays free to name it.
    @Test
    void acceptsAPomThatDeploysToTheForge() throws IOException {
        write(
                "pom.xml",
                """
                <project><distributionManagement><repository><id>porelo-forge</id>
                <url>${env.MAVEN_SNAPSHOTS_URL}</url></repository></distributionManagement></project>
                """);
        assertThat(check()).as("only deploying: %s", err).isZero();
    }

    // Prevents a deploy handing the forge's token to another host.
    @Test
    void refusesADeployOfTheForgesIdToAnotherAddress() throws IOException {
        write(
                "pom.xml",
                """
                <project><distributionManagement><snapshotRepository><id>porelo-forge</id>
                <url>https://elsewhere.example.org/</url></snapshotRepository>
                </distributionManagement></project>
                """);
        assertRefused("pom.xml", "snapshotRepository porelo-forge at https://elsewhere");
    }

    @Test
    void refusesADeployOfAnotherServersId() throws IOException {
        write(
                "pom.xml",
                """
                <project><distributionManagement><repository><id>central-sonatype</id>
                <url>${env.MAVEN_SNAPSHOTS_URL}</url></repository></distributionManagement></project>
                """);
        assertRefused("pom.xml", "repository central-sonatype");
    }

    // Prevents an id written as a property naming a server only once Maven interpolates it.
    @Test
    void refusesAServerIdThatMavenInterpolates() throws IOException {
        write("settings.xml", SETTINGS.replace("<id>central-sonatype</id>", "<id>${env.X}</id>"));
        assertRefused("settings.xml", "the id ${env.X} of a server holds ${");
    }

    @Test
    void refusesARepositoryIdThatMavenInterpolates() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replace("<id>central.sonatype.snapshots</id>", "<id>${env.X}</id>"));
        assertRefused("settings.xml", "of a repository holds ${");
    }

    @Test
    void refusesAPluginRepositoryIdThatMavenInterpolates() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replace(
                        "</profiles>",
                        "<profile><id>x</id><pluginRepositories><pluginRepository>"
                                + "<id>${env.X}</id><snapshots><enabled>false</enabled></snapshots>"
                                + "</pluginRepository></pluginRepositories></profile></profiles>"));
        assertRefused("settings.xml", "of a pluginRepository holds ${");
    }

    @Test
    void refusesAMirrorIdThatMavenInterpolates() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replace(
                        "<profiles>",
                        "<mirrors><mirror><id>${env.X}</id></mirror></mirrors><profiles>"));
        assertRefused("settings.xml", "of a mirror holds ${");
    }

    // Prevents a pom's pluginRepository, which no profile of settings.xml turns off.
    @Test
    void refusesAPluginRepositoryInThePom() throws IOException {
        write(
                "pom.xml",
                """
                <project><pluginRepositories><pluginRepository><id>any</id>
                <url>https://elsewhere.example.org/</url></pluginRepository></pluginRepositories></project>
                """);
        assertRefused("pom.xml", "names repository any");
    }

    // Prevents a repository hidden in a pom profile.
    @Test
    void refusesARepositoryInAPomProfile() throws IOException {
        write(
                "pom.xml",
                """
                <project><profiles><profile><id>p</id><repositories><repository><id>any</id>
                <url>https://elsewhere.example.org/</url></repository></repositories>
                </profile></profiles></project>
                """);
        assertRefused("pom.xml", "names repository any");
    }

    // Prevents a credential for only one of the two servers passing as the shape.
    @Test
    void refusesTooFewServers() throws IOException {
        write("settings.xml", SETTINGS.replace("<server><id>central-sonatype</id></server>", ""));
        assertRefused("settings.xml", "gives credentials for servers [porelo-forge]");
    }

    // Prevents the forge's own profile no longer reading snapshots from passing.
    @Test
    void refusesWhenOneOfTheThreeProfilesReadsNoSnapshots() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replace(
                        "<profile><id>standard</id>\n<repositories><repository>"
                                + "<id>central.sonatype.snapshots</id>\n"
                                + "<url>https://central.sonatype.com/repository/maven-snapshots</url>\n"
                                + "<snapshots><enabled>true</enabled>",
                        "<profile><id>standard</id>\n<repositories><repository>"
                                + "<id>central.sonatype.snapshots</id>\n"
                                + "<url>https://central.sonatype.com/repository/maven-snapshots</url>\n"
                                + "<snapshots><enabled>false</enabled>"));
        assertRefused("settings.xml", "snapshots are read in profiles [forge, upstream]");
    }

    // Prevents a repository of one kind only passing for the pair the real files hold.
    @Test
    void refusesAForgeRepositoryWithNoPluginRepository() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replaceFirst(
                        "(?s)<pluginRepositories><pluginRepository><id>porelo-forge</id>.*?"
                                + "</pluginRepositories>",
                        ""));
        assertRefused("settings.xml", "exactly one repository", "pluginRepository []");
    }

    // Prevents a release built against a snapshot that nobody released.
    @Test
    void refusesAProfileOutsideTheThreeThatReadsSnapshots() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replace(
                        "</profiles>",
                        "<profile><id>extra</id><repositories><repository><id>other</id>"
                                + "<url>https://elsewhere.example.org/</url></repository>"
                                + "</repositories></profile></profiles>"));
        assertRefused("settings.xml", "snapshots are read in profiles [extra,");
    }

    // The same profile with its snapshots switched off reads none.
    @Test
    void acceptsAProfileWhoseRepositoryReadsNoSnapshots() throws IOException {
        write(
                "settings.xml",
                SETTINGS.replace(
                        "</profiles>",
                        "<profile><id>extra</id><repositories><repository><id>other</id>"
                                + "<url>https://elsewhere.example.org/</url><snapshots><enabled>"
                                + "false</enabled></snapshots></repository></repositories>"
                                + "</profile></profiles>"));
        assertThat(check()).as("no snapshots read: %s", err).isZero();
    }

    // Fails closed: a check that cannot read a file answers nothing, never "fine".
    @Test
    void isUnansweredWhenSettingsIsMissing() throws IOException {
        Files.delete(root.resolve("settings.xml"));
        assertUnanswered("settings.xml is missing");
    }

    @Test
    void isUnansweredWhenThePomIsMissing() throws IOException {
        Files.delete(root.resolve("pom.xml"));
        assertUnanswered("pom.xml is missing");
    }

    // Prevents a file with a document type being read, which could reach files or hosts.
    @Test
    void isUnansweredWhenSettingsHoldsADocumentType() throws IOException {
        write("settings.xml", "<!DOCTYPE settings [<!ENTITY x \"y\">]>" + SETTINGS);
        assertUnanswered("settings.xml does not read");
    }

    @Test
    void isUnansweredWhenAFileIsMalformed() throws IOException {
        write("pom.xml", "<project>");
        assertUnanswered("pom.xml does not read");
    }

    private void assertRefused(String file, String... rules) throws IOException {
        err.reset();
        assertThat(check()).as("refused: %s", err).isEqualTo(Stop.REFUSED);
        assertThat(message()).as("the refusal names the file").contains(file);
        for (final String rule : rules) {
            assertThat(message()).as("the refusal names the rule").contains(rule);
        }
    }

    private String message() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private void assertUnanswered(String named) throws IOException {
        err.reset();
        assertThat(check()).as("unanswered: %s", err).isEqualTo(Stop.UNANSWERED);
        assertThat(message()).contains(named);
    }

    private int check() throws IOException {
        return new CheckUpstreamSnapshots(new PrintStream(out), new PrintStream(err)).check(root);
    }

    private void write(String path, String text) throws IOException {
        final Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }
}
