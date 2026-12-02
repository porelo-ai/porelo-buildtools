package org.fuin.porelo.release;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Refuses a bare fetch: a {@code curl}, {@code wget}, package install or update, or image pull that
 * does not go through the shared scripts, whose rule bounds it, retries it and gives it a second
 * source.
 *
 * <p>What is searched, what is let through and how a command is told from a word that only names
 * one is in {@code doc/downloads-yml.md}. The search finds commands, never text: a word in a
 * comment, in a quoted string or as an argument of {@code echo} is not one.
 */
public final class CheckFetches {

    /** Every file searched is clean. */
    public static final int CLEAN = 0;

    private static final String SHARED = ".github/actions/porelo-fetch/";

    private static final List<String> STANDARD =
            List.of(".github/workflows/", ".github/actions/", "build/");

    private static final Pattern CONTAINERFILE =
            Pattern.compile(
                    "(?i)(containerfile|dockerfile)(\\..*)?|.*\\.(containerfile|dockerfile)");

    private static final Pattern ASSIGNMENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*=.*");

    private static final Pattern ANSIBLE =
            Pattern.compile(
                    "^\\s*(?:-\\s+)?((?:ansible\\.(?:builtin|legacy)\\.)?(?:get_url|uri|apt))\\s*:.*");

    /** The start of a workflow's step or of a key that holds one. */
    private static final Pattern STEP =
            Pattern.compile("^\\s*(?:- )?(?:run|uses|steps|name|env|with|if):(?:\\s|$)");

    private static final Pattern HEREDOC =
            Pattern.compile("(?<!<)<<(?!<)-?\\s*(['\"]?)([A-Za-z_][A-Za-z0-9_]*)\\1");

    private static final Pattern KEYED =
            Pattern.compile("^(?:run|command|cmd|shell|script|entrypoint)\\s*:\\s*(.*)$");

    private static final Set<String> RESERVED =
            Set.of(
                    "if", "then", "else", "elif", "do", "while", "until", "!", "{", "}", "fi",
                    "done");

    private static final Set<String> SHELLS = Set.of("sh", "bash", "dash", "zsh", "ash");

    private final PrintStream out;

    private final PrintStream err;

    /**
     * A check that reports on two streams.
     *
     * @param out where the count is reported
     * @param err where each finding and each fault is reported
     */
    public CheckFetches(PrintStream out, PrintStream err) {
        this(out, err, CheckFetches::gitTracked);
    }

    CheckFetches(PrintStream out, PrintStream err, CheckProviders.TrackedFiles tracked) {
        this.out = Objects.requireNonNull(out, "out");
        this.err = Objects.requireNonNull(err, "err");
        this.tracked = tracked;
    }

    private final CheckProviders.TrackedFiles tracked;

    // Only what git tracks is searched: output a build leaves is no part of the repository, and a
    // folder that is no checkout has no answer.
    static List<Path> gitTracked(Path root) throws IOException {
        if (!Files.exists(root.resolve(".git"))) {
            throw new IOException(root + " is not a git checkout");
        }
        return CheckCitations.committed(root);
    }

    /**
     * One bare fetch.
     *
     * @param line the line its command starts on
     * @param command the command, as far as it was read
     * @param rule what it is
     */
    record Finding(int line, String rule, String command) {}

    /**
     * Checks a repository.
     *
     * @param root the repository
     * @return {@link #CLEAN}; {@link Stop#REFUSED} for a finding or a fault in {@code
     *     downloads.yml} or the search; {@link Stop#UNANSWERED} when a file cannot be read
     */
    public int check(Path root) {
        final Downloads downloads;
        final Path real;
        try {
            downloads = Downloads.read(root);
            real = root.toRealPath();
            // A pin that names nothing would show only in the publish that copies it.
            downloads.resolveUnbuilt(root);
        } catch (Stop stop) {
            err.println("::error::check-fetches: " + stop.getMessage());
            return stop.code();
        } catch (IOException ex) {
            err.println("::error::check-fetches: cannot read " + root + ": " + ex.getMessage());
            return Stop.UNANSWERED;
        }
        final Set<String> exempt = new java.util.LinkedHashSet<>();
        for (final Downloads.Exempt entry : downloads.exempt()) {
            if (!Files.isRegularFile(root.resolve(entry.file()))) {
                err.println(
                        "::error::check-fetches: exempt names "
                                + entry.file()
                                + ", which is no file");
                return Stop.REFUSED;
            }
            exempt.add(entry.file());
        }
        for (final String directory : downloads.check()) {
            if (!Files.isDirectory(root.resolve(directory))) {
                err.println(
                        "::error::check-fetches: check names "
                                + directory
                                + ", which is no directory");
                return Stop.REFUSED;
            }
        }
        final List<String> files = new ArrayList<>();
        try {
            for (final Path path : tracked.of(root)) {
                final String relative = root.relativize(path).toString().replace('\\', '/');
                if (Files.isSymbolicLink(path)) {
                    if (!path.toRealPath().startsWith(real)) {
                        err.println(
                                "::error::check-fetches: "
                                        + relative
                                        + " is a link out of the repository");
                        return Stop.REFUSED;
                    }
                    continue;
                }
                files.add(relative);
            }
        } catch (IOException ex) {
            err.println(
                    "::error::check-fetches: cannot list the files git tracks in "
                            + root
                            + " (git ls-files): "
                            + ex.getMessage());
            return Stop.UNANSWERED;
        }
        int searched = 0;
        int found = 0;
        final Set<String> reached = new java.util.LinkedHashSet<>();
        for (final String relative : files) {
            final boolean ansible = under(relative, downloads.check()) && yaml(relative);
            final boolean shell =
                    ansible
                            || (under(relative, downloads.check()) && relative.endsWith(".sh"))
                            || standard(relative);
            if (!shell) {
                continue;
            }
            // A directory whose only files are let through still holds something that was searched
            // for.
            for (final String directory : downloads.check()) {
                if (relative.startsWith(directory + "/")) {
                    reached.add(directory);
                }
            }
            if (relative.startsWith(SHARED) || exempt.contains(relative)) {
                continue;
            }
            final String text;
            try {
                final byte[] bytes = Files.readAllBytes(real.resolve(relative));
                if (contains(bytes, (byte) 0)) {
                    continue;
                }
                text = new String(bytes, StandardCharsets.UTF_8);
            } catch (IOException ex) {
                err.println(
                        "::error::check-fetches: cannot read " + relative + ": " + ex.getMessage());
                return Stop.UNANSWERED;
            }
            searched++;
            for (final Finding finding : scan(text, ansible)) {
                found++;
                err.println(
                        "::error::"
                                + relative
                                + ":"
                                + finding.line()
                                + ": bare "
                                + finding.rule()
                                + ": "
                                + finding.command());
            }
        }
        if (searched == 0) {
            err.println(
                    "::error::check-fetches: no file was searched in "
                            + root
                            + "; a check that reaches nothing proves nothing");
            return Stop.REFUSED;
        }
        for (final String directory : downloads.check()) {
            if (!reached.contains(directory)) {
                err.println(
                        "::error::check-fetches: check names "
                                + directory
                                + ", which holds no file to search");
                return Stop.REFUSED;
            }
        }
        out.println("check-fetches: " + searched + " files searched, " + found + " bare fetches");
        return found == 0 ? CLEAN : Stop.REFUSED;
    }

    private static boolean contains(byte[] bytes, byte value) {
        for (final byte b : bytes) {
            if (b == value) {
                return true;
            }
        }
        return false;
    }

    private static boolean under(String relative, List<String> directories) {
        return directories.stream().anyMatch(directory -> relative.startsWith(directory + "/"));
    }

    private static boolean yaml(String relative) {
        return relative.endsWith(".yml") || relative.endsWith(".yaml");
    }

    private static boolean standard(String relative) {
        if (relative.equals("porelo.yml") || STANDARD.stream().anyMatch(relative::startsWith)) {
            return true;
        }
        return CONTAINERFILE.matcher(relative.substring(relative.lastIndexOf('/') + 1)).matches();
    }

    /**
     * The bare fetches in a text.
     *
     * @param text a script, a workflow, a Containerfile or an Ansible file
     * @param ansible whether Ansible's fetching modules are refused too
     * @return the findings, in the order of their lines
     */
    static List<Finding> scan(String text, boolean ansible) {
        final List<Finding> findings = new ArrayList<>();
        final String[] lines = text.split("\r?\n", -1);
        int ends = -1;
        for (int i = 0; i < lines.length; i++) {
            if (i <= ends) {
                continue;
            }
            final int start = i + 1;
            final StringBuilder logical = new StringBuilder(lines[i]);
            while (endsWithContinuation(logical) && i + 1 < lines.length) {
                logical.setLength(logical.lastIndexOf("\\"));
                logical.append(' ').append(lines[++i].strip());
            }
            final String line = logical.toString();
            if (ansible) {
                final Matcher module = ANSIBLE.matcher(line);
                if (module.matches()) {
                    findings.add(new Finding(start, "Ansible " + module.group(1), line.strip()));
                }
            }
            ends = heredocEnd(lines, i, line);
            for (final Finding finding : fetches(line)) {
                findings.add(new Finding(start, finding.rule(), finding.command()));
            }
        }
        return findings;
    }

    /**
     * The line a heredoc opened on this line ends at.
     *
     * @return its index, or -1 when the line opens none, so what follows is searched
     */
    private static int heredocEnd(String[] lines, int at, String line) {
        final Matcher heredoc = HEREDOC.matcher(shellOnly(line));
        if (!heredoc.find()) {
            return -1;
        }
        final Matcher named = HEREDOC.matcher(line);
        if (!named.find(heredoc.start())) {
            return -1;
        }
        for (int i = at + 1; i < lines.length; i++) {
            if (lines[i].strip().equals(named.group(2))) {
                return i;
            }
            // A step's or a key's start is past the block the heredoc could be in.
            if (STEP.matcher(lines[i]).find()) {
                return -1;
            }
        }
        // Never closed, so it is no heredoc and hides nothing.
        return -1;
    }

    /** The line with quoted text, arithmetic and a comment blanked, each place kept. */
    private static String shellOnly(String line) {
        final StringBuilder kept = new StringBuilder(line);
        char quote = 0;
        int arithmetic = 0;
        for (int i = 0; i < line.length(); i++) {
            final char c = line.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"') {
                    blank(kept, i);
                    i++;
                    blank(kept, i);
                    continue;
                }
                if (c == quote) {
                    quote = 0;
                } else {
                    blank(kept, i);
                }
            } else if (c == '\\') {
                i++;
                blank(kept, i);
            } else if (c == '"' || c == '\'') {
                // The quotes of a heredoc's own word stay, as its word does.
                final int close = line.indexOf(c, i + 1);
                if (close > 0 && line.substring(0, i).matches("(?s).*(?<!<)<<-?\\s*")) {
                    i = close;
                } else {
                    quote = c;
                }
            } else if (line.startsWith("((", i)) {
                arithmetic++;
                i++;
            } else if (arithmetic > 0) {
                if (line.startsWith("))", i)) {
                    arithmetic--;
                    i++;
                } else {
                    blank(kept, i);
                }
            } else if (c == '#' && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                kept.setLength(i);
                return kept.toString();
            }
        }
        return kept.toString();
    }

    private static void blank(StringBuilder text, int at) {
        if (at < text.length()) {
            text.setCharAt(at, ' ');
        }
    }

    private static boolean endsWithContinuation(StringBuilder line) {
        int end = line.length();
        while (end > 0 && (line.charAt(end - 1) == ' ' || line.charAt(end - 1) == '\t')) {
            end--;
        }
        return end > 0 && line.charAt(end - 1) == '\\';
    }

    // The part of a line that is shell: a workflow's run value, a Containerfile's RUN, a script
    // line.
    private static List<Finding> fetches(String raw) {
        String line = raw.strip();
        if (line.isEmpty() || line.startsWith("#")) {
            return List.of();
        }
        final Matcher instruction =
                Pattern.compile("(?i)^(?:RUN|CMD|ENTRYPOINT)\\s+(.*)$").matcher(line);
        if (instruction.matches()) {
            line = instruction.group(1);
            if (line.startsWith("[")) {
                line = line.replaceAll("[\\[\\]\",]", " ");
            }
        }
        boolean item = false;
        if (line.startsWith("- ")) {
            item = true;
            line = line.substring(2).strip();
        }
        final Matcher keyed = KEYED.matcher(line);
        if (keyed.matches()) {
            line = unwrap(keyed.group(1).strip());
            if (line.isEmpty() || line.matches("[|>][-+0-9]*")) {
                return List.of();
            }
        } else if (item && line.split("\\s+").length == 1) {
            // A list entry with one word is a package or an argument, never a command.
            return List.of();
        }
        final List<Finding> findings = new ArrayList<>();
        scanShell(line, findings);
        return findings;
    }

    private static String unwrap(String value) {
        if (value.length() >= 2
                && (value.charAt(0) == '"' || value.charAt(0) == '\'')
                && value.charAt(value.length() - 1) == value.charAt(0)) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static void scanShell(String text, List<Finding> findings) {
        final List<String> words = new ArrayList<>();
        final StringBuilder word = new StringBuilder();
        boolean has = false;
        int i = 0;
        final int length = text.length();
        while (i < length) {
            final char c = text.charAt(i);
            switch (c) {
                case '\\' -> {
                    if (i + 1 < length) {
                        word.append(text.charAt(++i));
                    }
                    has = true;
                    i++;
                }
                case '\'' -> {
                    final int end = text.indexOf('\'', i + 1);
                    final int stop = end < 0 ? length : end;
                    word.append(text, i + 1, stop);
                    has = true;
                    i = stop + 1;
                }
                case '"' -> {
                    i++;
                    while (i < length && text.charAt(i) != '"') {
                        final char d = text.charAt(i);
                        if (d == '\\' && i + 1 < length) {
                            word.append(text.charAt(i + 1));
                            i += 2;
                        } else if (d == '$' && text.startsWith("$(", i)) {
                            final int end = closing(text, i + 1);
                            scanShell(text.substring(i + 2, Math.max(i + 2, end)), findings);
                            word.append('?');
                            i = end + 1;
                        } else if (d == '`') {
                            final int end = text.indexOf('`', i + 1);
                            final int stop = end < 0 ? length : end;
                            scanShell(text.substring(i + 1, stop), findings);
                            word.append('?');
                            i = stop + 1;
                        } else {
                            word.append(d);
                            i++;
                        }
                    }
                    has = true;
                    i++;
                }
                case '`' -> {
                    final int end = text.indexOf('`', i + 1);
                    final int stop = end < 0 ? length : end;
                    scanShell(text.substring(i + 1, stop), findings);
                    word.append('?');
                    has = true;
                    i = stop + 1;
                }
                case '$' -> {
                    if (text.startsWith("$(", i)) {
                        final int end = closing(text, i + 1);
                        scanShell(text.substring(i + 2, Math.max(i + 2, end)), findings);
                        word.append('?');
                        i = end + 1;
                    } else if (text.startsWith("${{", i)) {
                        final int end = text.indexOf("}}", i);
                        final int stop = end < 0 ? length : end + 2;
                        word.append('?');
                        i = stop;
                    } else if (text.startsWith("${", i)) {
                        final int end = text.indexOf('}', i);
                        final int stop = end < 0 ? length : end + 1;
                        word.append('?');
                        i = stop;
                    } else {
                        word.append(c);
                        i++;
                    }
                    has = true;
                }
                case '#' -> {
                    if (!has) {
                        i = length;
                    } else {
                        word.append(c);
                        i++;
                    }
                }
                case ' ', '\t' -> {
                    if (has) {
                        words.add(word.toString());
                        word.setLength(0);
                        has = false;
                    }
                    i++;
                }
                case ';', '|', '&', '(', ')' -> {
                    if (has) {
                        words.add(word.toString());
                        word.setLength(0);
                        has = false;
                    }
                    command(words, findings);
                    words.clear();
                    i++;
                }
                default -> {
                    word.append(c);
                    has = true;
                    i++;
                }
            }
        }
        if (has) {
            words.add(word.toString());
        }
        command(words, findings);
    }

    private static int closing(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            if (text.charAt(i) == '(') {
                depth++;
            } else if (text.charAt(i) == ')' && --depth == 0) {
                return i;
            }
        }
        return text.length();
    }

    private static void command(List<String> words, List<Finding> findings) {
        final int n = words.size();
        int i = 0;
        while (i < n) {
            final String word = words.get(i);
            final String base = base(word);
            if (ASSIGNMENT.matcher(word).matches() || RESERVED.contains(word)) {
                i++;
            } else if (base.equals("sudo") || base.equals("doas")) {
                i =
                        skipOptions(
                                words,
                                i + 1,
                                Set.of("-u", "-g", "-h", "-p", "-C", "-D", "-R", "-T", "-U"));
            } else if (base.equals("env")) {
                i = skipOptions(words, i + 1, Set.of("-u", "-C", "-S"));
            } else if (base.equals("command")) {
                if (words.subList(i + 1, n).stream()
                        .anyMatch(w -> w.equals("-v") || w.equals("-V"))) {
                    return;
                }
                i = skipOptions(words, i + 1, Set.of());
            } else if (Set.of("exec", "nohup", "time", "builtin").contains(base)) {
                i = skipOptions(words, i + 1, Set.of());
            } else if (base.equals("nice")) {
                i = skipOptions(words, i + 1, Set.of("-n"));
            } else if (base.equals("timeout")) {
                i = skipOptions(words, i + 1, Set.of("-s", "-k"));
                if (i < n && words.get(i).matches("[0-9.]+[smhd]?")) {
                    i++;
                }
            } else {
                break;
            }
        }
        if (i >= n) {
            return;
        }
        final String program = base(words.get(i));
        final List<String> args = words.subList(i + 1, n);
        final String shown = String.join(" ", words.subList(i, n));
        final String shortShown = shown.length() > 120 ? shown.substring(0, 120) + "..." : shown;
        final @Nullable String rule =
                switch (program) {
                    case "curl", "wget" -> program;
                    case "apt-get", "apt" ->
                            sub(
                                    args,
                                    Set.of("install", "update"),
                                    Set.of("-o", "-c", "-t"),
                                    program);
                    case "dnf" -> sub(args, Set.of("install"), Set.of("-c", "-x"), program);
                    case "docker", "podman" -> pull(args, program);
                    case "skopeo" -> sub(args, Set.of("copy"), Set.of(), program);
                    default -> null;
                };
        if (rule != null) {
            findings.add(new Finding(0, rule, shortShown));
            return;
        }
        if (SHELLS.contains(program)) {
            for (int k = 0; k < args.size() - 1; k++) {
                if (args.get(k).matches("-[a-z]*c[a-z]*")) {
                    scanShell(args.get(k + 1), findings);
                    return;
                }
            }
        }
        // pinned_retry and everything else is let through: the rule bounds and retries a direct
        // call.
    }

    private static String base(String word) {
        final String stripped = word.startsWith("\\") ? word.substring(1) : word;
        return stripped.substring(stripped.lastIndexOf('/') + 1);
    }

    private static int skipOptions(List<String> words, int from, Set<String> withArgument) {
        int i = from;
        while (i < words.size()) {
            final String word = words.get(i);
            if (ASSIGNMENT.matcher(word).matches() && !word.startsWith("-")) {
                i++;
            } else if (word.startsWith("-") && word.length() > 1) {
                i += withArgument.contains(word) ? 2 : 1;
            } else {
                break;
            }
        }
        return i;
    }

    private static @Nullable String sub(
            List<String> args, Set<String> verbs, Set<String> withArgument, String program) {
        for (int i = 0; i < args.size(); i++) {
            final String arg = args.get(i);
            if (arg.startsWith("-")) {
                if (withArgument.contains(arg)) {
                    i++;
                }
                continue;
            }
            return verbs.contains(arg) ? program + " " + arg : null;
        }
        return null;
    }

    private static @Nullable String pull(List<String> args, String program) {
        final List<String> plain = args.stream().filter(arg -> !arg.startsWith("-")).toList();
        if (!plain.isEmpty() && plain.getFirst().equals("pull")) {
            return program + " pull";
        }
        if (plain.size() > 1 && plain.getFirst().equals("image") && plain.get(1).equals("pull")) {
            return program + " image pull";
        }
        return null;
    }
}
