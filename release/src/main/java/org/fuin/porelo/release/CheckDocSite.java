package org.fuin.porelo.release;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Refuses a documentation chapter somebody cannot find their way through: a page missing from the
 * navigation or in it twice, and a link a published page could not follow.
 *
 * <p>The same checks {@code mkdocs build --strict} makes, without Python: a page nobody can reach,
 * a relative link that leaves the chapter, which works in the repository and not on the site, and a
 * link whose anchor names no heading on the page it points to, whether that is another page or the
 * same one. A heading's anchor is the one MkDocs' default table of contents gives it; an {@code id}
 * or {@code name} attribute on the page is an anchor too.
 */
final class CheckDocSite {

    /**
     * A fenced block or an inline code span: what it shows is text, never a link, to the site as to
     * a reader.
     */
    private static final Pattern CODE = Pattern.compile("(?ms)^(```|~~~).*?^\\1|`[^`\\n]*`");

    /** A Markdown link's target, without its title. */
    private static final Pattern LINK = Pattern.compile("\\]\\(([^)\\s]+)(?:\\s+\"[^\"]*\")?\\)");

    /** A fenced block: what it shows is text, so a heading in it is no heading. */
    private static final Pattern FENCE = Pattern.compile("(?ms)^(```|~~~).*?^\\1");

    /** A heading written with leading hashes, its closing hashes left out of the title. */
    private static final Pattern ATX_HEADING = Pattern.compile("^#{1,6}(.*?)#*\\s*$");

    /** The line under a heading's text that makes it a heading written with an underline. */
    private static final Pattern UNDERLINE = Pattern.compile("^(=+|-+)\\s*$");

    /** A line that cannot be the text of an underlined heading: a list item, a quote or a table. */
    private static final Pattern NOT_A_TITLE =
            Pattern.compile("^(\\s*([-*+]|\\d+\\.)\\s.*|[|>#].*|(=+|-+)\\s*)$");

    /** An inline code span in a heading, whose content is kept as written. */
    private static final Pattern CODE_SPAN = Pattern.compile("`([^`]*)`");

    /** An inline link or image: only its text stays in the heading's id. */
    private static final Pattern INLINE_LINK = Pattern.compile("!?\\[([^\\]]*)\\]\\([^)]*\\)");

    /** A reference link: only its text stays in the heading's id. */
    private static final Pattern REFERENCE_LINK = Pattern.compile("\\[([^\\]]*)\\]\\[[^\\]]*\\]");

    /** A tag of inline HTML. */
    private static final Pattern TAG = Pattern.compile("<[^>]*>");

    /** Emphasis marks: asterisks, and underscores that do not sit inside a word. */
    private static final Pattern EMPHASIS = Pattern.compile("\\*+|(?<!\\w)_+|_+(?!\\w)");

    /** A backslash that escapes the character after it. */
    private static final Pattern ESCAPE = Pattern.compile("\\\\(.)");

    /** An id the table of contents has used already, split into its stem and its count. */
    private static final Pattern COUNTED = Pattern.compile("^(.*)_([0-9]+)$");

    /** An {@code id} or {@code name} attribute of inline HTML: an anchor besides the headings. */
    private static final Pattern ATTRIBUTE =
            Pattern.compile("\\b(?:id|name)\\s*=\\s*[\"']([^\"']+)[\"']");

    private final PrintStream out;

    private final PrintStream err;

    /**
     * Constructor.
     *
     * @param out where the result goes
     * @param err where a refusal goes
     */
    CheckDocSite(PrintStream out, PrintStream err) {
        this.out = out;
        this.err = err;
    }

    /**
     * Checks every page directly in a chapter against its navigation and every link on it.
     *
     * @param doc the chapter's directory, usually {@code doc}
     * @param site its {@code mkdocs.yml}
     * @return 0 when every page is reachable once and every link can be followed, {@link
     *     Stop#REFUSED} when not or when the chapter holds no page, {@link Stop#UNANSWERED} when a
     *     file cannot be read
     */
    int check(Path doc, Path site) {
        final List<Path> pages;
        final String navigation;
        try (Stream<Path> found = Files.list(doc)) {
            pages =
                    found.filter(page -> page.getFileName().toString().endsWith(".md"))
                            .sorted()
                            .toList();
            navigation = Files.readString(site, StandardCharsets.UTF_8);
        } catch (IOException | UncheckedIOException ex) {
            err.println(
                    "could not read the chapter "
                            + doc
                            + " or its navigation "
                            + site
                            + ": "
                            + ex.getMessage());
            return Stop.UNANSWERED;
        }
        if (pages.isEmpty()) {
            err.println(doc + ": no page in it, so nothing is checked");
            return Stop.REFUSED;
        }
        final List<String> faults = new ArrayList<>();
        try {
            final Map<Path, String> texts = new HashMap<>();
            final Map<Path, Set<String>> anchors = new HashMap<>();
            for (final Path page : pages) {
                final String text = Files.readString(page, StandardCharsets.UTF_8);
                texts.put(page.normalize(), text);
                anchors.put(page.normalize(), anchorsOf(text));
            }
            for (final Path page : pages) {
                final String name = page.getFileName().toString();
                final int entries =
                        count(
                                Pattern.compile("(?m)[: ]" + Pattern.quote(name) + "\\s*$"),
                                navigation);
                if (entries != 1) {
                    faults.add(
                            name
                                    + ": in "
                                    + site
                                    + "'s navigation "
                                    + entries
                                    + " time(s), not once");
                }
                // Every page was read into texts above.
                final String text = Objects.requireNonNull(texts.get(page.normalize()), "text");
                faults.addAll(linksThatCannotBeFollowed(doc, page, text, anchors));
            }
        } catch (IOException | UncheckedIOException ex) {
            err.println("could not read a page in " + doc + ": " + ex.getMessage());
            return Stop.UNANSWERED;
        }
        if (!faults.isEmpty()) {
            faults.forEach(err::println);
            err.println(
                    faults.size()
                            + " fault(s). Every page is in the navigation exactly once, a link out"
                            + " of the chapter is absolute, since a relative one cannot work on the"
                            + " site, and a link's anchor names a heading on its page.");
            return Stop.REFUSED;
        }
        out.println("OK    " + pages.size() + " page(s) in " + doc + ", each once in " + site);
        return 0;
    }

    private static List<String> linksThatCannotBeFollowed(
            Path doc, Path page, String text, Map<Path, Set<String>> anchors) {
        final List<String> faults = new ArrayList<>();
        final String readable = blank(CODE, text);
        final Matcher link = LINK.matcher(readable);
        while (link.find()) {
            final String target = link.group(1);
            if (target.startsWith("http://")
                    || target.startsWith("https://")
                    || target.startsWith("mailto:")) {
                continue;
            }
            final int hash = target.indexOf('#');
            final String file = hash < 0 ? target : target.substring(0, hash);
            final String anchor = hash < 0 ? "" : target.substring(hash + 1);
            final Path resolved = file.isEmpty() ? page.normalize() : doc.resolve(file).normalize();
            if (!resolved.startsWith(doc.normalize()) || !Files.exists(resolved)) {
                faults.add(
                        page.getFileName()
                                + " -> "
                                + target
                                + ": a published page could not follow it");
                continue;
            }
            final Set<String> known = anchors.get(resolved);
            if (!anchor.isEmpty() && known != null && !known.contains(anchor)) {
                faults.add(
                        page.getFileName()
                                + ":"
                                + lineOf(readable, link.start())
                                + " -> "
                                + target
                                + ": no heading on "
                                + resolved.getFileName()
                                + " has this anchor");
            }
        }
        return faults;
    }

    /**
     * Collects the anchors a page offers: each heading's id as MkDocs' default table of contents
     * makes it, and each {@code id} or {@code name} attribute.
     *
     * @param text the page
     * @return the anchors
     */
    private static Set<String> anchorsOf(String text) {
        final Set<String> anchors = new HashSet<>();
        final Set<String> used = new HashSet<>();
        final String unfenced = blank(FENCE, text);
        final String[] lines = unfenced.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            final String line = lines[i].stripTrailing();
            final Matcher atx = ATX_HEADING.matcher(line);
            final String title;
            if (atx.matches()) {
                title = atx.group(1);
            } else if (i + 1 < lines.length
                    && !line.isBlank()
                    && !NOT_A_TITLE.matcher(line).matches()
                    && UNDERLINE.matcher(lines[i + 1].stripTrailing()).matches()) {
                title = line;
            } else {
                continue;
            }
            anchors.add(unique(slug(title), used));
        }
        final Matcher attribute = ATTRIBUTE.matcher(unfenced);
        while (attribute.find()) {
            anchors.add(attribute.group(1));
        }
        return anchors;
    }

    /**
     * Makes a heading's id as Python-Markdown's table of contents does: its text without inline
     * markup, folded to ASCII, with everything but word characters, spaces and hyphens dropped,
     * lower-cased, and runs of spaces and hyphens joined to one hyphen.
     *
     * @param title the heading as written
     * @return the id, before it is made unique
     */
    static String slug(String title) {
        final String ascii =
                Normalizer.normalize(plain(title), Normalizer.Form.NFKD)
                        .replaceAll("[^\\p{ASCII}]", "");
        return ascii.replaceAll("[^\\w\\s-]", "")
                .strip()
                .toLowerCase(Locale.ROOT)
                .replaceAll("[-\\s]+", "-");
    }

    private static String plain(String title) {
        final StringBuilder plain = new StringBuilder();
        final Matcher code = CODE_SPAN.matcher(title);
        int from = 0;
        while (code.find()) {
            plain.append(withoutMarkup(title.substring(from, code.start())));
            plain.append(code.group(1));
            from = code.end();
        }
        return plain.append(withoutMarkup(title.substring(from))).toString();
    }

    private static String withoutMarkup(String text) {
        String plain = INLINE_LINK.matcher(text).replaceAll("$1");
        plain = REFERENCE_LINK.matcher(plain).replaceAll("$1");
        plain = TAG.matcher(plain).replaceAll("");
        plain = EMPHASIS.matcher(plain).replaceAll("");
        return ESCAPE.matcher(plain).replaceAll("$1");
    }

    /**
     * Makes an id differ from every one used before it: a repeated id gets {@code _1}, then {@code
     * _2}, and so on.
     *
     * @param slug the id
     * @param used the ids given so far, to which the result is added
     * @return the id to use
     */
    private static String unique(String slug, Set<String> used) {
        String id = slug;
        while (id.isEmpty() || used.contains(id)) {
            final Matcher counted = COUNTED.matcher(id);
            id =
                    counted.matches()
                            ? counted.group(1) + "_" + (Long.parseLong(counted.group(2)) + 1)
                            : id + "_1";
        }
        used.add(id);
        return id;
    }

    /** Blanks what a pattern matches with spaces, keeping each newline, so lines hold. */
    private static String blank(Pattern pattern, String text) {
        final StringBuilder blanked = new StringBuilder(text);
        final Matcher found = pattern.matcher(text);
        while (found.find()) {
            for (int i = found.start(); i < found.end(); i++) {
                if (text.charAt(i) != '\n') {
                    blanked.setCharAt(i, ' ');
                }
            }
        }
        return blanked.toString();
    }

    private static int lineOf(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset; i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    private static int count(Pattern pattern, String text) {
        final Matcher found = pattern.matcher(text);
        int count = 0;
        while (found.find()) {
            count++;
        }
        return count;
    }
}
