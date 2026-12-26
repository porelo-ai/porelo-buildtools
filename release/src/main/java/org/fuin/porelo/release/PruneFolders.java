package org.fuin.porelo.release;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Deletes old version folders from the download repositories of the Windows, IntelliJ and host
 * packages: in each {@code snapshots} folder, the newest versions stay and so does every folder a
 * pointer file names, and a folder goes only when all its files are old. The {@code releases}
 * channel is never listed. In {@code porelo-files}, where a product's snapshots and releases lie
 * side by side, a folder counts only when its name says that it is a snapshot.
 */
public final class PruneFolders {

    /** The Windows downloads. */
    static final String WINDOWS = "porelo-dist-windows";

    /** The IntelliJ plugin's downloads. */
    static final String INTELLIJ = "porelo-dist-intellij";

    /** The host's downloads. */
    static final String HOST = "porelo-dist-host";

    /** The files beside the package channels; only the products named here are ever listed. */
    static final String FILES = "porelo-files";

    /** The channel pruned; the only one. */
    static final String SNAPSHOTS = "snapshots";

    /** The planner's own product prefix in the Windows repository. */
    static final String PLANNER = "porelo-planner/";

    /** Older than this is old; every file of a folder must be. */
    static final Duration AGE = Duration.ofDays(2);

    /** The largest pointer file read; a bigger one is not a pointer. */
    private static final int POINTER_LIMIT = 1 << 20;

    private static final Pattern VERSION = Pattern.compile("[0-9][0-9A-Za-z.+~-]{0,127}");

    /**
     * A name that says it is a snapshot, as a release's never does: with a tilde as the packages
     * have it, or with a hyphen as porelo-client's archives do.
     */
    private static final Pattern SNAPSHOT =
            Pattern.compile("[0-9][0-9A-Za-z.+-]{0,99}[~-]snapshot\\.[0-9]{1,18}");

    private static final Pattern PREFIX = Pattern.compile("([a-z][a-z0-9-]{0,63}/)?");

    private static final Pattern REPOSITORY = Pattern.compile("porelo-dist-[a-z]{1,32}|" + FILES);

    private static final Pattern POINTER =
            Pattern.compile("([a-z][a-z0-9-]{0,63}/)?snapshots/[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*");

    private static final Pattern NAMED = Pattern.compile("(?:^|/)snapshots/([^/\\s\"'?#]+)/");

    /**
     * One repository pruned.
     *
     * @param key the repository's key
     * @param prefixes each product's folder before {@code snapshots/}: empty, or a name and a slash
     * @param pointers paths of files that name the folders an installer reads; each must be
     *     readable and name a folder
     */
    record Repository(String key, List<String> prefixes, List<String> pointers) {

        Repository {
            if (!REPOSITORY.matcher(key).matches()) {
                throw new IllegalArgumentException("not a download repository key: " + key);
            }
            for (String prefix : prefixes) {
                if (!PREFIX.matcher(prefix).matches()) {
                    throw new IllegalArgumentException("not a product prefix: " + prefix);
                }
                if (key.equals(FILES) && prefix.isEmpty()) {
                    throw new IllegalArgumentException(FILES + " is never listed as a whole");
                }
            }
            for (String pointer : pointers) {
                if (!POINTER.matcher(pointer).matches() || pointer.contains("..")) {
                    throw new IllegalArgumentException("not a pointer path: " + pointer);
                }
            }
            prefixes = List.copyOf(prefixes);
            pointers = List.copyOf(pointers);
        }

        /** Whether the versions lie directly below the product, releases among them. */
        private boolean flat() {
            return key.equals(FILES);
        }

        /** The folder a product's versions lie in. */
        private String root(String prefix) {
            return flat() ? prefix.substring(0, prefix.length() - 1) : prefix + SNAPSHOTS;
        }

        /** Whether a folder below {@link #root} may be counted or deleted. */
        private boolean counts(String name) {
            return isVersion(name) && (!flat() || SNAPSHOT.matcher(name).matches());
        }

        /** What a message calls it: the products of {@link #FILES} are read each by itself. */
        private String label() {
            return flat() ? key + "/" + root(prefixes.getFirst()) : key;
        }

        /** The only way a delete path is made: a known prefix and a name that counts. */
        String deletePath(String prefix, String name) {
            if (!prefixes.contains(prefix) || !counts(name)) {
                throw new IllegalArgumentException("not a folder to delete: " + prefix + name);
            }
            return root(prefix) + "/" + name;
        }
    }

    /** A product of {@link #FILES}, alone, so a fault in one does not stop the other. */
    private static Repository files(String product) {
        return new Repository(
                FILES,
                List.of(product + "/"),
                List.of(
                        product + "/snapshots/macos-arm64/latest.json",
                        product + "/snapshots/windows-x64/latest.json"));
    }

    /** What is pruned: the repositories and their products. */
    static final List<Repository> REPOSITORIES =
            List.of(
                    new Repository(WINDOWS, List.of("", PLANNER), List.of()),
                    new Repository(HOST, List.of(""), List.of()),
                    new Repository(
                            INTELLIJ, List.of(""), List.of("snapshots/latest/updatePlugins.xml")),
                    files("porelo-client"),
                    files("porelo-adapters"));

    /**
     * A version folder as read.
     *
     * @param name its name
     * @param files each file's name and when it was stored
     * @param nested whether it holds a folder, which this does not read
     */
    record Folder(String name, Map<String, Instant> files, boolean nested) {

        /** When the last file was stored; folders with no file are not asked. */
        Instant youngest() {
            return files.values().stream().max(Comparator.naturalOrder()).orElseThrow();
        }
    }

    /**
     * What the rule makes of the folders of one product.
     *
     * @param deleted the names that go, oldest first
     * @param kept the names that stay, newest first
     */
    record Selection(List<String> deleted, List<String> kept) {}

    private final Artifactory artifactory;

    private final List<Repository> repositories;

    private final PrintStream out;

    private final PrintStream err;

    /**
     * Prunes the download repositories.
     *
     * @param artifactory where
     * @param out what is listed and done
     * @param err what failed
     */
    PruneFolders(Artifactory artifactory, PrintStream out, PrintStream err) {
        this(artifactory, REPOSITORIES, out, err);
    }

    PruneFolders(
            Artifactory artifactory,
            List<Repository> repositories,
            PrintStream out,
            PrintStream err) {
        this.artifactory = artifactory;
        this.repositories = List.copyOf(repositories);
        this.out = out;
        this.err = err;
    }

    /**
     * Whether a folder name is a version, which alone may be counted or deleted.
     *
     * @param name a folder's name
     * @return whether it starts with a digit, holds only letters, digits and {@code .+~-}, and has
     *     no {@code ..}
     */
    static boolean isVersion(String name) {
        return VERSION.matcher(name).matches() && !name.contains("..");
    }

    /**
     * The rule for one product: the {@link PruneSnapshots#KEEP} newest versions stay, so does each
     * named one, and of the others a folder goes when it holds files and every one was stored more
     * than {@link #AGE} before {@code now}. A name that is no version takes no part.
     *
     * @param folders the version folders read
     * @param pointed the names the pointer files give
     * @param now the run's time
     * @return what goes and what stays
     */
    static Selection select(List<Folder> folders, Set<String> pointed, Instant now) {
        final Instant cut = now.minus(AGE);
        final List<Folder> versions =
                folders.stream()
                        .filter(folder -> isVersion(folder.name()))
                        .sorted(Comparator.comparing(Folder::name, DebianVersion.ORDER.reversed()))
                        .toList();
        // Both ways, as the packages' rule is: an older naming may sort above a newer one, and
        // the builds made last must not go. A folder with no file dates nothing and holds no place.
        final List<Folder> filled = versions.stream().filter(f -> !f.files().isEmpty()).toList();
        final Set<String> newest = new HashSet<>();
        filled.stream().limit(PruneSnapshots.KEEP).forEach(f -> newest.add(f.name()));
        filled.stream()
                .sorted(
                        Comparator.comparing(Folder::youngest)
                                .reversed()
                                .thenComparing(Folder::name, DebianVersion.ORDER.reversed()))
                .limit(PruneSnapshots.KEEP)
                .forEach(f -> newest.add(f.name()));
        final List<String> deleted = new ArrayList<>();
        final List<String> kept = new ArrayList<>();
        for (Folder folder : versions) {
            if (!newest.contains(folder.name())
                    && !pointed.contains(folder.name())
                    && isOld(folder, cut)) {
                deleted.add(folder.name());
            } else {
                kept.add(folder.name());
            }
        }
        return new Selection(deleted.reversed(), List.copyOf(kept));
    }

    private static boolean isOld(Folder folder, Instant cut) {
        return !folder.nested()
                && !folder.files().isEmpty()
                && folder.files().values().stream().allMatch(created -> created.isBefore(cut));
    }

    /**
     * What a pointer file names.
     *
     * @param bound the version folder each plugin's url points at, none missing
     * @param all {@code bound} and every other {@code snapshots/<name>/} the file mentions
     */
    record Pointed(Set<String> bound, Set<String> all) {}

    /**
     * The folders a pointer file names: each plugin element's {@code url}, taken relative to the
     * pointer's own place, must yield a version folder; any other mention only adds to what stays.
     * The XML is read without a DTD or an external entity.
     *
     * @param xml the file's bytes
     * @param repository the repository the file lies in
     * @param pointer the file's path in it, which a relative url is taken from
     * @return the names
     * @throws IOException when it is no readable XML, has no plugin, or a plugin's url names no
     *     version folder
     */
    static Pointed named(byte[] xml, String repository, String pointer) throws IOException {
        if (xml.length > POINTER_LIMIT) {
            throw new IOException("a pointer file of " + xml.length + " bytes is no pointer");
        }
        final Set<String> all = new LinkedHashSet<>();
        final Set<String> bound = new LinkedHashSet<>();
        try {
            final DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            final Node root =
                    factory.newDocumentBuilder()
                            .parse(new ByteArrayInputStream(xml))
                            .getDocumentElement();
            collect(root, all);
            final URI base = URI.create("https://pointer.invalid/" + repository + "/" + pointer);
            final NodeList plugins = ((Element) root).getElementsByTagName("plugin");
            for (int i = 0; i < plugins.getLength(); i++) {
                final String url = ((Element) plugins.item(i)).getAttribute("url");
                final Set<String> folders = new LinkedHashSet<>();
                try {
                    addNamed(base.resolve(url).getPath(), folders);
                } catch (IllegalArgumentException ex) {
                    throw new IOException("a plugin's url '" + url + "' is no address", ex);
                }
                folders.removeIf(name -> !isVersion(name));
                if (folders.isEmpty()) {
                    throw new IOException(
                            "a plugin's url '"
                                    + url
                                    + "' names no "
                                    + SNAPSHOTS
                                    + " version folder");
                }
                bound.addAll(folders);
            }
            if (plugins.getLength() == 0) {
                throw new IOException("the pointer file has no plugin");
            }
        } catch (ParserConfigurationException | SAXException ex) {
            throw new IOException("the pointer file is not readable XML: " + Web.reason(ex), ex);
        }
        all.addAll(bound);
        return new Pointed(bound, all);
    }

    /**
     * The snapshot folder a JSON pointer names, in its {@code version}.
     *
     * @param json the file's bytes
     * @return the name
     * @throws IOException when it is no readable JSON or its version is no snapshot's
     */
    static Pointed namedByJson(byte[] json) throws IOException {
        if (json.length > POINTER_LIMIT) {
            throw new IOException("a pointer file of " + json.length + " bytes is no pointer");
        }
        final JsonNode version =
                new ObjectMapper()
                        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(json)
                        .path("version");
        if (!version.isTextual() || !SNAPSHOT.matcher(version.textValue()).matches()) {
            throw new IOException("its version " + version + " names no snapshot folder");
        }
        final Set<String> names = Set.of(version.textValue());
        return new Pointed(names, names);
    }

    private static void collect(Node node, Set<String> names) {
        if (node.getNodeType() == Node.TEXT_NODE || node.getNodeType() == Node.CDATA_SECTION_NODE) {
            addNamed(node.getNodeValue(), names);
        }
        final NamedNodeMap attributes = node.getAttributes();
        for (int i = 0; attributes != null && i < attributes.getLength(); i++) {
            addNamed(attributes.item(i).getNodeValue(), names);
        }
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
            collect(child, names);
        }
    }

    private static void addNamed(String text, Set<String> names) {
        final Matcher matcher = NAMED.matcher(text);
        while (matcher.find()) {
            final String raw = matcher.group(1);
            names.add(raw);
            try {
                // A plus is a version's character, not a space.
                names.add(URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8));
            } catch (IllegalArgumentException ex) {
                // The raw name is kept; a name that does not decode matches no folder.
            }
        }
    }

    /**
     * Reads every repository, and deletes when asked to.
     *
     * @param delete whether to delete; otherwise only the list is said
     * @param now the run's time
     * @return 0 when done, {@link Stop#REFUSED} when a deletion failed, {@link Stop#UNANSWERED}
     *     when a repository could not be read whole
     */
    int run(boolean delete, Instant now) {
        int code = 0;
        for (Repository repository : repositories) {
            try {
                final Map<String, Selection> plan = read(repository, now);
                if (!delete) {
                    continue;
                }
                code = Math.max(code, deleteAll(repository, plan, now));
            } catch (Stop stop) {
                err.println("prune-folders: " + repository.label() + ": " + stop.getMessage());
                code = Math.max(code, stop.code());
            } catch (IOException ex) {
                err.println("prune-folders: " + repository.label() + ": " + Web.reason(ex));
                code = Math.max(code, Stop.UNANSWERED);
            }
        }
        if (!delete) {
            out.println("nothing was deleted - run again with --delete");
        }
        return code;
    }

    /** One repository, read whole: any fault gives up all of it, so nothing is judged by a part. */
    private Map<String, Selection> read(Repository repository, Instant now)
            throws IOException, Stop {
        final Set<String> pointed = new HashSet<>();
        final Set<String> bound = new HashSet<>();
        for (String pointer : repository.pointers()) {
            try {
                final byte[] file = artifactory.call("GET", "/" + repository.key() + "/" + pointer);
                final Pointed named =
                        repository.flat()
                                ? namedByJson(file)
                                : named(file, repository.key(), pointer);
                pointed.addAll(named.all());
                bound.addAll(named.bound());
            } catch (IOException ex) {
                throw Stop.unanswered(
                        "the pointer "
                                + repository.key()
                                + "/"
                                + pointer
                                + " cannot be used, so nothing is deleted there: "
                                + Web.reason(ex),
                        ex);
            }
        }
        final Map<String, Selection> plan = new TreeMap<>();
        final Set<String> present = new HashSet<>();
        final Map<String, List<Folder>> read = new TreeMap<>();
        for (String prefix : repository.prefixes()) {
            final String root = repository.root(prefix);
            final List<Artifactory.Child> children =
                    artifactory
                            .children(repository.key(), root)
                            .orElseThrow(
                                    () ->
                                            Stop.unanswered(
                                                    repository.key()
                                                            + "/"
                                                            + root
                                                            + " is not there"));
            final List<Folder> folders = new ArrayList<>();
            for (Artifactory.Child child : children) {
                if (child.folder() && repository.counts(child.name())) {
                    folders.add(folder(repository.key(), root, child.name()));
                } else if (child.folder()) {
                    out.println(
                            "skip   "
                                    + repository.key()
                                    + "/"
                                    + root
                                    + "/"
                                    + child.name()
                                    + (repository.flat() ? "  not a snapshot" : "  not a version"));
                }
            }
            folders.forEach(folder -> present.add(folder.name()));
            read.put(prefix, folders);
        }
        // A pointer that names no folder the listing holds cannot be what an installer reads.
        // Each JSON pointer is one system's, so there every one must hold.
        if (repository.flat()
                ? !present.containsAll(bound)
                : !repository.pointers().isEmpty() && bound.stream().noneMatch(present::contains)) {
            throw Stop.unanswered(
                    "the pointers of "
                            + repository.label()
                            + " name "
                            + bound
                            + (repository.flat() ? ", not all of" : ", none of")
                            + " which is listed, so nothing is deleted there");
        }
        for (Map.Entry<String, List<Folder>> product : read.entrySet()) {
            final Selection selection = select(product.getValue(), pointed, now);
            say(repository.key(), repository.root(product.getKey()), selection, product.getValue());
            plan.put(product.getKey(), selection);
        }
        return plan;
    }

    private Folder folder(String repository, String root, String name) throws IOException {
        final String path = root + "/" + name;
        final Map<String, Instant> files = new TreeMap<>();
        boolean nested = false;
        final List<Artifactory.Child> children =
                artifactory
                        .children(repository, path)
                        .orElseThrow(
                                () ->
                                        new IOException(
                                                repository
                                                        + "/"
                                                        + path
                                                        + " answered 404, not a listing"));
        for (Artifactory.Child child : children) {
            if (child.folder()) {
                nested = true;
            } else {
                files.put(child.name(), artifactory.created(repository, path + "/" + child.name()));
            }
        }
        return new Folder(name, files, nested);
    }

    private void say(String repository, String root, Selection selection, List<Folder> folders) {
        final Map<String, Folder> byName = new TreeMap<>();
        folders.forEach(folder -> byName.put(folder.name(), folder));
        for (String name : selection.deleted()) {
            final Instant newest =
                    Objects.requireNonNull(byName.get(name)).files().values().stream()
                            .max(Comparator.naturalOrder())
                            .orElseThrow();
            out.println("delete " + repository + "/" + root + "/" + name + "  " + newest);
        }
        out.println(
                "keep   " + repository + "/" + root + "  " + String.join(" ", selection.kept()));
    }

    /** Deletes what the plan says; an unanswered call stops this repository's deletions. */
    private int deleteAll(Repository repository, Map<String, Selection> plan, Instant now) {
        int gone = 0;
        int failed = 0;
        boolean unanswered = false;
        for (Map.Entry<String, Selection> product : plan.entrySet()) {
            final String prefix = product.getKey();
            for (String name : product.getValue().deleted()) {
                if (unanswered) {
                    break;
                }
                final String path = repository.deletePath(prefix, name);
                try {
                    // Deleting a folder takes whatever lies in it now, so it is looked at once
                    // more.
                    final Folder before = folder(repository.key(), repository.root(prefix), name);
                    if (!isOld(before, now.minus(AGE))) {
                        out.println("keep   " + repository.key() + "/" + path + "  changed");
                        continue;
                    }
                    artifactory.delete(repository.key(), path);
                    gone++;
                    out.println("gone   " + repository.key() + "/" + path);
                } catch (IOException ex) {
                    failed++;
                    unanswered = ex instanceof Artifactory.Unanswered;
                    err.println(
                            "could not delete "
                                    + repository.key()
                                    + "/"
                                    + path
                                    + ": "
                                    + Web.reason(ex)
                                    + (unanswered ? "; no further delete there" : ""));
                }
            }
        }
        out.println(repository.label() + ": deleted " + gone + ", could not delete " + failed);
        if (unanswered) {
            return Stop.UNANSWERED;
        }
        return failed == 0 ? 0 : Stop.REFUSED;
    }
}
