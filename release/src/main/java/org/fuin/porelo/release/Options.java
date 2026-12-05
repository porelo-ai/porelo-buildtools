package org.fuin.porelo.release;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** Arguments split into positional ones, options with a value, and flags. */
record Options(List<String> positional, Map<String, String> values, Set<String> flags) {

    /**
     * Parses, refusing anything it was not told about rather than ignoring it.
     *
     * @return the options, or null when an argument is unknown or a value is missing
     */
    static @Nullable Options parse(List<String> args, Set<String> valued, Set<String> flagged) {
        final List<String> positional = new ArrayList<>();
        final Map<String, String> values = new HashMap<>();
        final Set<String> flags = new HashSet<>();
        for (int i = 0; i < args.size(); i++) {
            final String arg = args.get(i);
            final int equals = arg.indexOf('=');
            final String name = arg.startsWith("--") && equals > 0 ? arg.substring(0, equals) : arg;
            if (valued.contains(name)) {
                if (equals > 0) {
                    values.put(name, arg.substring(equals + 1));
                } else if (i + 1 < args.size()) {
                    values.put(name, args.get(++i));
                } else {
                    return null;
                }
            } else if (flagged.contains(arg)) {
                flags.add(arg);
            } else if (arg.startsWith("--")) {
                return null;
            } else {
                positional.add(arg);
            }
        }
        return new Options(positional, values, flags);
    }

    @Nullable String value(String name) {
        return values.get(name);
    }

    boolean flag(String name) {
        return flags.contains(name);
    }

    Path pom() {
        final String pom = values.get("--pom");
        return Path.of(pom == null ? "pom.xml" : pom);
    }
}
