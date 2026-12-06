package org.fuin.porelo.machines;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Tests for the accounts an acceptance leg provisions. */
class LegAccountsTest {

    @Test
    void namesItsAccountsTheFirstAsAlwaysAndMakesEachLingeringWithThisRunsKey() {
        assertThat(LegAccounts.accounts(1)).containsExactly("acceptance");
        assertThat(LegAccounts.accounts(3))
                .containsExactly("acceptance", "acceptance2", "acceptance3");
        assertThat(LegAccounts.account("acceptance2"))
                .contains("useradd -m -s /bin/bash acceptance2")
                .contains("loginctl enable-linger acceptance2")
                .contains("/home/acceptance2/.ssh/authorized_keys");
    }
}
