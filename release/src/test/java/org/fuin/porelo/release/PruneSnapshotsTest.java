package org.fuin.porelo.release;

import static org.assertj.core.api.Assertions.assertThat;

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

class PruneSnapshotsTest {

    private static final Instant NOW = Instant.parse("2026-11-06T06:00:00Z");

    private static final Instant OLD = NOW.minus(Duration.ofDays(3));

    private static final Instant YOUNG = NOW.minus(Duration.ofDays(1));

    private final StandIn artifactory = new StandIn();

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    void deletesOldSnapshotsButKeepsTheNewestThreeOfANameHoweverOld() {
        for (int build = 1; build <= 6; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
            artifactory.rpm("porelo", "0.5.0~snapshot." + build, OLD.plusSeconds(build));
        }

        assertThat(prune(true)).as(stderr()).isEqualTo(0);

        assertThat(artifactory.files())
                .as("the three newest of each name stay, though all are old")
                .containsExactlyInAnyOrder(
                        deb("porelo", "0.5.0~snapshot.4"),
                        deb("porelo", "0.5.0~snapshot.5"),
                        deb("porelo", "0.5.0~snapshot.6"),
                        rpm("porelo", "0.5.0~snapshot.4"),
                        rpm("porelo", "0.5.0~snapshot.5"),
                        rpm("porelo", "0.5.0~snapshot.6"));
    }

    @Test
    void keepsWhatIsYoungerThanTwoDays() {
        for (int build = 1; build <= 5; build++) {
            artifactory.deb(
                    "porelo-frontend",
                    "0.5.0~snapshot." + build,
                    "snapshots",
                    build == 1 ? OLD : YOUNG);
        }

        assertThat(prune(true)).as(stderr()).isEqualTo(0);

        assertThat(artifactory.files())
                .as("only the old one beyond the newest three goes")
                .doesNotContain(deb("porelo-frontend", "0.5.0~snapshot.1"))
                .contains(deb("porelo-frontend", "0.5.0~snapshot.2"));
    }

    @Test
    void neverDeletesAReleaseThoughItLiesInTheSameFolderAsOldSnapshots() {
        for (int build = 1; build <= 6; build++) {
            artifactory.deb("porelo", "0.4." + build, "releases", OLD);
            artifactory.deb(
                    "porelo",
                    "0.4." + build + "~snapshot." + build,
                    "snapshots",
                    OLD.plusSeconds(build));
        }
        // Marked a snapshot, but the releases index lists it: the index wins.
        artifactory.deb("porelo", "0.3.9", "snapshots", OLD);
        artifactory.releasesIndex.add(
                deb("porelo", "0.3.9").substring(PruneSnapshots.DEB.length() + 1));
        // In both channels at once.
        artifactory.deb("porelo", "0.3.8", "snapshots,releases", OLD);

        assertThat(prune(true)).as(stderr()).isEqualTo(0);

        final List<String> files = artifactory.files();
        for (int build = 1; build <= 6; build++) {
            assertThat(files)
                    .as("release 0.4.%d stays", build)
                    .contains(deb("porelo", "0.4." + build));
        }
        assertThat(files)
                .as("a file the releases index lists, and one of both channels, stay")
                .contains(deb("porelo", "0.3.9"), deb("porelo", "0.3.8"));
        assertThat(files)
                .as("the old snapshots beyond the newest three do go")
                .doesNotContain(deb("porelo", "0.4.1~snapshot.1"));
    }

    @Test
    void ordersVersionsAsDpkgDoesSoTheNewestAreNotTakenForTheOldest() {
        int built = 0;
        // As text, snapshot.10 sorts before snapshot.9, and 0.5.1~ before 0.5.0 nowhere.
        for (String version :
                List.of(
                        "0.5.0~snapshot.9",
                        "0.5.0~snapshot.10",
                        "0.5.0~snapshot.290",
                        "0.5.0",
                        "0.5.1~snapshot.2")) {
            // Built in this order, so the newest by time are the newest by version too.
            artifactory.deb("porelo-agent-pi", version, "snapshots", OLD.plusSeconds(++built));
        }

        assertThat(prune(true)).as(stderr()).isEqualTo(0);

        assertThat(artifactory.files())
                .as("0.5.0~snapshot.290 < 0.5.0 < 0.5.1~snapshot.2 are the three newest")
                .containsExactlyInAnyOrder(
                        deb("porelo-agent-pi", "0.5.0~snapshot.290"),
                        deb("porelo-agent-pi", "0.5.0"),
                        deb("porelo-agent-pi", "0.5.1~snapshot.2"));
    }

    @Test
    void aDryRunDeletesNothingAndListsWhatWouldGo() {
        for (int build = 1; build <= 4; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
        }
        final List<String> before = artifactory.files();

        assertThat(prune(false)).as(stderr()).isEqualTo(0);

        assertThat(artifactory.files()).as("nothing is deleted").isEqualTo(before);
        assertThat(stdout())
                .as("what would go is listed")
                .contains("delete " + deb("porelo", "0.5.0~snapshot.1"))
                .contains("nothing was deleted");
    }

    @Test
    void aTokenThatCannotDeleteDeletesNothingAndNamesTheProbeLeft() {
        for (int build = 1; build <= 4; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
        }
        artifactory.deleteRefused = true;
        final List<String> before = artifactory.files();

        assertThat(prune(true)).as(stdout()).isEqualTo(Stop.REFUSED);

        assertThat(artifactory.files())
                .as("no package goes, the probe is left")
                .containsAll(before)
                .contains(PruneSnapshots.DEB + "/prune-probe/run-1.txt");
        assertThat(stderr())
                .as("the probe left is named")
                .contains("porelo-dist-deb/prune-probe/run-1.txt is left");
    }

    @Test
    void aProbeArtifactoryDoesNotAnswerIsNoRefusal() {
        artifactory.putUnanswered = true;

        assertThat(prune(true))
                .as("a 5xx is unanswered, not refused: " + stderr())
                .isEqualTo(Stop.UNANSWERED);
        assertThat(stderr()).contains("Artifactory did not answer the probe");
    }

    @Test
    void aReleasesIndexThatCannotBeReadDeletesNothing() {
        for (int build = 1; build <= 4; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
        }
        artifactory.releasesIndexMissing = true;
        final List<String> before = artifactory.files();

        assertThat(prune(true)).as(stdout()).isEqualTo(Stop.UNANSWERED);

        assertThat(artifactory.files()).as("nothing is deleted").isEqualTo(before);
    }

    // Prevents a run from waiting without end on an index that no longer drops anything.
    @Test
    void anIndexThatStopsDroppingDeletedFilesFailsTheRun() {
        for (int build = 1; build <= 4; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
            artifactory.rpm("porelo", "0.5.0~snapshot." + build, OLD.plusSeconds(build));
        }
        artifactory.indexesStale = true;

        assertThat(prune(true)).as(stdout()).isEqualTo(Stop.REFUSED);

        assertThat(slept)
                .as("each index is given the wait once, as it never shrinks")
                .isEqualTo(PruneSnapshots.INDEX_WAIT.multipliedBy(2));
        assertThat(stderr())
                .as("what is still listed is named")
                .contains(
                        "still listed by its index after it was deleted: "
                                + deb("porelo", "0.5.0~snapshot.1"))
                .contains(
                        "still listed by its index after it was deleted: "
                                + rpm("porelo", "0.5.0~snapshot.1"));
    }

    // Prevents a run from failing on an index that Artifactory rewrites by itself, a few files at
    // a time, for longer than one wait: it needs no right to ask for a recalculation.
    @Test
    void anIndexThatKeepsShrinkingIsFollowedUntilItListsNoDeletedFile() {
        for (int build = 1; build <= 40; build++) {
            artifactory.rpm("porelo", "0.5.0~snapshot." + build, OLD.plusSeconds(build));
        }
        artifactory.indexesStale = true;
        artifactory.droppedPerPoll = 1;

        assertThat(prune(true)).as(stderr()).isEqualTo(0);

        assertThat(slept)
                .as("followed past one wait, since each look found fewer")
                .isGreaterThan(PruneSnapshots.INDEX_WAIT);
        assertThat(stdout()).contains("index  porelo-dist-rpm followed");
    }

    @Test
    void aReleasesIndexThatListsNoReleaseOfThePoolDeletesNothing() {
        for (int build = 1; build <= 4; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
        }
        artifactory.deb("porelo", "0.4.0", "releases", OLD);
        // Answered, but empty, as an index being rewritten might be.
        artifactory.releasesIndexEmpty = true;
        final List<String> before = artifactory.files();

        assertThat(prune(true)).as(stdout()).isEqualTo(Stop.UNANSWERED);

        assertThat(artifactory.files()).as("nothing is deleted").isEqualTo(before);
        assertThat(stderr())
                .as("the release it does not list is named")
                .contains("porelo_0.4.0_amd64.deb");
    }

    @Test
    void theNewestBuildsStayThoughAnOlderNamingSortsAboveThem() {
        // 0.5.1-snapshot.N sorts above 0.5.1~snapshot.M for dpkg and rpm alike, though built before
        // it.
        for (int build = 90; build <= 92; build++) {
            artifactory.deb(
                    "porelo-matrix-homeserver",
                    "0.5.1-snapshot." + build,
                    "snapshots",
                    OLD.minus(Duration.ofDays(10)).plusSeconds(build));
        }
        for (int build = 100; build <= 102; build++) {
            artifactory.deb(
                    "porelo-matrix-homeserver",
                    "0.5.1~snapshot." + build,
                    "snapshots",
                    OLD.plusSeconds(build));
        }

        assertThat(prune(true)).as(stderr()).isEqualTo(0);

        assertThat(artifactory.files())
                .as("the three built last stay beside the three that sort highest")
                .contains(
                        deb("porelo-matrix-homeserver", "0.5.1~snapshot.100"),
                        deb("porelo-matrix-homeserver", "0.5.1~snapshot.101"),
                        deb("porelo-matrix-homeserver", "0.5.1~snapshot.102"),
                        deb("porelo-matrix-homeserver", "0.5.1-snapshot.92"));
    }

    @Test
    void anIndexGoneAfterADeletionFailsTheRun() {
        for (int build = 1; build <= 4; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
            artifactory.rpm("porelo", "0.5.0~snapshot." + build, OLD.plusSeconds(build));
        }
        artifactory.indexesGoneAfterDelete = true;

        assertThat(prune(true)).as(stdout()).isEqualTo(Stop.REFUSED);

        assertThat(stderr())
                .as("a missing index is not one that followed")
                .contains(
                        "still listed by its index after it was deleted: "
                                + deb("porelo", "0.5.0~snapshot.1"))
                .contains(
                        "still listed by its index after it was deleted: "
                                + rpm("porelo", "0.5.0~snapshot.1"));
    }

    @Test
    void aDebianFileWithNoChannelStopsTheRunBeforeAnyDeletion() {
        for (int build = 1; build <= 4; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
        }
        artifactory.file(deb("porelo", "0.3.0"), OLD, Map.of());
        final List<String> before = artifactory.files();

        assertThat(prune(true)).as(stdout()).isEqualTo(Stop.UNANSWERED);

        assertThat(artifactory.files()).as("nothing is deleted").isEqualTo(before);
        assertThat(stderr()).as("the file is named").contains("porelo_0.3.0_amd64.deb");
    }

    @Test
    void aDebianFileOfAnotherArchitectureIsNeverDeleted() {
        for (int build = 1; build <= 4; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
        }
        final String other = PruneSnapshots.DEB + "/pool/main/p/porelo/porelo_0.4.0_riscv64.deb";
        // No index of it is read, so its release would never be recognised.
        artifactory.file(
                other,
                OLD,
                Map.of(
                        "deb.distribution", List.of("snapshots"),
                        "deb.architecture", List.of("riscv64"),
                        "deb.name", List.of("porelo"),
                        "deb.version", List.of("0.4.0")));

        assertThat(prune(true)).as(stderr()).isEqualTo(0);

        assertThat(artifactory.files()).as("the riscv64 file stays").contains(other);
    }

    /** One arm64 package, in the index of its channel's releases when that is its channel. */
    private String arm64(String version, String channel, Instant created, boolean indexed) {
        final String path = "pool/main/p/porelo/porelo_" + version + "_arm64.deb";
        artifactory.file(
                PruneSnapshots.DEB + "/" + path,
                created,
                Map.of(
                        "deb.distribution", List.of(channel),
                        "deb.architecture", List.of("arm64"),
                        "deb.name", List.of("porelo"),
                        "deb.version", List.of(version)));
        if (indexed) {
            artifactory.releasesIndex.add(path);
        }
        return PruneSnapshots.DEB + "/" + path;
    }

    // Prevents arm64 snapshots from piling up, and a version of one architecture from pushing out
    // the other's.
    @Test
    void prunesArm64ByTheSameRuleCountingVersionsOverBothArchitectures() {
        for (final int build : new int[] {1, 2, 5, 6}) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
        }
        for (final int build : new int[] {1, 3, 4, 6}) {
            arm64("0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build), false);
        }
        final String release = arm64("0.4.0", "releases", OLD, true);
        // Marked a snapshot, but arm64's releases index lists it: the index wins.
        final String marked = arm64("0.3.9", "snapshots", OLD, true);

        assertThat(prune(true)).as(stderr()).isEqualTo(0);

        assertThat(artifactory.files())
                .as("the versions 4, 5 and 6, whichever architecture has them, and the releases")
                .containsExactlyInAnyOrder(
                        release,
                        marked,
                        deb("porelo", "0.5.0~snapshot.5"),
                        deb("porelo", "0.5.0~snapshot.6"),
                        deb("porelo", "0.5.0~snapshot.4").replace("_amd64", "_arm64"),
                        deb("porelo", "0.5.0~snapshot.6").replace("_amd64", "_arm64"));
    }

    // Prevents a released arm64 package from being taken for a snapshot while its index is gone.
    @Test
    void anArm64ReleaseWithoutAnArm64IndexStopsTheRunBeforeAnyDeletion() {
        for (int build = 1; build <= 4; build++) {
            arm64("0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build), false);
        }
        arm64("0.4.0", "releases", OLD, false);
        final List<String> before = artifactory.files();

        assertThat(prune(true)).as(stdout()).isEqualTo(Stop.UNANSWERED);

        assertThat(artifactory.files()).as("nothing is deleted").isEqualTo(before);
        assertThat(stderr()).contains("index of arm64").contains("porelo_0.4.0_arm64.deb");
    }

    @Test
    void aPackageForEveryArchitectureIsPrunedLikeTheOthers() {
        // As porelo-matrix-homeserver's: the amd64 index lists it.
        for (int build = 1; build <= 4; build++) {
            artifactory.file(
                    PruneSnapshots.DEB
                            + "/pool/main/p/porelo-matrix-homeserver/porelo-matrix-homeserver_0.5.0~snapshot."
                            + build
                            + "_all.deb",
                    OLD.plusSeconds(build),
                    Map.of(
                            "deb.distribution", List.of("snapshots"),
                            "deb.architecture", List.of("all"),
                            "deb.name", List.of("porelo-matrix-homeserver"),
                            "deb.version", List.of("0.5.0~snapshot." + build)));
        }

        assertThat(prune(true)).as(stderr()).isEqualTo(0);

        assertThat(artifactory.files())
                .as("the oldest beyond the newest three goes")
                .doesNotContain(
                        PruneSnapshots.DEB
                                + "/pool/main/p/porelo-matrix-homeserver/porelo-matrix-homeserver_0.5.0~snapshot.1_all.deb");
    }

    @Test
    void aTokenThatCannotDeleteInTheRpmRepositoryDeletesNothing() {
        for (int build = 1; build <= 4; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
        }
        artifactory.deleteRefusedIn = PruneSnapshots.RPM;
        final List<String> before = artifactory.files();

        assertThat(prune(true)).as(stdout()).isEqualTo(Stop.REFUSED);

        assertThat(artifactory.files()).as("no Debian package goes either").containsAll(before);
        assertThat(stderr())
                .as("the RPM probe is named")
                .contains("porelo-dist-rpm/prune-probe/run-1.txt is left");
    }

    @Test
    void aDeleteAnsweredButNotDoneStopsTheRun() {
        for (int build = 1; build <= 4; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
        }
        artifactory.probeDeleteIgnored = true;

        assertThat(prune(true)).as(stdout()).isEqualTo(Stop.REFUSED);

        assertThat(artifactory.files())
                .as("no package goes")
                .contains(deb("porelo", "0.5.0~snapshot.1"));
    }

    @Test
    void touchesNoFileButThePackagesThemselves() {
        for (int build = 1; build <= 4; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
            artifactory.rpm("porelo", "0.5.0~snapshot." + build, OLD.plusSeconds(build));
        }
        final String debBill = PruneSnapshots.DEB + "/pool/main/p/porelo/porelo.cdx.json";
        final String rpmBill = PruneSnapshots.RPM + "/snapshots/porelo.cdx.json";
        artifactory.file(debBill, OLD, Map.of());
        artifactory.file(rpmBill, OLD, Map.of());

        assertThat(prune(true)).as(stderr()).isEqualTo(0);

        assertThat(artifactory.files()).as("the bills stay").contains(debBill, rpmBill);
    }

    @Test
    void aVersionWithOneYoungFileStaysWhole() {
        for (int build = 1; build <= 4; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", OLD.plusSeconds(build));
        }
        // Three newer versions, built after the young file, so it is not among the newest by time
        // either.
        for (int build = 5; build <= 7; build++) {
            artifactory.deb(
                    "porelo", "0.5.0~snapshot." + build, "snapshots", YOUNG.plusSeconds(build));
        }
        final String young =
                PruneSnapshots.DEB + "/pool/main/p/porelo/porelo_0.5.0~snapshot.1_all.deb";
        artifactory.file(
                young,
                YOUNG,
                Map.of(
                        "deb.distribution", List.of("snapshots"),
                        "deb.architecture", List.of("amd64"),
                        "deb.name", List.of("porelo"),
                        "deb.version", List.of("0.5.0~snapshot.1")));

        assertThat(prune(true)).as(stderr()).isEqualTo(0);

        assertThat(artifactory.files())
                .as("both files of the version stay")
                .contains(young, deb("porelo", "0.5.0~snapshot.1"));
    }

    /** How long the pruning waited for its indexes. */
    private Duration slept = Duration.ZERO;

    private int prune(boolean delete) {
        return new PruneSnapshots(
                        artifactory,
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8),
                        duration -> {
                            slept = slept.plus(duration);
                            artifactory.poll();
                        })
                .run(delete, NOW, "run-1");
    }

    private static String deb(String name, String version) {
        return PruneSnapshots.DEB
                + "/pool/main/p/"
                + name
                + "/"
                + name
                + "_"
                + version
                + "_amd64.deb";
    }

    private static String rpm(String name, String version) {
        return PruneSnapshots.RPM + "/snapshots/" + name + "-" + version + "-1.x86_64.rpm";
    }

    private String stdout() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8) + stdout();
    }

    /**
     * Artifactory as the pruning sees it: files with a time and properties, two indexes per
     * repository.
     */
    private static final class StandIn implements Artifactory {

        private record Stored(Instant created, Map<String, List<String>> properties) {}

        /** By "repository/path". */
        private final Map<String, Stored> stored = new LinkedHashMap<>();

        private final Set<String> releasesIndex = new TreeSet<>();

        /** What each index lists, as it was before any deletion while stale. */
        private final Set<String> staleListing = new TreeSet<>();

        private boolean deleteRefused;

        private boolean releasesIndexMissing;

        private boolean indexesStale;

        /** How many deleted files a stale index drops between two looks. */
        private int droppedPerPoll;

        private boolean releasesIndexEmpty;

        /** A repository whose deletes are refused; the other's are not. */
        private String deleteRefusedIn = "";

        /** A delete answered as done that leaves the probe where it was. */
        private boolean probeDeleteIgnored;

        /** The snapshots' indexes answer 404 once anything was deleted. */
        private boolean indexesGoneAfterDelete;

        private boolean deletedAny;

        void file(String key, Instant created, Map<String, List<String>> properties) {
            stored.put(key, new Stored(created, properties));
        }

        void deb(String name, String version, String channels, Instant created) {
            stored.put(
                    PruneSnapshotsTest.deb(name, version),
                    new Stored(
                            created,
                            Map.of(
                                    "deb.distribution", List.of(channels.split(",")),
                                    "deb.architecture", List.of("amd64"),
                                    "deb.name", List.of(name),
                                    "deb.version", List.of(version))));
            if (channels.equals("releases")) {
                releasesIndex.add(
                        PruneSnapshotsTest.deb(name, version)
                                .substring(PruneSnapshots.DEB.length() + 1));
            }
        }

        void rpm(String name, String version, Instant created) {
            stored.put(PruneSnapshotsTest.rpm(name, version), new Stored(created, Map.of()));
        }

        List<String> files() {
            return new ArrayList<>(stored.keySet());
        }

        @Override
        public Optional<List<Child>> children(String repository, String folder) {
            final String prefix = repository + "/" + folder + "/";
            final Set<String> names = new TreeSet<>();
            final Set<String> folders = new TreeSet<>();
            for (String key : stored.keySet()) {
                if (key.startsWith(prefix)) {
                    final String rest = key.substring(prefix.length());
                    if (rest.contains("/")) {
                        folders.add(rest.substring(0, rest.indexOf('/')));
                    } else {
                        names.add(rest);
                    }
                }
            }
            // The pool and the RPM channel's folder are there in the real repositories, empty or
            // not.
            final boolean always =
                    (repository + "/" + folder)
                                    .equals(PruneSnapshots.DEB + "/" + PruneSnapshots.POOL)
                            || (repository + "/" + folder)
                                    .equals(PruneSnapshots.RPM + "/snapshots");
            if (names.isEmpty() && folders.isEmpty() && !always) {
                return Optional.empty();
            }
            final List<Child> result = new ArrayList<>();
            folders.forEach(name -> result.add(new Child(name, true)));
            names.forEach(name -> result.add(new Child(name, false)));
            return Optional.of(result);
        }

        @Override
        public Instant created(String repository, String path) throws IOException {
            return file(repository, path).created();
        }

        @Override
        public Map<String, List<String>> properties(String repository, String path)
                throws IOException {
            return file(repository, path).properties();
        }

        private Stored file(String repository, String path) throws IOException {
            final Stored file = stored.get(repository + "/" + path);
            if (file == null) {
                throw new IOException(repository + "/" + path + ": HTTP 404");
            }
            return file;
        }

        /** The probe's put finds Artifactory not answering. */
        private boolean putUnanswered;

        @Override
        public void put(String repository, String path, byte[] body) throws IOException {
            if (putUnanswered) {
                throw new Artifactory.Unanswered("PUT " + repository + "/" + path + ": HTTP 503");
            }
            stored.put(repository + "/" + path, new Stored(NOW, Map.of()));
        }

        @Override
        public void upload(String target, java.nio.file.Path file, String properties) {
            throw new UnsupportedOperationException("the pruning uploads nothing");
        }

        @Override
        public byte[] call(String method, String path) {
            throw new UnsupportedOperationException("the pruning makes no raw call");
        }

        @Override
        public void delete(String repository, String path) throws IOException {
            if (deleteRefused || repository.equals(deleteRefusedIn)) {
                throw new IOException("DELETE " + repository + "/" + path + ": HTTP 403");
            }
            if (indexesStale && staleListing.isEmpty()) {
                staleListing.addAll(stored.keySet());
            }
            if (probeDeleteIgnored && path.startsWith(PruneSnapshots.PROBE_FOLDER + "/")) {
                return;
            }
            if (!path.startsWith(PruneSnapshots.PROBE_FOLDER + "/")) {
                deletedAny = true;
            }
            if (stored.remove(repository + "/" + path) == null) {
                throw new IOException("DELETE " + repository + "/" + path + ": HTTP 404");
            }
        }

        /** An index lists its own architecture's packages and those for every one. */
        private static boolean listedFor(String file, String architecture) {
            return file.endsWith("_" + architecture + ".deb") || file.endsWith("_all.deb");
        }

        private Set<String> listing() {
            return indexesStale && !staleListing.isEmpty() ? staleListing : stored.keySet();
        }

        @Override
        public Optional<String> debianPackages(
                String repository, String distribution, String architecture) {
            final StringBuilder index = new StringBuilder();
            if (!distribution.equals("releases") && indexesGoneAfterDelete && deletedAny) {
                return Optional.empty();
            }
            if (distribution.equals("releases")) {
                if (releasesIndexMissing) {
                    return Optional.empty();
                }
                if (releasesIndexEmpty) {
                    return Optional.of("");
                }
                if (architecture.equals("arm64")
                        && releasesIndex.stream().noneMatch(file -> file.endsWith("_arm64.deb"))) {
                    return Optional.empty();
                }
                releasesIndex.stream()
                        .filter(file -> listedFor(file, architecture))
                        .forEach(
                                file ->
                                        index.append("Package: x\nFilename: ")
                                                .append(file)
                                                .append("\n\n"));
                return Optional.of(index.toString());
            }
            for (String key : listing()) {
                if (key.startsWith(repository + "/pool/") && listedFor(key, architecture)) {
                    index.append("Package: x\nFilename: ")
                            .append(key.substring(repository.length() + 1))
                            .append("\n\n");
                }
            }
            return Optional.of(index.toString());
        }

        @Override
        public Optional<String> sha256(String target) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<String> rpmPrimary(String repository, String folder) {
            if (indexesGoneAfterDelete && deletedAny) {
                return Optional.empty();
            }
            final StringBuilder primary = new StringBuilder("<metadata>\n");
            final String prefix = repository + "/" + folder + "/";
            for (String key : listing()) {
                if (key.startsWith(prefix) && key.endsWith(".rpm")) {
                    primary.append("<package><location href=\"")
                            .append(key.substring(prefix.length()))
                            .append("\"/></package>\n");
                }
            }
            return Optional.of(primary.append("</metadata>\n").toString());
        }

        /** Artifactory rewriting its indexes by itself, as it does every half minute or so. */
        void poll() {
            final List<String> dropped =
                    staleListing.stream()
                            .filter(key -> !stored.containsKey(key))
                            .limit(droppedPerPoll)
                            .toList();
            dropped.forEach(staleListing::remove);
        }
    }
}
