/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182: each mass cancel report's id is its own, whichever process or start made it.
@Tag("unit")
class MassActionReportIdsTest {

    @Test
    @DisplayName("an id is a hex value for the process, then a counter, and none is made twice")
    void anIdIsAHexValueForTheProcessThenACounter() {
        MassActionReportIds first = new MassActionReportIds();
        MassActionReportIds second = new MassActionReportIds();
        Set<String> ids = new HashSet<>();
        for (int i = 1; i <= 100; i++) {
            String id = first.next();
            assertThat(id).matches("[0-9a-f]{1,16}-" + i);
            ids.add(id);
            ids.add(second.next());
        }
        assertThat(ids).hasSize(200);
    }
}
