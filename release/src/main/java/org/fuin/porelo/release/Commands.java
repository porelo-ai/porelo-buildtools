package org.fuin.porelo.release;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The commands this build knows, by name.
 *
 * <p>Each entry reads its own arguments; {@link Main} only looks one up and runs it.
 */
final class Commands {

    private static final Map<String, Command> ALL = registry();

    /** The commands this build knows, named in the refusal of one it does not. */
    static final List<String> NAMES = List.copyOf(ALL.keySet());

    private Commands() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Looks a command up.
     *
     * @param name what the command line named
     * @return the command, or {@code null} when this build does not know it
     */
    static @Nullable Command named(String name) {
        return ALL.get(name);
    }

    private static Map<String, Command> registry() {
        final Map<String, Command> all = new LinkedHashMap<>();
        all.put("compare-bills", BillCommands::compareBills);
        all.put("add-fetched-cli", BillCommands::addFetchedCli);
        all.put("add-component", BillCommands::addComponent);
        all.put("merge-tree-bill", BillCommands::mergeTreeBill);
        all.put("upstream-version", PinCommands::upstreamVersion);
        all.put("proven-legs", PinCommands::provenLegs);
        all.put("update", PinCommands::update);
        all.put("check-pin", PinCommands::checkPin);
        all.put(
                "check-actions",
                RepositoryChecks.root(
                        "check-actions [DIRECTORY, default .github]",
                        ".github",
                        false,
                        (call, root) -> new CheckActions(call.out(), call.err()).check(root)));
        all.put(
                "check-workflows",
                RepositoryChecks.root(
                        "check-workflows [DIRECTORY, default .github/workflows]",
                        ".github/workflows",
                        false,
                        (call, root) -> new CheckWorkflows(call.out(), call.err()).check(root)));
        all.put("check-shared", RepositoryChecks::checkShared);
        all.put(
                "check-citations",
                RepositoryChecks.root(
                        "check-citations [REPOSITORY ROOT, default .]",
                        ".",
                        true,
                        (call, root) -> new CheckCitations(call.out(), call.err()).check(root)));
        all.put(
                "check-providers",
                RepositoryChecks.root(
                        "check-providers [REPOSITORY ROOT, default .]",
                        ".",
                        false,
                        (call, root) -> new CheckProviders(call.out(), call.err()).check(root)));
        all.put("check-commits", RepositoryChecks::checkCommits);
        all.put("check-pushes", RepositoryChecks::checkPushes);
        all.put("check-doc-site", RepositoryChecks::checkDocSite);
        all.put("check-releases", RepositoryChecks::checkReleases);
        all.put(
                "check-readmes",
                RepositoryChecks.root(
                        "check-readmes [REPOSITORY ROOT, default .]",
                        ".",
                        false,
                        (call, root) -> new CheckReadmes(call.out(), call.err()).check(root)));
        all.put("check-deploy", RepositoryChecks::checkDeploy);
        all.put(
                "check-linkage",
                (rest, call) -> RepositoryChecks.checkLinkage(rest, call.out(), call.err()));
        all.put(
                "check-package-version",
                (rest, call) ->
                        RepositoryChecks.checkPackageVersion(
                                rest,
                                call.out(),
                                call.err(),
                                CheckPackageVersion.PackageMetadata.TOOLS));
        all.put(
                "check-package-notices",
                (rest, call) ->
                        RepositoryChecks.checkPackageNotices(
                                rest,
                                call.out(),
                                call.err(),
                                CheckPackageNotices.PackageFiles.TOOLS));
        all.put("third-party-notices", BillCommands::thirdPartyNotices);
        all.put(
                "check-snapshot-filter",
                RepositoryChecks.root(
                        "check-snapshot-filter [REPOSITORY ROOT, default .]",
                        ".",
                        false,
                        (call, root) ->
                                new CheckSnapshotFilter(call.out(), call.err()).check(root)));
        all.put(
                "check-upstream-snapshots",
                RepositoryChecks.root(
                        "check-upstream-snapshots [REPOSITORY ROOT, default .]",
                        ".",
                        false,
                        (call, root) ->
                                new CheckUpstreamSnapshots(call.out(), call.err()).check(root)));
        all.put("prune-snapshots", ArtifactoryRegistryCommands::pruneSnapshots);
        all.put("prune-folders", ArtifactoryRegistryCommands::pruneFolders);
        all.put("artifactory", ArtifactoryRegistryCommands::artifactory);
        all.put("pinned-mirror", ArtifactoryRegistryCommands::pinnedMirror);
        all.put(
                "check-fetches",
                RepositoryChecks.root(
                        "check-fetches [REPOSITORY ROOT, default .]",
                        ".",
                        true,
                        (call, root) -> new CheckFetches(call.out(), call.err()).check(root)));
        return all;
    }
}
