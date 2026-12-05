package org.fuin.porelo.release;

import java.io.PrintStream;
import java.util.Map;

/**
 * What a command talks to: where it speaks, the web, the environment, and the container tool.
 *
 * @param out where an answer goes
 * @param err where a refusal and a usage line go
 * @param web how a page is read
 * @param env the job's environment
 * @param relock how a lock is made again
 */
record Invocation(
        PrintStream out, PrintStream err, Web web, Map<String, String> env, Relock relock) {

    /**
     * Names the invocation without the environment, which holds the job's tokens.
     *
     * @return the number of environment entries, not the entries
     */
    @Override
    public String toString() {
        return "Invocation[env entries=" + env.size() + "]";
    }
}
