package org.fuin.porelo.release;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * A repository's {@code downloads.yml}: every outside host its builds fetch from, how each is
 * fetched, where its pins live, and which files {@code check-fetches} lets through.
 *
 * <p>The form is in {@code doc/downloads-yml.md}. It is read strictly: a key that is not part of
 * it, a missing key, a path that leaves the repository or a malformed digest ends the read with a
 * message that names the file and the key. A pin is never written a second time here; the entry
 * names the file that holds it, and {@link #resolve} reads it from there.
 *
 * @param hosts the hosts, in the order written
 * @param check directories searched beyond the four every repository has
 * @param exempt files {@code check-fetches} lets through, each with its reason
 */
record Downloads(List<Host> hosts, List<String> check, List<Exempt> exempt) {

    /** The file's name, at a repository's root. */
    static final String FILE = "downloads.yml";

    /** What a host's address is fetched for. */
    enum Kind {
        /** A file with a pinned digest. */
        FILE,
        /** A container image pinned by digest. */
        IMAGE,
        /** An operating system's package archive. */
        PACKAGE,
        /** A build tool's registry, held by the CI cache alone. */
        REGISTRY,
        /** A service read for what it says, with no digest to check. */
        API;

        String text() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** What fetches it. */
    enum Mechanism {
        /** The shared {@code pinned_fetch} with its second source. */
        PINNED_FETCH("pinned_fetch"),
        /** The shared {@code pinned_retry}, bounding and retrying a call. */
        PINNED_RETRY("pinned_retry"),
        /** The shared package command with its cache. */
        POROLO_PACKAGES("porelo-packages"),
        /** The shared image command with its second source. */
        POROLO_IMAGE("porelo-image"),
        /** Nothing: the host is the only source, and the entry says why. */
        NONE("none");

        private final String text;

        Mechanism(String text) {
            this.text = text;
        }

        String text() {
            return text;
        }
    }

    /**
     * One host.
     *
     * @param host its name, lower case
     * @param kind what it is fetched for
     * @param mechanism what fetches it
     * @param pins where its pins live
     * @param reason why it has no second source, or {@code null}
     */
    record Host(
            String host,
            Kind kind,
            Mechanism mechanism,
            List<PinRef> pins,
            @Nullable String reason) {}

    /**
     * A file {@code check-fetches} lets through.
     *
     * @param file the file, relative to the repository
     * @param reason why it may fetch bare
     */
    record Exempt(String file, String reason) {}

    /** Where one pin lives: one of seven forms. */
    sealed interface PinRef {}

    /**
     * A key of a YAML file.
     *
     * @param file the YAML file
     * @param key the dotted key
     */
    record Keyed(String file, String key) implements PinRef {}

    /**
     * A text file that holds the pin alone.
     *
     * @param file the file
     */
    record Whole(String file) implements PinRef {}

    /**
     * Two properties of a Java properties file.
     *
     * @param file the file
     * @param url the property holding the address
     * @param sha256 the property holding the digest
     */
    record Property(String file, String url, String sha256) implements PinRef {}

    /**
     * A file whose address a pom's properties are put into.
     *
     * @param pom the pom
     * @param url the address with at least one <code>${property}</code>
     * @param sha256 the property holding the digest
     */
    record PomFile(String pom, String url, String sha256) implements PinRef {}

    /**
     * An image whose reference a pom's properties are put into.
     *
     * @param pom the pom
     * @param image the reference with at least one <code>${property}</code>
     */
    record PomImage(String pom, String image) implements PinRef {}

    /**
     * Every artifact with a digest in a module's filtered agent definition.
     *
     * @param module the module's directory, {@code .} for the root module
     * @param file the filtered definition relative to the module, or {@code null} for the one the
     *     module's pom names
     */
    record Definition(String module, @Nullable String file) implements PinRef {}

    /**
     * A pin written here, where no other file holds it.
     *
     * @param url the address
     * @param sha256 the digest
     */
    record Literal(String url, String sha256) implements PinRef {}

    /**
     * Everything the pins name.
     *
     * @param files the pinned files
     * @param images the pinned images
     */
    record Pins(List<PinnedMirror.Pin> files, List<Image> images) {}

    /**
     * A pinned image.
     *
     * @param what where it is pinned, for what is said
     * @param reference {@code name[:tag]@sha256:<digest>}
     */
    record Image(String what, String reference) {

        /**
         * The digest part.
         *
         * @return {@code sha256:<digest>}
         */
        String digest() {
            return reference.substring(reference.indexOf('@') + 1);
        }
    }

    /** Where an image is copied into the second source. */
    interface ImageMirror {

        /**
         * Copies an image to {@code porelo-images} by its digest, leaving one already there.
         *
         * @param image the image
         * @return 0 when it is there now, else a {@link Stop} code
         */
        int copy(Image image);
    }

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private static final Pattern HOST =
            Pattern.compile("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+");

    static final Pattern IMAGE =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/:-]*@sha256:[0-9a-f]{64}");

    private static final Pattern FROM =
            Pattern.compile("(?i)^\\s*FROM\\s+(?:--\\S+\\s+)*(\\S+)(?:\\s+AS\\s+(\\S+))?\\s*$");

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z0-9._-]+)}");

    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._@+-]+");

    private static final List<String> FORMS =
            List.of(
                    "{file, key}",
                    "{file}",
                    "{file, url, sha256}",
                    "{pom, url, sha256}",
                    "{pom, image}",
                    "{definition}",
                    "{definition, file}",
                    "{url, sha256}");

    /**
     * Reads a repository's {@code downloads.yml}.
     *
     * @param root the repository
     * @return the file's content
     * @throws Stop refused when the file is missing, malformed or holds a key it must not
     */
    static Downloads read(Path root) throws Stop {
        final Path file = root.resolve(FILE);
        final String text;
        try {
            text = Files.readString(file);
        } catch (IOException ex) {
            throw Stop.refused("cannot read " + file + ": " + ex.getMessage(), ex);
        }
        return parse(new StringReader(text), FILE);
    }

    /**
     * Reads the form from a reader.
     *
     * @param reader the text
     * @param origin the file's name, for a refusal
     * @return the content
     * @throws Stop refused as {@link #read} does
     */
    static Downloads parse(Reader reader, String origin) throws Stop {
        final LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        final Object loaded;
        try {
            loaded = new Yaml(new SafeConstructor(options)).load(reader);
        } catch (RuntimeException ex) {
            throw fault(origin, "", "is no YAML: " + ex.getMessage());
        }
        final Map<String, Object> top =
                mapping(loaded, origin, "", Set.of("hosts"), Set.of("check", "exempt"));
        final List<Host> hosts = new ArrayList<>();
        final Set<String> seen = new LinkedHashSet<>();
        final List<?> hostList = list(top.get("hosts"), origin, "hosts");
        for (int i = 0; i < hostList.size(); i++) {
            final Host host = host(hostList.get(i), origin, "hosts[" + i + "]");
            if (!seen.add(host.host() + " " + host.kind().text() + " " + host.mechanism().text())) {
                throw fault(
                        origin,
                        "hosts[" + i + "].host",
                        "names "
                                + host.host()
                                + " twice as kind "
                                + host.kind().text()
                                + " with mechanism "
                                + host.mechanism().text());
            }
            hosts.add(host);
        }
        final List<String> check = new ArrayList<>();
        final List<?> checkList = optionalList(top.get("check"), origin, "check");
        for (int i = 0; i < checkList.size(); i++) {
            check.add(path(checkList.get(i), origin, "check[" + i + "]"));
        }
        final List<Exempt> exempt = new ArrayList<>();
        final Set<String> exempted = new LinkedHashSet<>();
        final List<?> exemptList = optionalList(top.get("exempt"), origin, "exempt");
        for (int i = 0; i < exemptList.size(); i++) {
            final String where = "exempt[" + i + "]";
            final Map<String, Object> entry =
                    mapping(exemptList.get(i), origin, where, Set.of("file", "reason"), Set.of());
            final String file = path(entry.get("file"), origin, where + ".file");
            if (!exempted.add(file)) {
                throw fault(origin, where + ".file", "names " + file + " twice");
            }
            exempt.add(new Exempt(file, text(entry.get("reason"), origin, where + ".reason")));
        }
        return new Downloads(List.copyOf(hosts), List.copyOf(check), List.copyOf(exempt));
    }

    private static Host host(Object value, String origin, String where) throws Stop {
        final Map<String, Object> entry =
                mapping(
                        value,
                        origin,
                        where,
                        Set.of("host", "kind", "mechanism"),
                        Set.of("pins", "reason"));
        final String name = text(entry.get("host"), origin, where + ".host");
        if (!HOST.matcher(name).matches()) {
            throw fault(origin, where + ".host", "is " + name + ", not a lower case host name");
        }
        final Kind kind = choice(Kind.values(), entry.get("kind"), origin, where + ".kind");
        final Mechanism mechanism =
                choice(Mechanism.values(), entry.get("mechanism"), origin, where + ".mechanism");
        final List<PinRef> pins = new ArrayList<>();
        final List<?> pinList = optionalList(entry.get("pins"), origin, where + ".pins");
        for (int i = 0; i < pinList.size(); i++) {
            pins.add(pin(pinList.get(i), origin, where + ".pins[" + i + "]"));
        }
        final String reason =
                entry.containsKey("reason")
                        ? text(entry.get("reason"), origin, where + ".reason")
                        : null;
        if (mechanism == Mechanism.NONE && reason == null) {
            throw fault(origin, where + ".reason", "is required with mechanism none");
        }
        if (kind == Kind.REGISTRY && mechanism != Mechanism.NONE) {
            throw fault(origin, where + ".mechanism", "must be none for a registry");
        }
        if (pins.isEmpty()
                && reason == null
                && (mechanism == Mechanism.PINNED_FETCH || mechanism == Mechanism.POROLO_IMAGE)) {
            throw fault(
                    origin,
                    where + ".pins",
                    "are required with "
                            + mechanism.text()
                            + ", or a reason says why there are none");
        }
        if (!pins.isEmpty()
                && mechanism != Mechanism.PINNED_FETCH
                && mechanism != Mechanism.POROLO_IMAGE) {
            throw fault(
                    origin,
                    where + ".pins",
                    "belong to pinned_fetch or porelo-image, not " + mechanism.text());
        }
        if (mechanism == Mechanism.POROLO_IMAGE && kind != Kind.IMAGE) {
            throw fault(origin, where + ".kind", "must be image with porelo-image");
        }
        if (mechanism == Mechanism.POROLO_PACKAGES && kind != Kind.PACKAGE) {
            throw fault(origin, where + ".kind", "must be package with porelo-packages");
        }
        return new Host(name, kind, mechanism, List.copyOf(pins), reason);
    }

    private static PinRef pin(Object value, String origin, String where) throws Stop {
        if (!(value instanceof Map<?, ?> map)) {
            throw fault(origin, where, "must be a mapping of one of " + FORMS);
        }
        final Set<String> keys = new LinkedHashSet<>();
        for (final Object key : map.keySet()) {
            keys.add(String.valueOf(key));
        }
        if (keys.equals(Set.of("file", "key"))) {
            final Map<String, Object> pin = strings(map, origin, where);
            return new Keyed(
                    path(pin.get("file"), origin, where + ".file"),
                    key(text(pin.get("key"), origin, where + ".key"), origin, where + ".key"));
        }
        if (keys.equals(Set.of("file"))) {
            return new Whole(path(map.get("file"), origin, where + ".file"));
        }
        if (keys.equals(Set.of("file", "url", "sha256"))) {
            final Map<String, Object> pin = strings(map, origin, where);
            return new Property(
                    path(pin.get("file"), origin, where + ".file"),
                    property(pin.get("url"), origin, where + ".url"),
                    property(pin.get("sha256"), origin, where + ".sha256"));
        }
        if (keys.equals(Set.of("pom", "url", "sha256"))) {
            final Map<String, Object> pin = strings(map, origin, where);
            return new PomFile(
                    path(pin.get("pom"), origin, where + ".pom"),
                    template(pin.get("url"), origin, where + ".url"),
                    property(pin.get("sha256"), origin, where + ".sha256"));
        }
        if (keys.equals(Set.of("pom", "image"))) {
            return new PomImage(
                    path(map.get("pom"), origin, where + ".pom"),
                    template(map.get("image"), origin, where + ".image"));
        }
        if (keys.equals(Set.of("definition")) || keys.equals(Set.of("definition", "file"))) {
            final Object module = map.get("definition");
            return new Definition(
                    ".".equals(module) ? "." : path(module, origin, where + ".definition"),
                    map.containsKey("file")
                            ? path(map.get("file"), origin, where + ".file")
                            : null);
        }
        if (keys.equals(Set.of("url", "sha256"))) {
            final Map<String, Object> pin = strings(map, origin, where);
            final String url = text(pin.get("url"), origin, where + ".url");
            final String sha256 = text(pin.get("sha256"), origin, where + ".sha256");
            literal(url, sha256, origin, where);
            return new Literal(url, sha256);
        }
        throw fault(origin, where, "has the keys " + keys + "; a pin is one of " + FORMS);
    }

    private static void literal(String url, String sha256, String origin, String where)
            throws Stop {
        try {
            PinnedMirror.pin("a pin", url, sha256, Path.of(origin));
        } catch (Stop stop) {
            throw fault(origin, where, "is no pin: " + stop.getMessage());
        }
    }

    private static Map<String, Object> strings(Map<?, ?> map, String origin, String where) {
        final Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    /** A text with a pom's property in it: without one, the pin would be written twice. */
    private static String template(@Nullable Object value, String origin, String where)
            throws Stop {
        final String text = text(value, origin, where);
        if (!PLACEHOLDER.matcher(text).find()) {
            throw fault(origin, where, "is " + text + ", which names no ${property}");
        }
        return text;
    }

    /** The template with each property's value, which is taken as it stands. */
    private static String filled(Pom pom, String template) throws Stop {
        final Matcher placeholder = PLACEHOLDER.matcher(template);
        final StringBuilder result = new StringBuilder();
        while (placeholder.find()) {
            placeholder.appendReplacement(
                    result, Matcher.quoteReplacement(pom.required(placeholder.group(1))));
        }
        placeholder.appendTail(result);
        if (result.indexOf("$") >= 0) {
            throw Stop.refused(pom.file() + ": " + template + " becomes " + result);
        }
        return result.toString();
    }

    private static String property(@Nullable Object value, String origin, String where)
            throws Stop {
        final String name = text(value, origin, where);
        if (!Pattern.matches("[A-Za-z0-9._-]+", name)) {
            throw fault(origin, where, "is " + name + ", not a property name");
        }
        return name;
    }

    private static String key(String key, String origin, String where) throws Stop {
        for (final String part : key.split("\\.", -1)) {
            if (!SEGMENT.matcher(part).matches()) {
                throw fault(origin, where, "is " + key + ", not a dotted key");
            }
        }
        return key;
    }

    /** A relative path inside the repository, written with slashes and no {@code ..}. */
    private static String path(@Nullable Object value, String origin, String where) throws Stop {
        final String text = text(value, origin, where);
        final Path path;
        try {
            path = Path.of(text);
        } catch (java.nio.file.InvalidPathException ex) {
            throw fault(origin, where, "is " + text.replace('\0', '?') + ", not a path");
        }
        return plain(text, path, origin, where);
    }

    /** The checks of {@link #path} on the path the system made of {@code text}. */
    static String plain(String text, Path path, String origin, String where) throws Stop {
        if (path.isAbsolute() || text.startsWith("/") || text.contains("\\")) {
            throw fault(origin, where, "is " + text + ", which must be a relative path");
        }
        for (final Path part : path) {
            if (part.toString().equals("..")) {
                throw fault(origin, where, "is " + text + ", which leaves the repository");
            }
        }
        // Its parts joined by '/', never path.toString(), which writes the system's separator.
        final List<String> parts = new ArrayList<>();
        for (final Path part : path) {
            parts.add(part.toString());
        }
        if (!text.equals(String.join("/", parts)) || !path.equals(path.normalize())) {
            throw fault(origin, where, "is " + text + ", not a plain path");
        }
        return text;
    }

    private static String text(@Nullable Object value, String origin, String where) throws Stop {
        if (!(value instanceof String text) || text.isBlank()) {
            throw fault(origin, where, "is required and must be non-blank text");
        }
        return text;
    }

    private static <E extends Enum<E>> E choice(
            E[] values, @Nullable Object value, String origin, String where) throws Stop {
        final String text = text(value, origin, where);
        final List<String> names = new ArrayList<>();
        for (final E candidate : values) {
            final String name =
                    candidate instanceof Kind kind
                            ? kind.text()
                            : candidate instanceof Mechanism mechanism
                                    ? mechanism.text()
                                    : candidate.name();
            names.add(name);
            if (name.equals(text)) {
                return candidate;
            }
        }
        throw fault(origin, where, "is " + text + ", not one of " + names);
    }

    private static List<?> list(@Nullable Object value, String origin, String where) throws Stop {
        if (!(value instanceof List<?> list)) {
            throw fault(origin, where, "is required and must be a list");
        }
        return list;
    }

    private static List<?> optionalList(@Nullable Object value, String origin, String where)
            throws Stop {
        return value == null ? List.of() : list(value, origin, where);
    }

    private static Map<String, Object> mapping(
            @Nullable Object value,
            String origin,
            String where,
            Set<String> required,
            Set<String> optional)
            throws Stop {
        if (!(value instanceof Map<?, ?> map)) {
            throw fault(origin, where, "must be a mapping");
        }
        final Map<String, Object> result = new LinkedHashMap<>();
        for (final Map.Entry<?, ?> entry : map.entrySet()) {
            final String key = String.valueOf(entry.getKey());
            if (!required.contains(key) && !optional.contains(key)) {
                throw fault(origin, join(where, key), "is no key of this form");
            }
            result.put(key, entry.getValue());
        }
        for (final String key : required) {
            if (!result.containsKey(key)) {
                throw fault(origin, join(where, key), "is required");
            }
        }
        return result;
    }

    private static String join(String where, String key) {
        return where.isEmpty() ? key : where + "." + key;
    }

    private static Stop fault(String origin, String where, String message) {
        return Stop.refused(origin + (where.isEmpty() ? "" : ": " + where) + " " + message);
    }

    /**
     * The pins every host names, read from the files that hold them.
     *
     * @param root the repository
     * @return the files and the images, in the order the hosts name them
     * @throws Stop refused when a pin's file is missing, leaves the repository, no longer holds its
     *     key or holds something that is not a pin; unanswered when a definition is not built
     */
    Pins resolve(Path root) throws Stop {
        return resolve(root, ref -> true);
    }

    /**
     * Reads every pin a checkout holds without a build: all but the built definitions'.
     *
     * @param root the repository
     * @return the files and the images, in the order the hosts name them
     * @throws Stop refused as {@link #resolve(Path)} is
     */
    Pins resolveUnbuilt(Path root) throws Stop {
        return resolve(root, ref -> !(ref instanceof Definition));
    }

    private Pins resolve(Path root, java.util.function.Predicate<PinRef> asked) throws Stop {
        final List<PinnedMirror.Pin> files = new ArrayList<>();
        final List<Image> images = new ArrayList<>();
        for (final Host host : hosts) {
            for (final PinRef ref : host.pins()) {
                if (asked.test(ref)) {
                    resolve(root, host, ref, files, images);
                }
            }
        }
        return new Pins(List.copyOf(files), List.copyOf(images));
    }

    private static void resolve(
            Path root, Host host, PinRef ref, List<PinnedMirror.Pin> files, List<Image> images)
            throws Stop {
        final String what = host.host();
        switch (ref) {
            case Literal literal ->
                    files.add(
                            PinnedMirror.pin(what, literal.url(), literal.sha256(), Path.of(FILE)));
            case Keyed keyed -> {
                final Path file = inside(root, keyed.file());
                final Object value = keyed(file, keyed);
                if (value instanceof Map<?, ?> map) {
                    files.add(
                            PinnedMirror.pin(
                                    what,
                                    string(map.get("url"), file, keyed.key() + ".url"),
                                    string(map.get("sha256"), file, keyed.key() + ".sha256"),
                                    file));
                } else {
                    images.add(image(what, string(value, file, keyed.key()), file));
                }
            }
            case Whole whole -> whole(what, inside(root, whole.file()), files, images);
            case Property property -> {
                final Path file = inside(root, property.file());
                final Properties properties = new Properties();
                try (Reader reader = Files.newBufferedReader(file)) {
                    properties.load(reader);
                } catch (IOException | IllegalArgumentException ex) {
                    throw Stop.refused("cannot read " + file + ": " + ex.getMessage(), ex);
                }
                files.add(
                        PinnedMirror.pin(
                                what,
                                held(properties, property.url(), file),
                                held(properties, property.sha256(), file),
                                file));
            }
            case PomFile pinned -> {
                final Path file = inside(root, pinned.pom());
                final Pom pom = Pom.read(file);
                files.add(
                        PinnedMirror.pin(
                                what,
                                filled(pom, pinned.url()),
                                pom.required(pinned.sha256()),
                                file));
            }
            case PomImage pinned -> {
                final Path file = inside(root, pinned.pom());
                images.add(image(what, filled(Pom.read(file), pinned.image()), file));
            }
            case Definition definition -> {
                for (final Pinned.Artifact artifact :
                        definition(root, definition.module(), definition.file())) {
                    files.add(
                            PinnedMirror.pin(
                                    what,
                                    artifact.url(),
                                    String.valueOf(artifact.sha256()),
                                    Path.of(definition.module())));
                }
            }
        }
    }

    private static String held(Properties properties, String name, Path file) throws Stop {
        final String value = properties.getProperty(name);
        if (value == null || value.isBlank()) {
            throw Stop.refused(file + " no longer holds the property " + name);
        }
        return value.strip();
    }

    private static List<Pinned.Artifact> definition(
            Path root, String module, @Nullable String named) throws Stop {
        final Path directory = inside(root, module);
        final Path filtered;
        if (named != null) {
            filtered = directory.resolve(named);
            if (Files.exists(filtered)) {
                inside(root, ".".equals(module) ? named : module + "/" + named);
            }
        } else {
            final Path pomFile = directory.resolve("pom.xml");
            if (Files.exists(pomFile)) {
                inside(root, pomFile);
            }
            final Pom pom = Pom.read(pomFile);
            final String declared = pom.optional(Release.PREFIX + "definition");
            if (declared == null) {
                throw Stop.refused(pom.file() + " declares no " + Release.PREFIX + "definition");
            }
            try {
                filtered = Release.filtered(pom, pom.root().resolve(declared));
            } catch (IllegalArgumentException ex) {
                throw Stop.refused(
                        pom.file()
                                + ": "
                                + Release.PREFIX
                                + "definition "
                                + declared
                                + " is no path here",
                        ex);
            }
            if (Files.exists(filtered)) {
                inside(root, filtered);
            }
        }
        if (!Files.isRegularFile(filtered)) {
            throw Stop.unanswered(
                    filtered + " does not exist - build first, this reads what the build produced");
        }
        final Pinned pinned;
        try (Reader reader = Files.newBufferedReader(filtered)) {
            pinned = Pinned.read(reader, filtered.toString());
        } catch (IOException | Pinned.Unreadable ex) {
            throw Stop.refused("cannot read " + filtered + ": " + ex.getMessage(), ex);
        }
        final List<Pinned.Artifact> digested =
                pinned.artifacts().stream().filter(a -> a.sha256() != null).toList();
        if (digested.isEmpty()) {
            throw Stop.refused(filtered + " pins no artifact with a digest");
        }
        for (final Pinned.Artifact artifact : digested) {
            if (artifact.url().contains("${")) {
                throw Stop.refused(
                        filtered + " still holds " + artifact.url() + ": filtering did not run");
            }
        }
        return digested;
    }

    private static void whole(
            String what, Path file, List<PinnedMirror.Pin> files, List<Image> images) throws Stop {
        final List<String> lines;
        try {
            lines = Files.readAllLines(file);
        } catch (IOException ex) {
            throw Stop.refused("cannot read " + file + ": " + ex.getMessage(), ex);
        }
        final List<PinnedMirror.Pin> urls = new ArrayList<>();
        final List<Image> found = new ArrayList<>();
        final List<String> described = new ArrayList<>();
        final Set<String> stages = new LinkedHashSet<>();
        for (int i = 0; i < lines.size(); i++) {
            final String line = lines.get(i).strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            final Matcher from = FROM.matcher(line);
            if (from.matches()) {
                final String reference = from.group(1);
                if (stages.contains(reference) || reference.equals("scratch")) {
                    // A stage of the same file has no digest of its own.
                } else {
                    found.add(image(what, reference, file));
                    described.add("line " + (i + 1) + ": " + reference);
                }
                if (from.group(2) != null) {
                    stages.add(from.group(2));
                }
                continue;
            }
            final String[] words = line.split("\\s+");
            if (words.length == 1 && IMAGE.matcher(words[0]).matches()) {
                found.add(image(what, words[0], file));
                described.add("line " + (i + 1) + ": " + words[0]);
            } else if (words.length == 2 && words[0].startsWith("https://")) {
                urls.add(PinnedMirror.pin(what, words[0], words[1], file));
                described.add("line " + (i + 1) + ": " + words[0] + " " + words[1]);
            }
            // Any other line is the file's own business: a Containerfile has more than its FROM.
        }
        if (urls.size() + found.size() != 1) {
            throw Stop.refused(
                    file
                            + " must hold exactly one pin, and holds "
                            + (urls.size() + found.size())
                            + (described.isEmpty() ? "" : ": " + String.join("; ", described)));
        }
        files.addAll(urls);
        images.addAll(found);
    }

    private static Image image(String what, String reference, Path file) throws Stop {
        if (!IMAGE.matcher(reference).matches()) {
            throw Stop.refused(
                    file + " names the image " + reference + " without @sha256:<64 hex digits>");
        }
        return new Image(what + " (" + file + ")", reference);
    }

    private static String string(@Nullable Object value, Path file, String key) throws Stop {
        if (!(value instanceof String text) || text.isBlank()) {
            throw Stop.refused(file + " holds no text at " + key);
        }
        return text;
    }

    private static Object keyed(Path file, Keyed pin) throws Stop {
        final Object loaded;
        try (Reader reader = Files.newBufferedReader(file)) {
            final LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            loaded = new Yaml(new SafeConstructor(options)).load(reader);
        } catch (IOException | RuntimeException ex) {
            throw Stop.refused("cannot read " + file + ": " + ex.getMessage(), ex);
        }
        Object current = loaded;
        for (final String part : pin.key().split("\\.")) {
            Object next = null;
            if (current instanceof Map<?, ?> map) {
                for (final Map.Entry<?, ?> entry : map.entrySet()) {
                    if (String.valueOf(entry.getKey()).equals(part)) {
                        next = entry.getValue();
                    }
                }
            }
            if (next == null) {
                throw Stop.refused(file + " no longer holds the key " + pin.key());
            }
            current = next;
        }
        if (!(current instanceof Map<?, ?>) && !(current instanceof String)) {
            throw Stop.refused(
                    file + " holds neither a mapping nor an image reference at " + pin.key());
        }
        return current;
    }

    /** A path of the repository that exists, is no link out and stays inside. */
    static Path inside(Path root, String relative) throws Stop {
        return inside(root, root.resolve(relative), relative);
    }

    private static Path inside(Path root, Path file) throws Stop {
        return inside(root, file, file.toString());
    }

    private static Path inside(Path root, Path file, String relative) throws Stop {
        try {
            final Path real = file.toRealPath();
            if (!real.startsWith(root.toRealPath())) {
                throw Stop.refused(relative + " leads out of the repository");
            }
            return file;
        } catch (IOException ex) {
            throw Stop.refused(relative + " does not exist in " + root, ex);
        }
    }

    /**
     * Copies what the pins name: the files with the mirror, the images with the image mirror.
     *
     * @param pins what to copy
     * @param files the file mirror
     * @param images the image mirror
     * @return the worst code of the two
     */
    static int copy(Pins pins, PinnedMirror files, ImageMirror images) {
        int worst = files.run(pins.files());
        for (final Image image : pins.images()) {
            final int code = images.copy(image);
            if (code != 0 && (worst == 0 || code == Stop.REFUSED)) {
                worst = code;
            }
        }
        return worst;
    }
}
