package org.fuin.porelo.release;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.cyclonedx.model.Component;

/**
 * Compares a freshly built bill with the published one, and says whether publishing may proceed
 * without a person.
 *
 * <p>Two things are not an update job's to decide: a third-party component that was not there
 * before, and a changed license. A known component in another version, or one that is gone, is only
 * listed. Exit codes: {@link #PUBLISH}, {@link #STOP}, {@link #UNANSWERED}.
 */
public final class CompareBills {

    /** Nothing needs deciding: publish. */
    public static final int PUBLISH = 0;

    /** Something changed that a person must look at. */
    public static final int STOP = 1;

    /** The comparison could not be made - never the same as "nothing changed". */
    public static final int UNANSWERED = 2;

    private final PrintStream out;

    private final PrintStream err;

    private final Web published;

    /**
     * A comparison that reports on two streams and reads the published bill from one place.
     *
     * @param out where the report goes
     * @param err where a comparison that could not be made is explained
     * @param published where the published bill is read from
     */
    public CompareBills(PrintStream out, PrintStream err, Web published) {
        this.out = Objects.requireNonNull(out, "out");
        this.err = Objects.requireNonNull(err, "err");
        this.published = Objects.requireNonNull(published, "published");
    }

    /**
     * Compares.
     *
     * @param built the bill this build wrote
     * @param address where the last published bill lives
     * @return {@link #PUBLISH}, {@link #STOP} or {@link #UNANSWERED}
     */
    public int compare(Path built, URI address) {
        final Bill now;
        try {
            now = Bill.read(Files.readAllBytes(built));
        } catch (IOException | IllegalArgumentException ex) {
            return unanswered("could not read the built bill - " + built + ": " + ex.getMessage());
        }
        final Optional<byte[]> body;
        try {
            body = published.read(address);
        } catch (IOException ex) {
            return unanswered("could not read the published bill - " + ex.getMessage());
        }
        if (body.isEmpty()) {
            out.println("nothing published yet, so there is nothing to compare - publishing");
            return PUBLISH;
        }
        final Bill before;
        try {
            before = Bill.read(body.get());
        } catch (IllegalArgumentException ex) {
            return unanswered(
                    "could not read the published bill - " + address + ": " + ex.getMessage());
        }
        return report(now.components(), before.components());
    }

    private int report(Map<String, Component> built, Map<String, Component> published) {
        final Map<String, List<Component>> now = byName(built);
        final Map<String, List<Component>> before = byName(published);
        final List<String> moved = new ArrayList<>();
        final List<String> added = new ArrayList<>();
        final List<String> removed = new ArrayList<>();
        final List<String> relicensed = new ArrayList<>();

        now.forEach(
                (name, versions) -> {
                    final List<Component> old = before.getOrDefault(name, List.of());
                    if (old.isEmpty()) {
                        versions.forEach(one -> added.add(line(one)));
                        return;
                    }
                    if (!versions(old).equals(versions(versions))
                            || !identities(old).equals(identities(versions))) {
                        moved.add(
                                name
                                        + " "
                                        + String.join(", ", versions(old))
                                        + " -> "
                                        + String.join(", ", versions(versions))
                                        + "   "
                                        + shown(licenses(versions)));
                    }
                    relicensed.addAll(relicensed(old, versions));
                });
        before.forEach(
                (name, versions) -> {
                    if (!now.containsKey(name)) {
                        versions.forEach(one -> removed.add(line(one)));
                    }
                });

        moved.forEach(line -> out.println("  moved     " + line));
        added.forEach(line -> out.println("  added     " + line));
        removed.forEach(line -> out.println("  removed   " + line));
        relicensed.forEach(line -> out.println("  relicensed " + line));

        if (!added.isEmpty() || !relicensed.isEmpty()) {
            out.println();
            out.println("STOP: " + added.size() + " added, " + relicensed.size() + " relicensed.");
            out.println(
                    "New third-party code or a changed license is not something to decide automatically.");
            return STOP;
        }
        out.println(
                moved.isEmpty() && removed.isEmpty()
                        ? "the same "
                                + built.size()
                                + " components, unchanged licenses - publishing"
                        : "no new component and no changed license - publishing");
        return PUBLISH;
    }

    /**
     * Finds the versions of one component whose license is not the one it had.
     *
     * <p>A version that arrived takes the place of one that left under the same license. Where one
     * left under another, the license changed, even to one a further version has; where none is
     * left over, the version is an additional one and may have any license the component had.
     */
    private static List<String> relicensed(List<Component> before, List<Component> now) {
        final List<Component> replaced = new ArrayList<>(before);
        final List<Component> arrived = new ArrayList<>();
        final List<String> changed = new ArrayList<>();
        for (final Component is : now) {
            // By version, not by purl: a digest in it may have changed along with the license.
            final List<Component> same =
                    replaced.stream()
                            .filter(was -> Objects.equals(was.getVersion(), is.getVersion()))
                            .toList();
            if (same.isEmpty()) {
                arrived.add(is);
                continue;
            }
            final Optional<Component> kept = withLicenseOf(is, same);
            replaced.remove(kept.orElse(same.getFirst()));
            if (kept.isEmpty()) {
                changed.add(change(is, same));
            }
        }
        arrived.removeIf(
                is -> {
                    final Optional<Component> same = withLicenseOf(is, replaced);
                    same.ifPresent(replaced::remove);
                    return same.isPresent();
                });
        for (final Component is : arrived) {
            if (!replaced.isEmpty()) {
                changed.add(change(is, replaced));
            } else if (withLicenseOf(is, before).isEmpty()) {
                changed.add(change(is, before));
            }
        }
        return changed;
    }

    private static Optional<Component> withLicenseOf(Component one, List<Component> among) {
        return among.stream()
                .filter(other -> Bill.licenses(other).equals(Bill.licenses(one)))
                .findFirst();
    }

    private static String change(Component is, List<Component> before) {
        return Bill.identity(is)
                + ": "
                + listed(licenses(before))
                + " -> "
                + listed(Bill.licenses(is));
    }

    private static Map<String, List<Component>> byName(Map<String, Component> components) {
        final Map<String, List<Component>> named = new TreeMap<>();
        components
                .values()
                .forEach(
                        one ->
                                named.computeIfAbsent(
                                                Bill.unversioned(one), name -> new ArrayList<>())
                                        .add(one));
        return named;
    }

    private static Set<String> identities(List<Component> components) {
        return components.stream()
                .map(Bill::identity)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static Set<String> versions(List<Component> components) {
        return components.stream()
                .map(one -> String.valueOf(one.getVersion()))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static Set<String> licenses(List<Component> components) {
        return components.stream()
                .flatMap(one -> Bill.licenses(one).stream())
                .collect(Collectors.toCollection(TreeSet::new));
    }

    // The license goes on the line: an added component's has been compared with nothing.
    private static String line(Component one) {
        return Bill.identity(one) + "   " + shown(Bill.licenses(one));
    }

    private static String shown(Set<String> licenses) {
        return licenses.isEmpty() ? "NO LICENSE DECLARED" : String.join(", ", licenses);
    }

    private static String listed(Set<String> licenses) {
        return licenses.isEmpty() ? "none" : String.join(", ", licenses);
    }

    private int unanswered(String reason) {
        err.println(reason);
        err.println("This is not the same as 'nothing changed'.");
        return UNANSWERED;
    }
}
