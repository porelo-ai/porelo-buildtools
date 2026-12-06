package org.fuin.porelo.machines;

import java.util.ArrayList;
import java.util.List;

/** The unprivileged accounts an acceptance leg runs its scenarios under. */
final class LegAccounts {

    /** What the accounts beside the first are called, numbered from 2. */
    private static final String EXTRA = "acceptance";

    /** Prevents instantiation of this utility class. */
    private LegAccounts() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Names the accounts a leg runs its scenarios under: the first is the one it always had.
     *
     * @param count How many.
     * @return The accounts, the first one first.
     */
    static List<String> accounts(int count) {
        if (count < 1) {
            throw new IllegalArgumentException("a leg needs at least one account, not " + count);
        }
        final List<String> users = new ArrayList<>(List.of(AgentLeg.USER));
        for (int at = 2; at <= count; at++) {
            users.add(EXTRA + at);
        }
        return List.copyOf(users);
    }

    /**
     * Makes one unprivileged account, as root: lingering, so its user manager and daemon survive
     * between connections, and this run's key. Subordinate ranges for rootless podman come from
     * {@code useradd}.
     *
     * @param user The account.
     * @return The command.
     */
    static String account(String user) {
        return account(user, "/root/.ssh/authorized_keys");
    }

    /** Creates an account using the authorized keys of the connection that provisioned it. */
    static String account(String user, String authorizedKeys) {
        return "id -u "
                + user
                + " >/dev/null 2>&1 || useradd -m -s /bin/bash "
                + user
                + "; loginctl enable-linger "
                + user
                + "; install -d -m 0700 -o "
                + user
                + " -g "
                + user
                + " /home/"
                + user
                + "/.ssh"
                + " && install -m 0600 -o "
                + user
                + " -g "
                + user
                + " "
                + authorizedKeys
                + " /home/"
                + user
                + "/.ssh/authorized_keys";
    }
}
