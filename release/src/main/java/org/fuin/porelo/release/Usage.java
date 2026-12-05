package org.fuin.porelo.release;

import java.io.PrintStream;

/** How a command says it was called wrongly. */
final class Usage {

    private Usage() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Says how a command is used.
     *
     * <p>A usage error is exit 2, never 1: a caller must not read a mistyped workflow as "a person
     * must look".
     *
     * @param err where it goes
     * @param expected the command and its arguments
     * @return 2
     */
    static int print(PrintStream err, String expected) {
        err.println("usage: " + expected);
        return 2;
    }
}
