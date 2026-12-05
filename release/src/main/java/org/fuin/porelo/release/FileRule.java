package org.fuin.porelo.release;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** A rule that reads one workflow or action file as a whole. */
interface FileRule extends Rule {

    /**
     * Says whether the rule reads this file.
     *
     * @param relative The file's path under the checked directory.
     * @return {@code true} when {@link #check} is to run on it
     */
    boolean appliesTo(Path relative);

    /**
     * Finds what the file does wrong.
     *
     * @param relative The file's path under the checked directory.
     * @param lines The file's lines.
     * @return Each fault, complete with the file named, possibly none.
     * @throws IOException If the YAML parser cannot read the input.
     */
    List<String> check(Path relative, List<String> lines) throws IOException;
}
