/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.session.RiskKeys;
import com.soliscode.market.test.TopologyBRelaySystemTest;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 031 Phase 2 integration test — proves that a typed-config
/// mutation on the Topology B primary propagates to the relay process
/// via the admin broadcast Chronicle Queue within the expected window.
///
/// Uses the two-context harness from Feature 026 Phase E2a
/// (`TopologyBRelaySystemTest`) which boots:
///
/// - Primary (`MarketApplication`, profile `topology-b-primary`,
///   `admin.broadcast.mode=PRIMARY`) — hosts the
///   `CommandLogSystemConfigService` bean.
/// - Relay (`MarketDataRelayApplication`, profile `topology-b-relay`,
///   `admin.broadcast.mode=TAILER`) — runs the
///   `ConfigBroadcastTailer` daemon applying inbound records to its
///   local overlay.
///
/// Both contexts share the Chronicle Queue directory at
/// `market.admin.broadcast.log-path`.
@Tag("system")
class SystemConfigServiceB2ITest extends TopologyBRelaySystemTest {

    private static final long PROPAGATION_TIMEOUT_MS = 5_000L;

    @Test
    @DisplayName("primary set propagates to relay overlay within window")
    void primarySetPropagatesToRelayOverlayWithinWindow() throws Exception {
        SystemConfigService primary = primaryContext()
                .getBean(SystemConfigService.class);
        SystemConfigService relay = relayContext()
                .getBean(SystemConfigService.class);

        long baseline = primary.get(RiskKeys.MAX_ORDER_NOTIONAL);
        long target = baseline + 5_000_000L;

        Principal admin = new Principal(
                "rest-admin", Set.of("VENUE_OPERATOR"), "test:primary");
        primary.set(RiskKeys.MAX_ORDER_NOTIONAL, target, admin,
                "Phase 2 propagation test").get();

        // Primary already sees the new value (local apply).
        assertThat(primary.get(RiskKeys.MAX_ORDER_NOTIONAL)).isEqualTo(target);

        // Relay picks it up via the tailer within the propagation window.
        long deadlineNanos = System.nanoTime()
                + PROPAGATION_TIMEOUT_MS * 1_000_000L;
        while (System.nanoTime() < deadlineNanos) {
            if (relay.get(RiskKeys.MAX_ORDER_NOTIONAL) == target) {
                return;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
        }
        assertThat(relay.get(RiskKeys.MAX_ORDER_NOTIONAL))
                .as("relay-side overlay should reflect primary.set() within "
                        + PROPAGATION_TIMEOUT_MS + "ms")
                .isEqualTo(target);
    }

    @Test
    @DisplayName("primary reset propagates to relay overlay")
    void primaryResetPropagatesToRelayOverlay() throws Exception {
        SystemConfigService primary = primaryContext()
                .getBean(SystemConfigService.class);
        SystemConfigService relay = relayContext()
                .getBean(SystemConfigService.class);

        Principal admin = new Principal(
                "rest-admin", Set.of("VENUE_OPERATOR"), "test:primary");
        long defaultValue = RiskKeys.MAX_DAILY_QTY.defaultValue();
        long raised = defaultValue + 10L;

        primary.set(RiskKeys.MAX_DAILY_QTY, raised, admin, "raise").get();
        awaitRelayValue(relay, raised);

        primary.reset(RiskKeys.MAX_DAILY_QTY, admin, "revert").get();
        awaitRelayValue(relay, defaultValue);
    }

    private void awaitRelayValue(final SystemConfigService relay, final long expected) {
        long deadlineNanos = System.nanoTime()
                + PROPAGATION_TIMEOUT_MS * 1_000_000L;
        while (System.nanoTime() < deadlineNanos) {
            if (relay.get(RiskKeys.MAX_DAILY_QTY) == expected) {
                return;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
        }
        assertThat(relay.get(RiskKeys.MAX_DAILY_QTY))
                .as("relay did not see expected value within "
                        + PROPAGATION_TIMEOUT_MS + "ms")
                .isEqualTo(expected);
    }
}
