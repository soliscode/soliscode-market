/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.KillSwitchScope;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0587 (ADR 059, section 5): the registry's blocks are its local ones and the shards' records'.
@Tag("unit")
class KillSwitchRegistryLogTest {

    private final KillSwitchRegistry registry = new KillSwitchRegistry();

    @Test
    void aTargetIsBlockedLocallyOrByAShardsRecord() {
        registry.blockSession(1);
        registry.logBlocks().killSwitch(0, KillSwitchScope.FIRM, 7, true, 5L);
        registry.logBlocks().killSwitch(1, KillSwitchScope.ACCOUNT, 9, true, 6L);

        assertThat(registry.isBlocked(1, 0, 0)).isTrue();
        assertThat(registry.isBlocked(2, 7, 0)).isTrue();
        assertThat(registry.isBlocked(2, 0, 9)).isTrue();
        assertThat(registry.isBlocked(2, 8, 10)).isFalse();
        assertThat(registry.isFirmBlocked(7)).isTrue();
        assertThat(registry.isAccountBlocked(9)).isTrue();
        assertThat(registry.isSessionBlocked(2)).isFalse();
    }

    @Test
    void queryBlockedListsTheUnion() {
        registry.blockFirm(3);
        registry.logBlocks().killSwitch(0, KillSwitchScope.FIRM, 7, true, 5L);
        registry.logBlocks().killSwitch(1, KillSwitchScope.FIRM, 7, true, 6L);
        registry.logBlocks().killSwitch(1, KillSwitchScope.FIRM, 3, true, 7L);
        registry.logBlocks().killSwitch(0, KillSwitchScope.SESSION, 4, true, 8L);

        assertThat(registry.blockedFirms()).containsExactly(3, 7);
        assertThat(registry.blockedSessions()).containsExactly(4);
        assertThat(registry.blockedAccounts()).isEmpty();
    }

    @Test
    void aLocalReleaseLeavesTheShardsBlock() {
        registry.blockFirm(7);
        registry.logBlocks().killSwitch(0, KillSwitchScope.FIRM, 7, true, 5L);
        registry.unblockFirm(7);
        assertThat(registry.isFirmBlocked(7)).as("until the shard's release record").isTrue();
    }

    @Test
    void onAClusterAReleaseRecordEndsTheLocalBlock() {
        registry.followReleases();
        registry.blockSession(1);
        registry.blockFirm(7);
        registry.blockAccount(9);

        registry.logBlocks().killSwitch(0, KillSwitchScope.SESSION, 1, false, 5L);
        registry.logBlocks().killSwitch(0, KillSwitchScope.FIRM, 7, false, 6L);
        registry.logBlocks().killSwitch(0, KillSwitchScope.ACCOUNT, 9, false, 7L);

        assertThat(registry.isBlocked(1, 7, 9)).isFalse();
    }

    @Test
    void outsideAClusterAReleaseRecordLeavesTheLocalBlock() {
        registry.blockFirm(7);
        registry.logBlocks().killSwitch(0, KillSwitchScope.FIRM, 7, false, 6L);
        assertThat(registry.isFirmBlocked(7)).isTrue();
    }

    @Test
    void clearAllClearsTheShardsRecordsToo() {
        registry.logBlocks().killSwitch(0, KillSwitchScope.FIRM, 7, true, 5L);
        registry.clearAll();
        assertThat(registry.isFirmBlocked(7)).isFalse();
    }
}
