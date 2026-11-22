/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.Set;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.test.TopologyBRelaySystemTest;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 031 Phase 3b integration test — proves that a firm mutation on
/// the Topology B primary (`CREATE_FIRM`, `SUSPEND_FIRM`, `RESUME_FIRM`)
/// propagates to the relay process via the admin broadcast Chronicle Queue
/// within the expected window.
///
/// Phase 3b.2 rewired the relay-side membership handling as a per-record
/// dispatcher (`MembershipBroadcastTailer`) that registers with the existing
/// `ConfigBroadcastTailer.extraHandlers` list. The relay runs a single
/// daemon thread draining one `AdminBroadcastChannel` poll, and dispatches
/// each record to both the config applier and the membership dispatcher.
@Tag("system")
class MembershipServiceB2ITest extends TopologyBRelaySystemTest {

    private static final long PROPAGATION_TIMEOUT_MS = 5_000L;

    @Test
    @DisplayName("create firm propagates to relay overlay")
    void createFirmPropagatesToRelayOverlay() throws Exception {
        MembershipService primary = primaryContext().getBean(MembershipService.class);
        MembershipService relay = relayContext().getBean(MembershipService.class);

        int firmId = 42;
        assertThat(primary.findFirm(firmId)).isEmpty();
        assertThat(relay.findFirm(firmId)).isEmpty();

        Principal admin = new Principal(
                "rest-admin", Set.of("VENUE_OPERATOR"), "test:primary");
        Firm created = primary.createFirm(
                new NewFirmRequest(firmId, "test-firm", true), admin,
                "Phase 3b.1 propagation test").get();
        assertThat(created.id()).isEqualTo(firmId);

        // Primary sees it immediately (local apply).
        assertThat(primary.findFirm(firmId)).isPresent();

        // Relay picks it up via the tailer.
        awaitFirmOnRelay(relay, firmId);
        assertThat(relay.findFirm(firmId).orElseThrow().smpEnabled())
                .as("relay sees the SMP flag from the primary-propagated record")
                .isTrue();
    }

    @Test
    @DisplayName("suspend firm and resume firm propagate to relay")
    void suspendFirmAndResumeFirmPropagateToRelay() throws Exception {
        MembershipService primary = primaryContext().getBean(MembershipService.class);
        MembershipService relay = relayContext().getBean(MembershipService.class);

        int firmId = 43;
        Principal operator = new Principal(
                "rest-admin", Set.of("VENUE_OPERATOR"), "test:primary");
        Principal riskAdmin = new Principal(
                "risk-admin", Set.of("RISK_ADMIN"), "test:primary");

        primary.createFirm(
                new NewFirmRequest(firmId, "suspendable", false), operator,
                "setup").get();
        awaitFirmOnRelay(relay, firmId);

        // Suspend on primary; wait for relay to reflect suspension.
        primary.suspendFirm(firmId, riskAdmin, "compliance action").get();
        awaitSuspensionState(relay, firmId, true);
        assertThat(primary.findFirm(firmId).orElseThrow().suspended()).isTrue();

        // Resume on primary; wait for relay.
        primary.resumeFirm(firmId, riskAdmin, "incident resolved").get();
        awaitSuspensionState(relay, firmId, false);
        assertThat(primary.findFirm(firmId).orElseThrow().suspended()).isFalse();
    }

    @Test
    @DisplayName("add session and remove session propagate to relay")
    void addSessionAndRemoveSessionPropagateToRelay() throws Exception {
        MembershipService primary = primaryContext().getBean(MembershipService.class);
        MembershipService relay = relayContext().getBean(MembershipService.class);

        int firmId = 44;
        String targetCompId = "P4CLIENT";
        Principal operator = new Principal(
                "rest-admin", Set.of("VENUE_OPERATOR"), "test:primary");

        primary.createFirm(
                new NewFirmRequest(firmId, "session-host", false), operator, "setup").get();
        awaitFirmOnRelay(relay, firmId);

        primary.addSession(new NewSessionRequest(
                targetCompId, "BMARKET", firmId, SessionType.ORDER_ENTRY,
                Set.of(), true),
                operator, "new client").get();
        awaitSessionOnRelay(relay, "BMARKET", targetCompId, false);
        assertThat(primary.findSession("BMARKET", targetCompId).orElseThrow().senderCompId())
                .isEqualTo("BMARKET");

        primary.removeSession("BMARKET", targetCompId, operator, "wind-down").get();
        awaitSessionOnRelay(relay, "BMARKET", targetCompId, true);
        assertThat(relay.findSession("BMARKET", targetCompId).orElseThrow().removed()).isTrue();
    }

    private static void awaitSessionOnRelay(final MembershipService relay,
                                            final String senderCompId, final String targetCompId,
                                            final boolean expectedRemoved) {
        long deadlineNanos = System.nanoTime() + PROPAGATION_TIMEOUT_MS * 1_000_000L;
        while (System.nanoTime() < deadlineNanos) {
            if (relay.findSession(senderCompId, targetCompId)
                    .map(Session::removed)
                    .orElse(!expectedRemoved) == expectedRemoved) {
                return;
            }
            LockSupport.parkNanos(2_000_000L);
        }
        assertThat(relay.findSession(senderCompId, targetCompId)
                .map(Session::removed).orElse(null))
                .as("relay did not see session=" + targetCompId
                        + " removed=" + expectedRemoved + " within "
                        + PROPAGATION_TIMEOUT_MS + "ms")
                .isEqualTo(expectedRemoved);
    }

    private static void awaitFirmOnRelay(final MembershipService relay, final int firmId) {
        long deadlineNanos = System.nanoTime() + PROPAGATION_TIMEOUT_MS * 1_000_000L;
        while (System.nanoTime() < deadlineNanos) {
            if (relay.findFirm(firmId).isPresent()) {
                return;
            }
            LockSupport.parkNanos(2_000_000L);
        }
        assertThat(relay.findFirm(firmId))
                .as("relay did not see createFirm(" + firmId + ") within "
                        + PROPAGATION_TIMEOUT_MS + "ms")
                .isPresent();
    }

    private static void awaitSuspensionState(final MembershipService relay, final int firmId,
                                             final boolean expected) {
        long deadlineNanos = System.nanoTime() + PROPAGATION_TIMEOUT_MS * 1_000_000L;
        while (System.nanoTime() < deadlineNanos) {
            if (relay.findFirm(firmId)
                    .map(Firm::suspended)
                    .orElse(!expected)
                    .equals(expected)) {
                return;
            }
            LockSupport.parkNanos(2_000_000L);
        }
        assertThat(relay.findFirm(firmId).map(Firm::suspended).orElse(null))
                .as("relay did not see suspension=" + expected + " for firmId="
                        + firmId + " within " + PROPAGATION_TIMEOUT_MS + "ms")
                .isEqualTo(expected);
    }
}
