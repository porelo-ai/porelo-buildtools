package org.fuin.porelo.release;

import java.util.List;

/** One command of the command line: reads its own arguments and runs. */
@FunctionalInterface
interface Command {

    /**
     * Runs the command.
     *
     * @param rest the arguments after the command's name
     * @param call what the command talks to
     * @return the exit code
     */
    int run(List<String> rest, Invocation call);
}
