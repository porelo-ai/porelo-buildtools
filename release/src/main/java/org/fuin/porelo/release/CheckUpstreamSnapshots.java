package org.fuin.porelo.release;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.jspecify.annotations.Nullable;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Refuses a repository whose settings could send the forge's credential to a host other than the
 * forge's registry, or read snapshots outside the profiles that are meant to.
 *
 * <p>On a forge whose registry holds only its organization's packages, snapshots of everything else
 * come from a second, anonymous repository the forge names, which never gets the forge's token.
 * Maven sends a server's credential to every repository and mirror of the same id, wherever its URL
 * points, so a second repository under the forge's id would hand the token to that host.
 */
final class CheckUpstreamSnapshots {

    /** The server id that carries the forge's read-only token. */
    private static final String FORGE = "porelo-forge";

    private static final String FORGE_URL = "${env.MAVEN_SNAPSHOTS_URL}";

    private static final String UPSTREAM = "porelo-upstream-snapshots";

    private static final String UPSTREAM_URL = "${env.MAVEN_UPSTREAM_SNAPSHOTS_URL}";

    private static final Set<String> SERVERS = Set.of("central-sonatype", FORGE);

    private static final Set<String> SNAPSHOT_PROFILES = Set.of("forge", "standard", "upstream");

    /** Maven's id for a profile or a server that names none. */
    private static final String DEFAULT_ID = "default";

    private final PrintStream out;

    private final PrintStream err;

    /**
     * Constructor.
     *
     * @param out where the result goes
     * @param err where a refusal goes
     */
    CheckUpstreamSnapshots(PrintStream out, PrintStream err) {
        this.out = out;
        this.err = err;
    }

    /**
     * Checks one repository.
     *
     * @param root its root, holding {@code settings.xml} and {@code pom.xml}
     * @return 0 when it holds, {@link Stop#REFUSED} when a rule is broken, {@link Stop#UNANSWERED}
     *     when a file is missing or does not read
     */
    int check(Path root) {
        final Document settings;
        final Document pom;
        try {
            settings = parse(root.resolve("settings.xml"));
            pom = parse(root.resolve("pom.xml"));
        } catch (IOException e) {
            err.println("could not check the upstream snapshots - " + e.getMessage());
            return Stop.UNANSWERED;
        }
        final List<String> faults = new ArrayList<>();
        servers(settings, faults);
        urls(settings, FORGE, FORGE_URL, faults);
        urls(settings, UPSTREAM, UPSTREAM_URL, faults);
        leaks(settings, pom, faults);
        profiles(settings, faults);
        if (!faults.isEmpty()) {
            faults.forEach(err::println);
            return Stop.REFUSED;
        }
        out.println("OK    upstream snapshots in " + root);
        return 0;
    }

    private static void servers(Document settings, List<String> faults) {
        final Set<String> found = serverIds(settings);
        if (!found.equals(SERVERS)) {
            faults.add(
                    "settings.xml: it gives credentials for servers "
                            + found
                            + ", and must give them for exactly "
                            + new TreeSet<>(SERVERS));
        }
    }

    /** One repository and one plugin repository of the id, each at the address, and no other. */
    private static void urls(Document settings, String id, String expected, List<String> faults) {
        final List<String> found = new ArrayList<>();
        boolean exact = true;
        for (final String tag : List.of("repository", "pluginRepository")) {
            final List<String> urls =
                    repositories(settings.getDocumentElement()).stream()
                            .filter(each -> tag.equals(each.getTagName()))
                            .filter(each -> id.equals(child(each, "id", DEFAULT_ID)))
                            .map(each -> child(each, "url", ""))
                            .toList();
            found.add(tag + " " + urls);
            exact &= urls.size() == 1 && expected.equals(urls.getFirst());
        }
        if (!exact) {
            faults.add(
                    "settings.xml: it must hold exactly one repository and one pluginRepository"
                            + " of id "
                            + id
                            + ", each at "
                            + expected
                            + ", and it finds "
                            + String.join(", ", found));
        }
    }

    /** What could send a server's credential to a host other than the forge's registry. */
    private static void leaks(Document settings, Document pom, List<String> faults) {
        for (final Element repository : repositories(pom.getDocumentElement())) {
            faults.add(
                    "pom.xml: it names repository "
                            + child(repository, "id", DEFAULT_ID)
                            + ", which no profile of settings.xml turns off");
        }
        if (settings.getElementsByTagName("mirror").getLength() > 0) {
            faults.add("settings.xml: it has a mirror, which takes over a repository's id and URL");
        }
        for (final String tag : List.of("server", "repository", "pluginRepository", "mirror")) {
            final NodeList nodes = settings.getElementsByTagName(tag);
            for (int i = 0; i < nodes.getLength(); i++) {
                interpolated((Element) nodes.item(i), "settings.xml", faults);
            }
        }
        final Set<String> servers = serverIds(settings);
        final List<Element> sent = new ArrayList<>(repositories(settings.getDocumentElement()));
        sent.forEach(each -> credential(each, servers, "settings.xml: repository ", faults));
        for (final String tag : List.of("repository", "snapshotRepository")) {
            final NodeList nodes = pom.getElementsByTagName(tag);
            for (int i = 0; i < nodes.getLength(); i++) {
                final Element each = (Element) nodes.item(i);
                if (deploys(each)) {
                    interpolated(each, "pom.xml", faults);
                    credential(each, servers, "pom.xml: distributionManagement ", faults);
                }
            }
        }
    }

    /** A repository of a server's id is sent that credential, so it may only be the forge's. */
    private static void credential(
            Element repository, Set<String> servers, String where, List<String> faults) {
        final String id = child(repository, "id", DEFAULT_ID);
        final String url = child(repository, "url", "");
        if (servers.contains(id) && !(FORGE.equals(id) && FORGE_URL.equals(url))) {
            faults.add(
                    where
                            + repository.getTagName()
                            + " "
                            + id
                            + " at "
                            + url
                            + " gets server "
                            + id
                            + "'s credential");
        }
    }

    /** Maven interpolates an id, so one written as a property could name any server's. */
    private static void interpolated(Element element, String file, List<String> faults) {
        final String id = child(element, "id", DEFAULT_ID);
        if (id.contains("${")) {
            faults.add(
                    file
                            + ": the id "
                            + id
                            + " of a "
                            + element.getTagName()
                            + " holds ${, which Maven interpolates, so it could name any server");
        }
    }

    private static void profiles(Document settings, List<String> faults) {
        final Set<String> reading = new TreeSet<>();
        final NodeList profiles = settings.getElementsByTagName("profile");
        for (int i = 0; i < profiles.getLength(); i++) {
            final Element profile = (Element) profiles.item(i);
            if (repositories(profile).stream().anyMatch(CheckUpstreamSnapshots::takesSnapshots)) {
                reading.add(child(profile, "id", DEFAULT_ID));
            }
        }
        if (!reading.equals(SNAPSHOT_PROFILES)) {
            faults.add(
                    "settings.xml: snapshots are read in profiles "
                            + reading
                            + ", and may be read in exactly "
                            + new TreeSet<>(SNAPSHOT_PROFILES));
        }
    }

    /**
     * Snapshots are on unless the repository's own {@code snapshots} says {@code enabled} false.
     */
    private static boolean takesSnapshots(Element repository) {
        final Element snapshots = childElement(repository, "snapshots");
        return snapshots == null || !"false".equalsIgnoreCase(child(snapshots, "enabled", "true"));
    }

    private static Set<String> serverIds(Document settings) {
        final Set<String> ids = new TreeSet<>();
        final NodeList servers = settings.getElementsByTagName("server");
        for (int i = 0; i < servers.getLength(); i++) {
            ids.add(child((Element) servers.item(i), "id", DEFAULT_ID));
        }
        return ids;
    }

    private static boolean deploys(Element repository) {
        return "distributionManagement".equals(repository.getParentNode().getNodeName());
    }

    /** Every repository and plugin repository below an element, in document order. */
    private static List<Element> repositories(Element root) {
        final List<Element> found = new ArrayList<>();
        for (final String tag : List.of("repository", "pluginRepository")) {
            final NodeList nodes = root.getElementsByTagName(tag);
            for (int i = 0; i < nodes.getLength(); i++) {
                final Element each = (Element) nodes.item(i);
                // A pom's distributionManagement deploys; it is not read from.
                if (!deploys(each)) {
                    found.add(each);
                }
            }
        }
        return found;
    }

    /** The text of an element's own child of that name, stripped, or the fallback without one. */
    private static String child(Element parent, String name, String fallback) {
        final Element found = childElement(parent, name);
        return found == null ? fallback : found.getTextContent().strip();
    }

    private static @Nullable Element childElement(Element parent, String name) {
        final NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            final Node node = children.item(i);
            if (node instanceof Element element && name.equals(element.getTagName())) {
                return element;
            }
        }
        return null;
    }

    private static Document parse(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException(file.getFileName() + " is missing");
        }
        try {
            final DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            return factory.newDocumentBuilder().parse(file.toFile());
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException(file.getFileName() + " does not read: " + e.getMessage(), e);
        }
    }
}
