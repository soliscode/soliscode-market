/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.session.RiskConfig;
import com.soliscode.market.session.RiskConfigReloader;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for the operator admin API (Feature 021, Phase 7.1 of the
/// system test coverage plan).
///
/// Drives the session-layer participant-suspension enforcement
/// (`PreTradeValidator` step A-1) by mutating
/// `ParticipantSuspensionRegistry` directly. The registry is the
/// production target of `SessionAdminCommandHandler.handleSuspendParticipant`;
/// writing to it from the test is the same end-state as a successful admin
/// command, isolated from the broken/missing pieces of the REST → router →
/// session-handler chain.
///
/// T-0131 wave-5 migration — Artio-native order entry; firm-scoped
/// suspension via `MembershipService.suspendFirm(FIRM_ID=1)` continues
/// to gate the `ARTIOCLIENT1` session (same firm).
class AdminApiSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// Firm id used by the `topology-a.yml` Firm Alpha (ARTIOCLIENT1's firm).
    /// In Feature 031 Phase 3b suspension is firm-scoped via
    /// `MembershipService.suspendFirm` rather than CompID-keyed.
    private static final int FIRM_ID = 1;

    @Autowired
    private MembershipService membershipService;

    @Autowired
    private RiskConfigReloader riskConfigReloader;

    @Autowired
    private RiskConfig riskConfig;

    @AfterEach
    void unsuspendCleanup() throws Exception {
        membershipService.resumeFirm(FIRM_ID, Principal.SYSTEM, "test cleanup")
                .get(5, java.util.concurrent.TimeUnit.SECONDS);
    }

    /// AC-AD-09 (session-layer end-to-end): once a participant is suspended,
    /// subsequent NewOrderSingle messages from that participant are rejected
    /// by `PreTradeValidator` with the participant-suspension Text.
    /// Cancels of resting orders are still permitted (Rule PT-A1: cancel
    /// bypass of participant suspension).
    @Test
    @DisplayName("suspend participant blocks further orders")
    void suspendParticipantBlocksFurtherOrders() throws Exception {
        /// Submit a resting buy before suspension so we have something to cancel.
        String restingId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build(), restingId);
        FixView restAck = artioOrderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(restAck.getChar(FixTags.EXEC_TYPE))
                .as("ExecType (tag 150) before suspension")
                .isEqualTo('0');

        // Suspend firm 1 (ARTIOCLIENT1's firm) via the registry — same end-state
        // as a successful SUSPEND_PARTICIPANT admin command.
        membershipService.suspendFirm(FIRM_ID, Principal.SYSTEM, "test")
                .get(5, java.util.concurrent.TimeUnit.SECONDS);

        /// A new order is rejected at PreTradeValidator step A-1.
        String rejectedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("89").build(), rejectedId);
        FixView rejected = artioOrderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(rejected.getChar(FixTags.EXEC_TYPE))
                .as("ExecType (tag 150) for NEW order while participant suspended")
                .isEqualTo('8');
        assertThat(rejected.isSetField(FixTags.TEXT) ? rejected.getString(FixTags.TEXT) : "")
                .as("Tag 58 (Text) for participant-suspension rejection")
                .containsIgnoringCase("suspend");

        /// Cancel of the resting order is still permitted.
        String cancelId = uniqueId();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build(), cancelId);
        FixView cancelResponse = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(cancelResponse.getChar(FixTags.EXEC_TYPE))
                .as("ExecType (tag 150) for cancel while suspended")
                .isEqualTo('4');
    }

    /// AC-AD-10 (session-layer end-to-end): unsuspending a participant
    /// restores order entry.
    @Test
    @DisplayName("unsuspend participant restores order entry")
    void unsuspendParticipantRestoresOrderEntry() throws Exception {
        membershipService.suspendFirm(FIRM_ID, Principal.SYSTEM, "test")
                .get(5, java.util.concurrent.TimeUnit.SECONDS);

        /// While suspended: rejected.
        String suspendedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(suspendedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build(), suspendedId);
        FixView rejected = artioOrderEntryClient.awaitExecReport(suspendedId, TIMEOUT);
        assertThat(rejected.getChar(FixTags.EXEC_TYPE))
                .as("ExecType (tag 150) while suspended")
                .isEqualTo('8');

        // Unsuspend.
        membershipService.resumeFirm(FIRM_ID, Principal.SYSTEM, "test")
                .get(5, java.util.concurrent.TimeUnit.SECONDS);

        // Now accepted.
        String acceptedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build(), acceptedId);
        FixView ack = artioOrderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(ack.getChar(FixTags.EXEC_TYPE))
                .as("ExecType (tag 150) after unsuspend")
                .isEqualTo('0');
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static String stringField(final FixView view, final int tag) {
        return view.isSetField(tag) ? view.getString(tag) : "";
    }

    /// Runtime config reload (approach A — see remaining-work.md). Uses the
    /// existing `suspendParticipant` pattern: the test bypasses the
    /// deferred REST→sequencer→router chain and drives the production
    /// end-state (`RiskConfigReloader`) directly.
    @Test
    @DisplayName("admin runtime config reload applies new limits")
    void adminRuntimeConfigReloadAppliesNewLimits() {
        /// Snapshot the startup config so we can restore it exactly at the
        /// end — LimitResolver is a singleton shared with sibling tests.
        RiskConfig original = riskConfig;
        try {
            /// Order at price 99 × qty 100 = notional 99,000,000 (currency x 10^4).
            /// The startup max-order-notional is 10 trillion, so this passes.
            String preReloadId = uniqueId();
            artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(preReloadId).symbol("AAPL").side('1').orderType('2')
                    .quantity("100").price("99").build(), preReloadId);
            FixView preAck = artioOrderEntryClient.awaitExecReport(preReloadId, TIMEOUT);
            assertThat(preAck).isNotNull();
            assertThat(stringField(preAck, FixTags.ORD_STATUS))
                    .as("pre-reload order should be accepted (OrdStatus=0 New)")
                    .isEqualTo("0");

            // Cancel so it doesn't linger on the book and disturb other tests.
            artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                    .clOrdId(uniqueId()).origClOrdId(preReloadId).symbol("AAPL")
                    .side('1').build(), uniqueId());

            /// Reload with a much tighter max-order-notional that the same
            /// order would breach. 1,000,000 < 99,000,000.
            RiskConfig tighter = new RiskConfig(
                    original.maxNetLongPosition(),
                    original.maxNetShortPosition(),
                    original.maxGrossPosition(),
                    original.maxDailyQty(),
                    original.maxDailyNotional(),
                    original.maxOpenExposure(),
                    original.maxFirmOpenExposure(),
                    1_000_000L);
            riskConfigReloader.reload(tighter);

            String postReloadId = uniqueId();
            artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(postReloadId).symbol("AAPL").side('1').orderType('2')
                    .quantity("100").price("99").build(), postReloadId);
            FixView postReport = artioOrderEntryClient.awaitExecReport(postReloadId, TIMEOUT);
            assertThat(postReport).isNotNull();
            assertThat(stringField(postReport, FixTags.ORD_STATUS))
                    .as("post-reload order should be rejected (OrdStatus=8) under "
                            + "tighter max-order-notional limit")
                    .isEqualTo("8");
            assertThat(stringField(postReport, FixTags.TEXT))
                    .as("rejection Text should reference the notional limit")
                    .contains("notional");
        } finally {
            // Restore the exact original config so sibling tests are unaffected.
            riskConfigReloader.reload(original);
        }
    }
}
