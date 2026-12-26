package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class PruneFoldersTest {

    private static final Instant NOW = Instant.parse("2026-11-06T06:00:00Z");

    private static final Instant OLD = NOW.minus(Duration.ofDays(3));

    private static final Instant YOUNG = NOW.minus(Duration.ofHours(30));

    private static final Duration AGES = Duration.ofDays(400);

    private static final String POINTER = "snapshots/latest/updatePlugins.xml";

    private static final String REPO = PruneFolders.INTELLIJ;

    private final Fake artifactory = new Fake();

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    void onlyTheFourthNewestGoesWhenThePointerNamesTheFifth() {
        for (int version = 1; version <= 5; version++) {
            artifactory.folder(PruneFolders.INTELLIJ, "snapshots/0.5." + version, OLD);
        }
        artifactory.folder(PruneFolders.INTELLIJ, "snapshots/latest", OLD);
        artifactory.pointer(PruneFolders.INTELLIJ, POINTER, "0.5.1");

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted)
                .as("the fifth is named by the pointer, the newest three stay")
                .containsExactly(PruneFolders.INTELLIJ + "/snapshots/0.5.2");
        assertThat(artifactory.has(PruneFolders.INTELLIJ + "/" + POINTER))
                .as("the pointer file is never deleted")
                .isTrue();
    }

    @Test
    void nothingUnderReleasesIsListedOrDeleted() {
        for (int version = 1; version <= 6; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
            artifactory.folder(PruneFolders.HOST, "releases/0.4." + version, OLD);
        }

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted)
                .as("only snapshot folders go")
                .containsExactlyInAnyOrder(
                        PruneFolders.HOST + "/snapshots/0.5.1",
                        PruneFolders.HOST + "/snapshots/0.5.2",
                        PruneFolders.HOST + "/snapshots/0.5.3");
        assertThat(artifactory.listed)
                .as("no listing reaches the releases channel")
                .noneMatch(path -> path.contains("releases"));
    }

    @Test
    void aDeletePathIsMadeOnlyFromAKnownPrefixAndAVersionName() {
        for (String bad :
                List.of("", ".", "..", "../x", "1/2", "latest", "1..2", "0.5/..", "%2e%2e", " 1")) {
            assertThatThrownBy(() -> product("").deletePath("", bad))
                    .as("'%s' is no folder to delete", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String prefix : List.of("..", "../", "/", "a//", "x/y/", "SNAPSHOTS/")) {
            assertThatThrownBy(() -> product("").deletePath(prefix, "0.5.1"))
                    .as("'%s' is no product prefix", prefix)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(product("porelo-planner/").deletePath("porelo-planner/", "0.5.1~snapshot.3"))
                .as("a known prefix and a version make the path")
                .isEqualTo("porelo-planner/snapshots/0.5.1~snapshot.3");
    }

    @Test
    void aNameThatIsNoVersionIsNeverDeletedNorCountedAmongTheNewest() {
        for (int version = 1; version <= 4; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
        }
        for (String other : List.of("nightly", "zzz", "..", "1..2", "latest", "")) {
            final String folder = other.isEmpty() ? "snapshots/%20" : "snapshots/" + other;
            artifactory.folder(PruneFolders.HOST, folder, OLD);
        }

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted)
                .as("the names that are no version neither push a version out nor go themselves")
                .containsExactly(PruneFolders.HOST + "/snapshots/0.5.1");
    }

    @Test
    void selectNeverTakesANameThatIsNoVersion() {
        final List<PruneFolders.Folder> folders = new ArrayList<>();
        for (String name : List.of("", "..", "../x", "a/b", "latest", "1..2", "0.5.1")) {
            folders.add(new PruneFolders.Folder(name, Map.of("f", OLD), false));
        }

        final PruneFolders.Selection selection = PruneFolders.select(folders, Set.of(), NOW);

        assertThat(selection.deleted()).as("a lone version is one of the newest").isEmpty();
        assertThat(selection.kept()).as("the one version stays").containsExactly("0.5.1");
    }

    @Test
    void aFolderWithAnyFileYoungerThanTwoDaysStays() {
        for (int version = 1; version <= 5; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
        }
        artifactory.file(PruneFolders.HOST, "snapshots/0.5.2/late.txt", YOUNG);

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted)
                .as("0.5.2 holds a young file")
                .containsExactly(PruneFolders.HOST + "/snapshots/0.5.1");
    }

    @Test
    void anEmptyFolderStaysBecauseNothingDatesIt() {
        for (int version = 1; version <= 4; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
        }
        artifactory.emptyFolder(PruneFolders.HOST, "snapshots/0.4.9");

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted)
                .as("only the oldest folder goes")
                .containsExactly(PruneFolders.HOST + "/snapshots/0.5.1");
        assertThat(artifactory.has(PruneFolders.HOST + "/snapshots/0.4.9/"))
                .as("the empty folder is still there")
                .isTrue();
    }

    @Test
    void aFolderHoldingAFolderStays() {
        for (int version = 1; version <= 5; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
        }
        artifactory.file(PruneFolders.HOST, "snapshots/0.5.1/inner/x.txt", OLD);

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted)
                .as("the folder holding a folder stays")
                .containsExactly(PruneFolders.HOST + "/snapshots/0.5.2");
    }

    @Test
    void aFileAddedAfterTheListingKeepsItsFolder() {
        for (int version = 1; version <= 4; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
        }
        artifactory.youngFileOnSecondLook = PruneFolders.HOST + "/snapshots/0.5.1";

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted).as("looked at once more before the delete").isEmpty();
        assertThat(stdout()).as("the keep is said").contains("changed");
    }

    @Test
    void aListingThatCannotBeReadDeletesNothingInItsRepositoryAndFailsTheRun() {
        for (int version = 1; version <= 5; version++) {
            artifactory.folder(PruneFolders.WINDOWS, "snapshots/0.5." + version, OLD);
            artifactory.folder(
                    PruneFolders.WINDOWS, "porelo-planner/snapshots/0.5." + version, OLD);
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
        }
        artifactory.listFails.put(
                PruneFolders.WINDOWS + "/porelo-planner/snapshots",
                new IOException("GET /api/storage: HTTP 503"));

        final int code = run(true);

        assertThat(code).as("a fault in one repository fails the run").isEqualTo(Stop.UNANSWERED);
        assertThat(artifactory.deleted)
                .as("nothing in the failed repository, the others as usual")
                .containsExactlyInAnyOrder(
                        PruneFolders.HOST + "/snapshots/0.5.1",
                        PruneFolders.HOST + "/snapshots/0.5.2");
        assertThat(stderr())
                .as("the service's own answer")
                .contains(PruneFolders.WINDOWS)
                .contains("HTTP 503");
    }

    @Test
    void aFileThatCannotBeDatedDeletesNothingInItsRepository() {
        for (int version = 1; version <= 5; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
        }
        artifactory.createdFails.add(PruneFolders.HOST + "/snapshots/0.5.4/f.bin");

        assertThat(run(true)).as("the run could not read").isEqualTo(Stop.UNANSWERED);

        assertThat(artifactory.deleted).as("nothing was deleted").isEmpty();
        assertThat(stderr()).as("the service's answer").contains("HTTP 500");
    }

    @Test
    void aMissingSnapshotsFolderDeletesNothingAndFails() {
        artifactory.folder(PruneFolders.WINDOWS, "snapshots/0.5.1", OLD);

        assertThat(run(true)).as("the run could not read").isEqualTo(Stop.UNANSWERED);

        assertThat(artifactory.deleted).as("nothing was deleted").isEmpty();
        assertThat(stderr())
                .as("what is missing")
                .contains("porelo-planner/snapshots is not there");
    }

    @Test
    void aPointerThatIsAbsentUnreadableOrNamesNoFolderDeletesNothingThere() {
        for (int version = 1; version <= 6; version++) {
            artifactory.folder(PruneFolders.INTELLIJ, "snapshots/0.5." + version, OLD);
        }
        final String pointer = PruneFolders.INTELLIJ + "/" + POINTER;

        // Absent.
        assertThat(run(true)).as("absent").isEqualTo(Stop.UNANSWERED);
        assertThat(artifactory.deleted).as("nothing was deleted").isEmpty();

        // Unreadable.
        artifactory.contents.put(pointer, "<plugins><plugin".getBytes(StandardCharsets.UTF_8));
        assertThat(run(true)).as("malformed").isEqualTo(Stop.UNANSWERED);
        assertThat(artifactory.deleted).as("nothing was deleted").isEmpty();

        // Names no folder.
        artifactory.contents.put(
                pointer,
                "<plugins><plugin url=\"https://x/y.zip\"/></plugins>"
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(run(true)).as("no folder").isEqualTo(Stop.UNANSWERED);
        assertThat(artifactory.deleted).as("nothing was deleted").isEmpty();
        assertThat(stderr()).as("the reason is said").contains("names no snapshots version folder");

        // Not 200.
        artifactory.contents.remove(pointer);
        artifactory.callFails = new IOException("GET " + pointer + ": HTTP 403");
        assertThat(run(true)).as("refused").isEqualTo(Stop.UNANSWERED);
        assertThat(artifactory.deleted).as("nothing was deleted").isEmpty();
        assertThat(stderr()).as("the service's answer").contains("HTTP 403");
    }

    @Test
    void aPointerWithADoctypeOrAnExternalEntityIsRefusedNotRead() {
        final String xml =
                "<?xml version=\"1.0\"?><!DOCTYPE p [<!ENTITY e SYSTEM \"file:///etc/hostname\">]>"
                        + "<plugins><plugin url=\"https://x/snapshots/0.5.1/a.zip\">&e;</plugin></plugins>";

        assertThatThrownBy(
                        () ->
                                PruneFolders.named(
                                        xml.getBytes(StandardCharsets.UTF_8), REPO, POINTER))
                .as("a DOCTYPE is refused before any entity is read")
                .isInstanceOf(IOException.class)
                .hasMessageContaining("not readable XML");
    }

    @Test
    void aPointerNamesTheFolderOfItsUrlWhateverTheEncodingAndKeepsOtherMentions()
            throws IOException {
        final String xml =
                "<plugins><plugin id=\"a\" url=\"https://h/artifactory/porelo-dist-intellij/snapshots/0.5.1%7Esnapshot.2/p.zip\"/>"
                        + "<plugin id=\"b\" url=\"https://h/snapshots/0.5.3+x/q.zip\"/>"
                        + "<note>see https://h/snapshots/0.5.9/z</note></plugins>";

        final PruneFolders.Pointed pointed =
                PruneFolders.named(xml.getBytes(StandardCharsets.UTF_8), REPO, POINTER);

        assertThat(pointed.bound())
                .as("the folders the plugin urls bind")
                .containsExactlyInAnyOrder("0.5.1~snapshot.2", "0.5.3+x");
        assertThat(pointed.all()).as("a mention only adds to what stays").contains("0.5.9");
    }

    @Test
    void productsDoNotMixEachKeepsItsOwnNewestThree() {
        for (int version = 1; version <= 4; version++) {
            artifactory.folder(PruneFolders.WINDOWS, "snapshots/0.5." + version, OLD);
        }
        artifactory.folder(PruneFolders.WINDOWS, "porelo-planner/snapshots/0.1.1", OLD);
        artifactory.folder(PruneFolders.WINDOWS, "porelo-planner/snapshots/0.1.2", OLD);
        for (int version = 3; version <= 6; version++) {
            artifactory.folder(
                    PruneFolders.WINDOWS, "porelo-planner/snapshots/9.1." + version, OLD);
        }

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted)
                .as("each product keeps its own newest three")
                .containsExactlyInAnyOrder(
                        PruneFolders.WINDOWS + "/snapshots/0.5.1",
                        PruneFolders.WINDOWS + "/porelo-planner/snapshots/0.1.1",
                        PruneFolders.WINDOWS + "/porelo-planner/snapshots/0.1.2",
                        PruneFolders.WINDOWS + "/porelo-planner/snapshots/9.1.3");
    }

    @Test
    void versionsAreOrderedAsDpkgDoes() {
        for (String version :
                List.of(
                        "0.5.0~snapshot.9",
                        "0.5.0~snapshot.10",
                        "0.5.0",
                        "0.5.1~snapshot.2",
                        "0.4.9")) {
            artifactory.folder(PruneFolders.HOST, "snapshots/" + version, OLD);
        }

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted)
                .as("snapshot.10 > snapshot.9 and 0.5.0 > both")
                .containsExactlyInAnyOrder(
                        PruneFolders.HOST + "/snapshots/0.4.9",
                        PruneFolders.HOST + "/snapshots/0.5.0~snapshot.9");
    }

    @Test
    void aDryRunDeletesNothingAndListsWhatWouldGo() {
        for (int version = 1; version <= 4; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
        }

        assertThat(run(false)).as(stderr()).isZero();

        assertThat(artifactory.deleted).as("nothing was deleted").isEmpty();
        assertThat(stdout())
                .as("what would go is listed")
                .contains("delete " + PruneFolders.HOST + "/snapshots/0.5.1")
                .contains("nothing was deleted");
    }

    @Test
    void aRefusedDeleteFailsTheRunAndSaysTheServicesAnswer() {
        for (int version = 1; version <= 5; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
        }
        artifactory.deleteFails = new IOException("DELETE: HTTP 403 {\"errors\":[\"no delete\"]}");

        assertThat(run(true)).as("the delete was refused").isEqualTo(Stop.REFUSED);

        assertThat(stderr()).as("the service's answer").contains("HTTP 403").contains("no delete");
        assertThat(artifactory.deleted).as("nothing was deleted").isEmpty();
    }

    @Test
    void aFolderAmongTheNewestThreeByTimeStaysWhateverItsVersionOrder() {
        // The older naming sorts above the newer one, so the newest builds must not go by order
        // alone.
        for (int build = 40; build <= 42; build++) {
            artifactory.folder(
                    PruneFolders.HOST,
                    "snapshots/0.5.0-SNAPSHOT." + build,
                    OLD.minus(Duration.ofDays(10)).plusSeconds(build));
        }
        for (int build = 47; build <= 49; build++) {
            artifactory.folder(
                    PruneFolders.HOST, "snapshots/0.5.0~snapshot." + build, OLD.plusSeconds(build));
        }
        artifactory.folder(
                PruneFolders.HOST, "snapshots/0.5.0~snapshot.1", OLD.minus(Duration.ofDays(20)));

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted)
                .as("the three newest by version and the three newest by time all stay")
                .containsExactly(PruneFolders.HOST + "/snapshots/0.5.0~snapshot.1");
    }

    @Test
    void anEmptyFolderIsNotCountedAmongTheNewestThree() {
        for (int version = 1; version <= 4; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
        }
        artifactory.emptyFolder(PruneFolders.HOST, "snapshots/0.9.9");

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted)
                .as("the empty folder takes no place of a folder with files")
                .containsExactly(PruneFolders.HOST + "/snapshots/0.5.1");
    }

    @Test
    void aVersionFolderThatAnswers404DeletesNothingInItsRepository() {
        for (int version = 1; version <= 5; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
        }
        artifactory.listingGone.add(PruneFolders.HOST + "/snapshots/0.5.5");

        assertThat(run(true)).as("the read fails").isEqualTo(Stop.UNANSWERED);

        assertThat(artifactory.deleted).as("nothing goes").isEmpty();
        assertThat(stderr()).as("the folder is named").contains("0.5.5");
    }

    @Test
    void aFolderWhoseListingVanishesBeforeItsDeleteCountsAsAFailedDeletion() {
        for (int version = 1; version <= 4; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
        }
        artifactory.listingGoneOnSecondLook = PruneFolders.HOST + "/snapshots/0.5.1";

        assertThat(run(true)).as("a failed deletion").isEqualTo(Stop.REFUSED);

        assertThat(artifactory.deleted).as("it was not deleted").isEmpty();
    }

    @Test
    void aRelativePointerUrlProtectsItsFolder() {
        for (int version = 1; version <= 5; version++) {
            artifactory.folder(PruneFolders.INTELLIJ, "snapshots/0.5." + version, OLD);
        }
        artifactory.pointerText(
                PruneFolders.INTELLIJ,
                POINTER,
                "<plugins><plugin id=\"p\" url=\"../0.5.1/p.zip\"/></plugins>");

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted)
                .as("0.5.1 is named relative to the pointer, 0.5.2 is the fourth")
                .containsExactly(PruneFolders.INTELLIJ + "/snapshots/0.5.2");
    }

    @Test
    void everyPluginUrlMustYieldAFolderThatIsListed() {
        for (int version = 1; version <= 5; version++) {
            artifactory.folder(PruneFolders.INTELLIJ, "snapshots/0.5." + version, OLD);
        }
        artifactory.folder(PruneFolders.INTELLIJ, "snapshots/latest", OLD);
        final List<String> bad =
                List.of(
                        // One plugin without a folder.
                        "<plugin id=\"a\" url=\"../0.5.1/p.zip\"/><plugin id=\"b\" url=\"https://x/y.zip\"/>",
                        // A pointer that names only latest.
                        "<plugin id=\"a\" url=\"https://h/snapshots/latest/p.zip\"/>",
                        // A folder that is not listed.
                        "<plugin id=\"a\" url=\"../0.9.9/p.zip\"/>",
                        // A plugin without a url.
                        "<plugin id=\"a\"/>",
                        // A mention only, no plugin.
                        "<note>https://h/snapshots/0.5.1/p.zip</note>");
        for (String plugins : bad) {
            artifactory.pointerText(
                    PruneFolders.INTELLIJ, POINTER, "<plugins>" + plugins + "</plugins>");

            assertThat(run(true)).as("%s: %s", plugins, stderr()).isEqualTo(Stop.UNANSWERED);

            assertThat(artifactory.deleted).as("nothing goes for %s", plugins).isEmpty();
        }
    }

    @Test
    void anUnansweredDeleteFailsTheRunAsUnansweredAndStopsFurtherDeletions() {
        for (int version = 1; version <= 6; version++) {
            artifactory.folder(PruneFolders.HOST, "snapshots/0.5." + version, OLD);
            artifactory.folder(PruneFolders.WINDOWS, "snapshots/0.5." + version, OLD);
            artifactory.folder(
                    PruneFolders.WINDOWS, "porelo-planner/snapshots/0.5." + version, OLD);
        }
        artifactory.deleteFails =
                new Artifactory.Unanswered("DELETE: HTTP 503 try later (Retry-After: 30)");
        artifactory.deleteFailsIn = PruneFolders.HOST;

        assertThat(run(true)).as(stderr()).isEqualTo(Stop.UNANSWERED);

        assertThat(artifactory.deleteAttempts)
                .as("one try in the repository that did not answer, the next repository goes on")
                .contains(PruneFolders.HOST + "/snapshots/0.5.1")
                .doesNotContain(PruneFolders.HOST + "/snapshots/0.5.2")
                .contains(PruneFolders.WINDOWS + "/snapshots/0.5.1");
        assertThat(stderr()).as("the answer is said").contains("HTTP 503").contains("Retry-After");
    }

    // Prevents the clean-up from taking a release for good, which lies beside the snapshots here.
    @Test
    void ofTheProductsInFilesOnlyOldSnapshotsGoAndAReleaseStays() {
        for (String product : List.of("porelo-client", "porelo-adapters")) {
            files(product, 5, 5);
            artifactory.folder(PruneFolders.FILES, product + "/0.4.0", OLD.minus(AGES));
            artifactory.folder(PruneFolders.FILES, product + "/0.5.2", OLD);
            artifactory.folder(PruneFolders.FILES, product + "/0.5.2~rc.1", OLD);
            artifactory.file(
                    PruneFolders.FILES, product + "/releases/macos-arm64/latest.json", OLD);
        }

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.deleted)
                .as("two of five snapshots of each, and nothing that is none")
                .containsExactlyInAnyOrder(
                        "porelo-files/porelo-client/0.5.2-snapshot.1",
                        "porelo-files/porelo-client/0.5.2-snapshot.2",
                        "porelo-files/porelo-adapters/0.5.2~snapshot.1",
                        "porelo-files/porelo-adapters/0.5.2~snapshot.2");
    }

    // Prevents a system's download from vanishing while its pointer still names it.
    @Test
    void theSnapshotEitherSystemsPointerNamesStaysHoweverOld() {
        files("porelo-client", 5, 1);

        run(true);

        assertThat(artifactory.deleted)
                .as("the first is what Windows reads")
                .containsExactly("porelo-files/porelo-client/0.5.2-snapshot.2");
    }

    // Prevents a delete that nothing vouches for, and one product's fault from hiding the other's.
    @Test
    void aBrokenPointerDeletesNothingOfItsProductAndLeavesTheOtherAlone() {
        final String pointer = "porelo-files/porelo-client/snapshots/windows-x64/latest.json";
        for (String text :
                List.of(
                        "",
                        "{\"version\":",
                        "[]",
                        "{}",
                        "{\"version\":7}",
                        "{\"version\":\"0.4.0\"}",
                        "{\"version\":\"../porelo-planner\"}",
                        "{\"version\":\"0.5.2-snapshot.99\"}",
                        "{\"version\":\"0.5.2-snapshot.5\"} more",
                        "missing")) {
            artifactory.stored.clear();
            artifactory.contents.clear();
            artifactory.deleted.clear();
            err.reset();
            files("porelo-client", 5, 5);
            files("porelo-adapters", 5, 5);
            artifactory.folder(PruneFolders.FILES, "porelo-client/0.4.0", OLD);
            if (text.equals("missing")) {
                artifactory.contents.remove(pointer);
            } else {
                artifactory.contents.put(pointer, text.getBytes(StandardCharsets.UTF_8));
            }

            assertThat(run(true)).as("a pointer of '%s'", text).isEqualTo(Stop.UNANSWERED);

            assertThat(artifactory.deleted)
                    .as("a pointer of '%s' stops its own product alone", text)
                    .containsExactly(
                            "porelo-files/porelo-adapters/0.5.2~snapshot.1",
                            "porelo-files/porelo-adapters/0.5.2~snapshot.2");
            assertThat(stderr()).contains("prune-folders: porelo-files/porelo-client: the pointer");
        }
    }

    // Prevents the second copies of the pinned files from being taken for a product.
    @Test
    void nothingElseInFilesIsEverListedOrDeleted() {
        files("porelo-client", 5, 5);
        files("porelo-adapters", 5, 5);
        for (String other : List.of("pinned", "porelo-planner")) {
            for (int n = 1; n <= 5; n++) {
                artifactory.folder(PruneFolders.FILES, other + "/0.5.2~snapshot." + n, OLD);
            }
        }

        assertThat(run(true)).as(stderr()).isZero();

        assertThat(artifactory.listed)
                .as("every listing lies in one of the two products")
                .isNotEmpty()
                .allMatch(path -> path.matches("porelo-files/porelo-(client|adapters)(/.*)?"));
        assertThat(artifactory.deleteAttempts)
                .allMatch(path -> path.matches("porelo-files/porelo-(client|adapters)/.*"));
        assertThatThrownBy(
                        () ->
                                new PruneFolders.Repository(
                                        PruneFolders.FILES, List.of(""), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Five old snapshots of a product in porelo-files, named as its own Build names them, and the
     * number of the one each system's pointer names.
     */
    private void files(String product, int mac, int windows) {
        final String base = product.equals("porelo-client") ? "0.5.2-snapshot." : "0.5.2~snapshot.";
        for (int n = 1; n <= 5; n++) {
            artifactory.folder(PruneFolders.FILES, product + "/" + base + n, OLD);
        }
        for (Map.Entry<String, Integer> system :
                Map.of("macos-arm64", mac, "windows-x64", windows).entrySet()) {
            artifactory.pointerText(
                    PruneFolders.FILES,
                    product + "/snapshots/" + system.getKey() + "/latest.json",
                    "{\"version\":\""
                            + base
                            + system.getValue()
                            + "\",\"file\":\"a.zip\",\"sha256\":\"00\",\"commit\":\"00\"}");
        }
    }

    private static PruneFolders.Repository product(String prefix) {
        return new PruneFolders.Repository(PruneFolders.WINDOWS, List.of(prefix), List.of());
    }

    private int run(boolean delete) {
        // Only the repositories the test filled, so another's absence is no fault of this run.
        final List<PruneFolders.Repository> filled =
                PruneFolders.REPOSITORIES.stream()
                        .filter(
                                r ->
                                        artifactory.stored.keySet().stream()
                                                .anyMatch(k -> k.startsWith(r.key() + "/")))
                        .toList();
        return new PruneFolders(
                        artifactory,
                        filled,
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8))
                .run(delete, NOW);
    }

    private String stdout() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }

    /** A listing of files by "repository/path" that Artifactory would give. */
    private static final class Fake implements Artifactory {

        private final Map<String, Instant> stored = new LinkedHashMap<>();

        private final Map<String, byte[]> contents = new LinkedHashMap<>();

        private final Map<String, IOException> listFails = new LinkedHashMap<>();

        private final Set<String> createdFails = new TreeSet<>();

        private final List<String> deleted = new ArrayList<>();

        private final List<String> listed = new ArrayList<>();

        private final Map<String, Integer> looks = new LinkedHashMap<>();

        private String youngFileOnSecondLook = "";

        private final Set<String> listingGone = new TreeSet<>();

        private String listingGoneOnSecondLook = "";

        private final List<String> deleteAttempts = new ArrayList<>();

        private String deleteFailsIn = "";

        private IOException deleteFails;

        private IOException callFails;

        void folder(String repository, String path, Instant created) {
            file(repository, path + "/f.bin", created);
        }

        void emptyFolder(String repository, String path) {
            stored.put(repository + "/" + path + "/", NOW);
        }

        void file(String repository, String path, Instant created) {
            stored.put(repository + "/" + path, created);
        }

        void pointer(String repository, String path, String version) {
            file(repository, path, OLD);
            contents.put(
                    repository + "/" + path,
                    ("<plugins><plugin id=\"p\" url=\"https://h/artifactory/"
                                    + repository
                                    + "/snapshots/"
                                    + version
                                    + "/p.zip\"/></plugins>")
                            .getBytes(StandardCharsets.UTF_8));
        }

        void pointerText(String repository, String path, String xml) {
            file(repository, path, OLD);
            contents.put(repository + "/" + path, xml.getBytes(StandardCharsets.UTF_8));
        }

        boolean has(String key) {
            return stored.containsKey(key);
        }

        @Override
        public Optional<List<Child>> children(String repository, String folder) throws IOException {
            final String where = repository + "/" + folder;
            listed.add(where);
            if (listFails.containsKey(where)) {
                throw listFails.get(where);
            }
            final int look = looks.merge(where, 1, Integer::sum);
            if (listingGone.contains(where)
                    || (look > 1 && where.equals(listingGoneOnSecondLook))) {
                return Optional.empty();
            }
            final Set<String> names = new TreeSet<>();
            final Set<String> folders = new TreeSet<>();
            boolean exists = false;
            for (String key : stored.keySet()) {
                if (key.startsWith(where + "/")) {
                    exists = true;
                    final String rest = key.substring(where.length() + 1);
                    if (rest.isEmpty()) {
                        continue;
                    }
                    if (rest.contains("/")) {
                        folders.add(rest.substring(0, rest.indexOf('/')));
                    } else {
                        names.add(rest);
                    }
                }
            }
            if (look > 1 && where.equals(youngFileOnSecondLook)) {
                names.add("late.bin");
                stored.put(where + "/late.bin", YOUNG);
            }
            if (!exists) {
                return Optional.empty();
            }
            final List<Child> result = new ArrayList<>();
            folders.forEach(name -> result.add(new Child(name, true)));
            names.forEach(name -> result.add(new Child(name, false)));
            return Optional.of(result);
        }

        @Override
        public Instant created(String repository, String path) throws IOException {
            final String key = repository + "/" + path;
            if (createdFails.contains(key)) {
                throw new IOException("GET " + key + ": HTTP 500");
            }
            final Instant created = stored.get(key);
            if (created == null) {
                throw new IOException(key + ": HTTP 404");
            }
            return created;
        }

        @Override
        public Map<String, List<String>> properties(String repository, String path) {
            throw new UnsupportedOperationException("folders have no properties read");
        }

        @Override
        public void put(String repository, String path, byte[] body) {
            throw new UnsupportedOperationException("nothing is put");
        }

        @Override
        public void upload(String target, java.nio.file.Path file, String properties) {
            throw new UnsupportedOperationException("nothing is uploaded");
        }

        @Override
        public byte[] call(String method, String path) throws IOException {
            if (callFails != null) {
                throw callFails;
            }
            final byte[] body = contents.get(path.substring(1));
            if (!method.equals("GET") || body == null) {
                throw new IOException(method + " " + path + ": HTTP 404");
            }
            return body;
        }

        @Override
        public void delete(String repository, String path) throws IOException {
            final String key = repository + "/" + path;
            deleteAttempts.add(key);
            if (deleteFails != null
                    && (deleteFailsIn.isEmpty() || deleteFailsIn.equals(repository))) {
                throw deleteFails;
            }
            deleted.add(key);
            stored.keySet().removeIf(name -> name.startsWith(key + "/"));
        }

        @Override
        public Optional<String> debianPackages(
                String repository, String distribution, String architecture) {
            throw new UnsupportedOperationException("no index is read");
        }

        @Override
        public Optional<String> sha256(String target) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<String> rpmPrimary(String repository, String folder) {
            throw new UnsupportedOperationException("no index is read");
        }
    }
}
