package org.fuin.porelo.release;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Refuses a shared block whose text no longer fits the hash its markers carry, and an {@code
 * .editorconfig} that is not the shared one.
 *
 * <p>A block shared by several repositories is changed in one place first and copied byte for byte;
 * its markers carry the first 16 hex digits of the SHA-256 of the lines strictly between them, each
 * ending in a newline, so a copy edited on its own shows. Every block a file holds is checked, each
 * name may appear once, and a file with none is refused.
 *
 * <p>A file named {@code .editorconfig} is compared line for line with the copy this tool carries,
 * the code style every repository shares; a repository requires it by naming it, and one that is
 * named but missing is refused.
 *
 * <p>So is every file of {@code .github/actions/porelo-fetch}, the shared scripts and lists for
 * fetching, which a repository copies whole and unchanged from porelo-buildtools, since their steps
 * run before there is Java. A repository that holds the folder has it compared even when the call
 * does not name it: no file missing, none changed, none added, none a link. While the copies move,
 * the whole state before is taken too, by {@link SharedBefore}, and named as still to be copied.
 *
 * <p>So are a repository's copies of the job that moves its pinned distribution packages, by {@link
 * SharedPackages}, even when the call does not name them.
 *
 * <p>A directory named, and a repository's {@code .agents/skills} even when the call does not name
 * it, is checked by {@link SharedSkills}; each skill a shared block's table of skills to load names
 * must be there whole.
 */
final class CheckShared {

    private static final Pattern BEGIN =
            Pattern.compile("^> \\*\\*BEGIN (.+?)\\*\\* · sha256 `([0-9a-f]{16})`.*$");

    private static final Pattern END =
            Pattern.compile("^> \\*\\*END (.+?)\\*\\* · sha256 `([0-9a-f]{16})`.*$");

    /**
     * The name a repository's code style file has, compared whole with {@link
     * #SHARED_EDITORCONFIG}.
     */
    static final String EDITORCONFIG = ".editorconfig";

    /** The file whose shared blocks name the skills to load. */
    static final String RULES = "AGENTS.md";

    /** Where on the class path the shared {@code .editorconfig} is. */
    static final String SHARED_EDITORCONFIG = "/org/fuin/porelo/release/.editorconfig";

    /** Where a repository holds the shared scripts and lists for fetching, from its root. */
    static final Path FETCH = Path.of(".github", "actions", "porelo-fetch");

    /** The files of {@link #FETCH}, all of them. */
    static final List<String> FETCH_FILES =
            List.of(
                    "image/action.yml",
                    "mirrors/debian-security.list",
                    "mirrors/debian.list",
                    "mirrors/fedora.list",
                    "mirrors/ubuntu-arm64.list",
                    "mirrors/ubuntu.list",
                    "packages/action.yml",
                    "pinned.sh",
                    "porelo-image.sh",
                    "porelo-packages.sh",
                    "wrapper-dist.sh");

    /** Where on the class path the shared files of {@link #FETCH} are. */
    static final String SHARED_FETCH = "/org/fuin/porelo/release/porelo-fetch/";

    private final PrintStream out;

    private final PrintStream err;

    /**
     * Constructor.
     *
     * @param out where the result goes
     * @param err where a refusal goes
     */
    CheckShared(PrintStream out, PrintStream err) {
        this.out = out;
        this.err = err;
    }

    /**
     * Checks every shared block in each file.
     *
     * @param files usually {@code AGENTS.md}, {@code .AGENTS.md} where it exists, and {@code
     *     .editorconfig}; a directory is a skills directory
     * @return 0 when every block fits its hash and every {@code .editorconfig} is the shared one,
     *     {@link Stop#REFUSED} when one does not, a marker is missing or a named {@code
     *     .editorconfig} is missing, {@link Stop#UNANSWERED} when a file cannot be read
     */
    int check(List<Path> files) {
        return check(files, Path.of(""));
    }

    /**
     * Checks what a repository holds of the shared files when the call names none: its {@link
     * #RULES} and its {@link #EDITORCONFIG} where each exists, and its {@link #FETCH}, its {@link
     * SharedPackages} and its {@link SharedSkills#DIRECTORY} as {@link #check(List, Path)} always
     * does.
     *
     * @param root the repository's root
     * @return as {@link #check(List)}, and {@link Stop#UNANSWERED} when the repository holds none
     *     of them, since then nothing was checked
     */
    int checkRepository(Path root) {
        final List<Path> files = new ArrayList<>();
        for (final String name : List.of(RULES, EDITORCONFIG)) {
            final Path file = root.resolve(name);
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                files.add(file);
            }
        }
        final boolean packages;
        try {
            packages = SharedPackages.concerns(root);
        } catch (IOException ex) {
            err.println("could not read the package lists: " + ex.getMessage());
            return Stop.UNANSWERED;
        }
        if (files.isEmpty()
                && !packages
                && !Files.exists(root.resolve(FETCH), LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(root.resolve(SharedSkills.DIRECTORY), LinkOption.NOFOLLOW_LINKS)) {
            err.println(
                    "nothing to check: "
                            + root.toAbsolutePath().normalize()
                            + " holds no "
                            + RULES
                            + ", no "
                            + EDITORCONFIG
                            + ", no "
                            + FETCH
                            + ", no list in "
                            + SharedPackages.LISTS
                            + " and no "
                            + SharedSkills.DIRECTORY);
            return Stop.UNANSWERED;
        }
        return check(files, root);
    }

    /**
     * Checks every shared block in each file, the repository's {@link #FETCH} if it holds it, and
     * its {@link SharedPackages} if it has a list.
     *
     * @param files the files named
     * @param root the repository's root, where an unnamed {@link #FETCH} is looked for
     * @return as {@link #check(List)}
     */
    int check(List<Path> files, Path root) {
        // Each file once, however it is named; a link counts as held, and is refused below.
        final java.util.Set<Path> seen = new java.util.HashSet<>();
        final List<Path> all = new ArrayList<>();
        final List<String> folderFaults = new ArrayList<>();
        // Each skills directory once, by its absolute path, with the form it was named in.
        final Map<Path, Path> skills = new LinkedHashMap<>();
        for (final Path file : files) {
            final Path absolute = file.toAbsolutePath().normalize();
            final Path name = file.getFileName();
            final Path parent = absolute.getParent();
            if (name != null && name.toString().equals(SharedSkills.SKILL) && parent != null) {
                // A skill's own file is checked with its whole skills directory.
                final Path directory = parent.getParent();
                if (directory != null) {
                    skills.putIfAbsent(directory, directory);
                    continue;
                }
            }
            if (absolute.endsWith(FETCH)) {
                // Named as a folder, it is checked whole, and missing files are named.
                fetchFolder(file, seen, all, folderFaults);
            } else if (Files.isDirectory(file) || absolute.endsWith(SharedSkills.DIRECTORY)) {
                skills.putIfAbsent(absolute, file);
            } else if (seen.add(absolute)) {
                all.add(file);
            }
        }
        final Path fetch = root.resolve(FETCH);
        if (Files.exists(fetch, LinkOption.NOFOLLOW_LINKS)) {
            fetchFolder(fetch, seen, all, folderFaults);
        }
        // The skills of the root and of every repository whose rules are named go with them, a link
        // in
        // their place too, so it is refused rather than passed over.
        final List<Path> bases = new ArrayList<>(List.of(root));
        for (final Path file : all) {
            final Path parent = file.toAbsolutePath().normalize().getParent();
            final Path name = file.getFileName();
            if (parent != null && name != null && name.toString().equals(RULES)) {
                bases.add(parent);
            }
        }
        for (final Path base : bases) {
            final Path directory = base.resolve(SharedSkills.DIRECTORY);
            if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                skills.putIfAbsent(directory.toAbsolutePath().normalize(), directory);
            }
        }
        // And the rules of every repository whose skills are checked, whose tables name them.
        for (final Path directory : skills.keySet()) {
            final Path rules = rootOf(directory, root).resolve(RULES);
            if (Files.isRegularFile(rules) && seen.add(rules.toAbsolutePath().normalize())) {
                all.add(rules);
            }
        }
        final List<String> faults = new ArrayList<>(new java.util.LinkedHashSet<>(folderFaults));
        final List<String> fine = new ArrayList<>();
        // Per skills directory, the skills the tables of its repository's rules name.
        final Map<Path, java.util.Set<String>> named = new LinkedHashMap<>();
        // Per shared folder a file lies in, whether it is the whole state before.
        final Map<Path, Boolean> before = new LinkedHashMap<>();
        for (final Path file : all) {
            final String whole = wholeOf(file);
            if (whole != null && whole.startsWith(SHARED_FETCH)) {
                final Path folder = fetchOf(file, whole.substring(SHARED_FETCH.length()));
                final Boolean known = before.get(folder);
                final boolean old = known == null ? SharedBefore.holdsFetch(folder) : known;
                if (old) {
                    if (known == null) {
                        fine.add(SharedBefore.line(folder, FETCH));
                    }
                    before.put(folder, true);
                    continue;
                }
                before.put(folder, false);
            }
            if (whole != null && Files.isSymbolicLink(file)) {
                faults.add(
                        file
                                + ": a link; the repository carries a copy of the shared "
                                + nameOf(whole)
                                + ", which a checkout of it alone holds");
                continue;
            }
            if (whole != null && Files.isDirectory(file)) {
                // Named by the folder's own check, or here when the file was named itself.
                faults.add(file + ": a folder in place of the shared " + nameOf(whole));
                continue;
            }
            if (whole != null && !Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                faults.add(
                        file
                                + ": missing; the repository carries the shared "
                                + nameOf(whole)
                                + " as porelo-release has it");
                continue;
            }
            final List<String> lines;
            try {
                lines = List.of(Files.readString(file, StandardCharsets.UTF_8).split("\n", -1));
            } catch (IOException ex) {
                err.println("could not read " + file + ": " + ex.getMessage());
                return Stop.UNANSWERED;
            }
            if (whole != null) {
                final List<String> shared;
                try {
                    shared = shared(whole);
                } catch (IOException ex) {
                    err.println(
                            "could not read the shared "
                                    + nameOf(whole)
                                    + " "
                                    + whole
                                    + ": "
                                    + ex.getMessage());
                    return Stop.UNANSWERED;
                }
                compare(file, nameOf(whole), lines, shared, faults, fine);
            } else {
                final Path parent = file.toAbsolutePath().normalize().getParent();
                check(
                        file,
                        lines,
                        faults,
                        fine,
                        named.computeIfAbsent(
                                (parent == null ? root.toAbsolutePath() : parent)
                                        .resolve(SharedSkills.DIRECTORY),
                                key -> new java.util.LinkedHashSet<>()));
            }
        }
        try {
            SharedPackages.check(root, faults, fine);
        } catch (IOException ex) {
            err.println("could not read the shared package job: " + ex.getMessage());
            return Stop.UNANSWERED;
        }
        // Per skills directory, the shared skills found whole in it.
        final Map<Path, java.util.Set<String>> whole = new LinkedHashMap<>();
        try {
            for (final Map.Entry<Path, Path> directory : skills.entrySet()) {
                SharedSkills.check(
                        rootOf(directory.getKey(), root),
                        directory.getValue(),
                        whole.computeIfAbsent(directory.getKey(), key -> new java.util.HashSet<>()),
                        faults,
                        fine);
            }
        } catch (IOException ex) {
            err.println("could not read the skills: " + ex.getMessage());
            return Stop.UNANSWERED;
        }
        for (final Map.Entry<Path, java.util.Set<String>> table : named.entrySet()) {
            final Path key = table.getKey().toAbsolutePath().normalize();
            SharedSkills.present(
                    skills.getOrDefault(key, table.getKey()),
                    table.getValue(),
                    whole.getOrDefault(key, java.util.Set.of()),
                    faults);
        }
        if (!faults.isEmpty()) {
            faults.forEach(err::println);
            err.println(
                    faults.size()
                            + " fault(s). A shared block or file is changed in the channel first and copied"
                            + " byte for byte; a block's markers carry the hash of the lines between them:");
            err.println(
                    "    sed -n '/^> \\*\\*BEGIN <name>\\*\\*/,/^> \\*\\*END <name>\\*\\*/p' FILE | sed '1d;$d'"
                            + " | sha256sum | cut -c1-16");
            err.println(
                    "A shared skill's markers carry the hash of its frontmatter, the lines between its '---',"
                            + " followed by those lines:");
            err.println(
                    "    { sed -n '2,/^---$/p' SKILL.md | sed '$d'; sed -n '/^> \\*\\*BEGIN /,/^> \\*\\*END /p'"
                            + " SKILL.md | sed '1d;$d'; } | sha256sum | cut -c1-16");
            return Stop.REFUSED;
        }
        fine.forEach(out::println);
        return 0;
    }

    /** The resource a file is compared with whole, or {@code null} for a file of blocks. */
    private static @Nullable String wholeOf(Path file) {
        final Path name = file.getFileName();
        if (name != null && name.toString().equals(EDITORCONFIG)) {
            return SHARED_EDITORCONFIG;
        }
        final Path absolute = file.toAbsolutePath().normalize();
        for (final String shared : FETCH_FILES) {
            if (absolute.endsWith(FETCH.resolve(shared))) {
                return SHARED_FETCH + shared;
            }
        }
        return null;
    }

    /** The shared folder a file lies in, by the file's name in it. */
    private static Path fetchOf(Path file, String shared) {
        Path folder = file.toAbsolutePath().normalize();
        for (int up = Path.of(shared).getNameCount(); up > 0; up--) {
            folder = java.util.Objects.requireNonNull(folder.getParent(), "a file of the folder");
        }
        return folder;
    }

    /** Adds the shared files a folder must hold, and a fault for all else it holds. */
    private static void fetchFolder(
            Path folder, java.util.Set<Path> seen, List<Path> all, List<String> faults) {
        if (Files.isSymbolicLink(folder)) {
            faults.add(folder + ": a link; the repository carries a copy of the shared " + FETCH);
            return;
        }
        for (final String shared : FETCH_FILES) {
            final Path file = folder.resolve(shared);
            if (seen.add(file.toAbsolutePath().normalize())) {
                all.add(file);
            }
        }
        if (!Files.isDirectory(folder)) {
            return;
        }
        // A link is walked as itself, never followed, so one in place of a folder shows here.
        try (java.util.stream.Stream<Path> held = Files.walk(folder)) {
            held.filter(path -> !sharedPlace(folder, path))
                    .filter(path -> !path.equals(folder))
                    .sorted()
                    .forEach(
                            path ->
                                    faults.add(
                                            path
                                                    + ": not one of the shared "
                                                    + FETCH
                                                    + " porelo-release carries"));
        } catch (IOException | java.io.UncheckedIOException ex) {
            faults.add(folder + ": could not be read: " + ex.getMessage());
        }
    }

    /** Whether a path is a shared file, as a file, or a folder that holds one. */
    private static boolean sharedPlace(Path folder, Path path) {
        final String name = folder.relativize(path).toString().replace('\\', '/');
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            return FETCH_FILES.stream().anyMatch(shared -> shared.startsWith(name + "/"));
        }
        return FETCH_FILES.contains(name);
    }

    /** The root a skills directory belongs to, where its {@code .claude/skills} link is. */
    private static Path rootOf(Path directory, Path root) {
        final Path absolute = directory.toAbsolutePath().normalize();
        final Path parent = absolute.getParent();
        return absolute.endsWith(SharedSkills.DIRECTORY) && parent != null
                ? java.util.Objects.requireNonNullElse(parent.getParent(), root)
                : root;
    }

    private static String nameOf(String resource) {
        return resource.startsWith(SHARED_FETCH)
                ? FETCH.resolve(resource.substring(SHARED_FETCH.length())).toString()
                : EDITORCONFIG;
    }

    /**
     * Returns a shared file this tool carries, split into lines as a checked file is.
     *
     * @param resource where it is on the class path
     * @return its lines, the last one empty when the file ends in a newline
     * @throws IOException when it is not on the class path or cannot be read
     */
    private static List<String> shared(String resource) throws IOException {
        try (InputStream in = CheckShared.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("not on the class path");
            }
            return List.of(new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n", -1));
        }
    }

    private static void compare(
            Path file,
            String name,
            List<String> lines,
            List<String> shared,
            List<String> faults,
            List<String> fine) {
        final int common = Math.min(lines.size(), shared.size());
        for (int at = 0; at < common; at++) {
            if (!lines.get(at).equals(shared.get(at))) {
                faults.add(
                        differs(
                                file,
                                name,
                                at,
                                "'" + shared.get(at) + "'",
                                "'" + lines.get(at) + "'"));
                return;
            }
        }
        if (lines.size() != shared.size()) {
            faults.add(
                    differs(
                            file,
                            name,
                            common,
                            common < shared.size()
                                    ? "'" + shared.get(common) + "'"
                                    : "the end of the file",
                            common < lines.size()
                                    ? "'" + lines.get(common) + "'"
                                    : "the end of the file"));
            return;
        }
        fine.add("OK    " + file + " is the shared " + name);
    }

    private static String differs(Path file, String name, int at, String shared, String got) {
        return file
                + ":"
                + (at + 1)
                + ": differs from the shared "
                + name
                + " porelo-release carries:"
                + " shared "
                + shared
                + ", got "
                + got
                + "; the file is copied whole, never changed in one copy";
    }

    private static void check(
            Path file,
            List<String> lines,
            List<String> faults,
            List<String> fine,
            java.util.Set<String> named) {
        final Map<String, Integer> begun = new LinkedHashMap<>();
        final Map<String, String> declared = new LinkedHashMap<>();
        final List<String> closed = new ArrayList<>();
        for (int at = 0; at < lines.size(); at++) {
            final Matcher begin = BEGIN.matcher(lines.get(at));
            final Matcher end = END.matcher(lines.get(at));
            if (begin.matches()) {
                final String name = begin.group(1);
                if (begun.containsKey(name)) {
                    faults.add(
                            file
                                    + ":"
                                    + (at + 1)
                                    + ": "
                                    + name
                                    + " begins twice; a block appears once");
                    continue;
                }
                begun.put(name, at);
                declared.put(name, begin.group(2));
            } else if (end.matches()) {
                final String name = end.group(1);
                final Integer from = begun.get(name);
                if (from == null || closed.contains(name)) {
                    faults.add(file + ":" + (at + 1) + ": END " + name + " without its BEGIN");
                    continue;
                }
                closed.add(name);
                named.addAll(SharedSkills.named(file, lines.subList(from + 1, at), faults));
                final String said =
                        java.util.Objects.requireNonNull(
                                declared.get(name), "declared with its BEGIN");
                final String is = hashOf(lines.subList(from + 1, at));
                if (!said.equals(end.group(2))) {
                    faults.add(
                            file
                                    + ":"
                                    + (at + 1)
                                    + ": "
                                    + name
                                    + ": BEGIN and END carry different hashes, "
                                    + said
                                    + " and "
                                    + end.group(2));
                } else if (!said.equals(is)) {
                    faults.add(
                            file
                                    + ":"
                                    + (from + 1)
                                    + ": "
                                    + name
                                    + ": the markers say "
                                    + said
                                    + ", the text is "
                                    + is);
                } else {
                    fine.add("OK    " + name + " in " + file + ", sha256 " + is);
                }
            }
        }
        for (final String name : begun.keySet()) {
            if (!closed.contains(name)) {
                faults.add(file + ":" + (begun.get(name) + 1) + ": " + name + " has no END");
            }
        }
        if (begun.isEmpty() && faults.stream().noneMatch(fault -> fault.startsWith(file + ":"))) {
            faults.add(
                    file
                            + ": no shared block, so nothing in it is checked; it carries one between"
                            + " '> **BEGIN <name>** · sha256 `<hash>`' and '> **END <name>** · sha256 `<hash>`'");
        }
    }

    /**
     * Returns the hash a block's markers carry for its text.
     *
     * @param lines the lines strictly between the markers
     * @return the first 16 hex digits of the SHA-256 of the lines, each ending in a newline
     */
    static String hashOf(List<String> lines) {
        final StringBuilder text = new StringBuilder();
        lines.forEach(line -> text.append(line).append('\n'));
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(text.toString().getBytes(StandardCharsets.UTF_8)))
                    .substring(0, 16);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("every Java has SHA-256", ex);
        }
    }
}
