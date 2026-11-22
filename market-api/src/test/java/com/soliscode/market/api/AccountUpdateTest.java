/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// An account update is empty when it sets nothing, and touches the risk fields when it sets a limit.
@Tag("unit")
class AccountUpdateTest {

    @Test
    @DisplayName("an update setting nothing is empty and touches no risk field")
    void anUpdateSettingNothing() {
        AccountUpdate none = new AccountUpdate(null, null, null, null, null, null, null, null);
        assertThat(none.isEmpty()).isTrue();
        assertThat(none.touchesRiskFields()).isFalse();
    }

    @Test
    @DisplayName("a rename is not empty but touches no risk field")
    void aRenameTouchesNoRiskField() {
        AccountUpdate rename = new AccountUpdate("ACC", null, null, null, null, null, null, null);
        assertThat(rename.isEmpty()).isFalse();
        assertThat(rename.touchesRiskFields()).isFalse();
    }

    @Test
    @DisplayName("each limit on its own makes the update non-empty and a risk change")
    void eachLimitOnItsOwnIsARiskChange() {
        for (int field = 0; field < 7; field++) {
            Long[] limits = new Long[7];
            limits[field] = 5L;
            AccountUpdate u = new AccountUpdate(null, limits[0], limits[1], limits[2], limits[3], limits[4],
                    limits[5], limits[6]);
            assertThat(u.isEmpty()).as("limit %d", field).isFalse();
            assertThat(u.touchesRiskFields()).as("limit %d", field).isTrue();
        }
    }
}
