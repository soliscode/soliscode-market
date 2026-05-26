package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.session.RiskConfig;
import com.soliscode.market.session.RiskConfigReloader;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for the operator admin API (Feature 021, Phase 7.1 of the
/// system test coverage plan).
///
/// Drives the session-layer participant-suspension enforcement
/// (`PreTradeValidator` step A-1) by mutating
/// `ParticipantSuspensionRegistry` directly. The registry is the
/// production target of `SessionAdminCommandHandler.handleSuspendParticipant`
/// (covered at the unit level by
/// `SessionAdminCommandHandlerSuspendParticipantTest`); writing to it from
/// the test is the same end-state as a successful admin command, isolated from
/// the broken/missing pieces of the REST → router → session-handler chain. This
/// mirrors the pattern used by `TradingStateSystemTest` for trading-state
/// transitions.
///
/// Phase A.1 of `docs/implementation-gap-plan.md` fixed the
/// production bug where `MarketAcceptor.fromApp` was passing the
/// acceptor's own CompID (`"MARKET"`) to `PreTradeValidator`
/// instead of the connecting client's. The validator now keys off the
/// client's CompID (`"CLIENT1"`) so a `SUSPEND_PARTICIPANT`
/// call only blocks the targeted participant.
///
/// The remaining Phase 7.1 system tests
/// (`admin_haltInstrument_blocksFurtherOrders`,
/// `admin_resumeInstrument_restoresOrderEntry`,
/// `admin_unauthorizedCaller_rejected`,
/// `admin_runtimeConfigReload_appliesNewLimits`) are deferred — see the
/// Phase 7.1 deferral note in `progress.md`.
class AdminApiSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /// The participant CompID actually used by `orderEntryClient` on the
    /// wire. Phase A.1 fixed `MarketAcceptor.fromApp` so this value (the
    /// connecting client's CompID) is what reaches `PreTradeValidator`'s
    /// participant-suspension check, instead of the acceptor's own
    /// `"MARKET"` CompID that was previously propagated.
    private static final String CLIENT_COMP_ID = "CLIENT1";

    /// Firm id used by the `topology-a.yml` CLIENT1 session. In Feature 031
    /// Phase 3b suspension is firm-scoped via `MembershipService.suspendFirm`
    /// rather than CompID-keyed, so the test suspends firm 1 to gate the
    /// CLIENT1 session.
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
    void suspendParticipant_blocksFurtherOrders() throws Exception {
        /// Submit a resting buy before suspension so we have something to cancel.
        String restingId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        Message restAck = orderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(getCharField(restAck, 150))
                .as("ExecType (tag 150) before suspension")
                .isEqualTo('0');

        // Suspend CLIENT1 via the registry — same end-state as a successful
        // SUSPEND_PARTICIPANT admin command (see SessionAdminCommandHandler).
        membershipService.suspendFirm(FIRM_ID, Principal.SYSTEM, "test").get(5, java.util.concurrent.TimeUnit.SECONDS);

        /// A new order is rejected at PreTradeValidator step A-1.
        String rejectedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("89").build());
        Message rejected = orderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType (tag 150) for NEW order while participant suspended")
                .isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("Tag 58 (Text) for participant-suspension rejection")
                .containsIgnoringCase("suspend");

        /// Cancel of the resting order is still permitted (PreTradeValidator
        /// step A-1 only blocks NEW; cancels bypass the suspension check).
        String cancelId = uniqueId();
        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build());
        Message cancelResponse = orderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(getCharField(cancelResponse, 150))
                .as("ExecType (tag 150) for cancel while suspended")
                .isEqualTo('4');
    }

    /// AC-AD-10 (session-layer end-to-end): unsuspending a participant
    /// restores order entry; orders submitted after the unsuspend are
    /// acknowledged normally.
    @Test
    void unsuspendParticipant_restoresOrderEntry() throws Exception {
        membershipService.suspendFirm(FIRM_ID, Principal.SYSTEM, "test").get(5, java.util.concurrent.TimeUnit.SECONDS);

        /// While suspended: rejected.
        String suspendedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(suspendedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build());
        Message rejected = orderEntryClient.awaitExecReport(suspendedId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType (tag 150) while suspended")
                .isEqualTo('8');

        // Unsuspend.
        membershipService.resumeFirm(FIRM_ID, Principal.SYSTEM, "test").get(5, java.util.concurrent.TimeUnit.SECONDS);

        // Now accepted.
        String acceptedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build());
        Message ack = orderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(getCharField(ack, 150))
                .as("ExecType (tag 150) after unsuspend")
                .isEqualTo('0');
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char getCharField(final Message msg, final int tag) {
        try {
            return msg.getChar(tag);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Field " + tag + " not found in " + msg, e);
        }
    }

    private static String stringField(final Message msg, final int tag) {
        try {
            return msg.getString(tag);
        } catch (quickfix.FieldNotFound e) {
            return "";
        }
    }

    /// Runtime config reload (approach A — see remaining-work.md). Uses the
    /// existing `suspendParticipant` pattern: the test bypasses the
    /// deferred REST→sequencer→router chain and drives the production
    /// end-state (`RiskConfigReloader`) directly. Verifies that an order
    /// that passes under the startup limit is rejected after a reload tightens
    /// `maxOrderNotional` below the order's notional value.
    @Test
    void admin_runtimeConfigReload_appliesNewLimits() {
        /// Snapshot the startup config so we can restore it exactly at the
        /// end — LimitResolver is a singleton shared with sibling tests.
        RiskConfig original = riskConfig;
        try {
            /// Order at price 99 (tick-scaled to 990000) × qty 100 = notional
            /// 99,000,000 in fixed-point units. The startup max-order-notional
            /// is 10,000,000,000,000 (per topology-a.yml), so this passes.
            String preReloadId = uniqueId();
            orderEntryClient.send(NewOrderSingleBuilder.create()
                    .clOrdId(preReloadId).symbol("AAPL").side('1').orderType('2')
                    .quantity("100").price("99").build());
            Message preAck = orderEntryClient.awaitExecReport(preReloadId, TIMEOUT);
            assertThat(preAck).isNotNull();
            assertThat(stringField(preAck, 39))
                    .as("pre-reload order should be accepted (OrdStatus=0 New)")
                    .isEqualTo("0");

            // Cancel so it doesn't linger on the book and disturb other tests.
            orderEntryClient.send(OrderCancelRequestBuilder.create()
                    .clOrdId(uniqueId()).origClOrdId(preReloadId).symbol("AAPL")
                    .side('1').build());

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
            orderEntryClient.send(NewOrderSingleBuilder.create()
                    .clOrdId(postReloadId).symbol("AAPL").side('1').orderType('2')
                    .quantity("100").price("99").build());
            Message postReport = orderEntryClient.awaitExecReport(postReloadId, TIMEOUT);
            assertThat(postReport).isNotNull();
            assertThat(stringField(postReport, 39))
                    .as("post-reload order should be rejected (OrdStatus=8) under "
                            + "tighter max-order-notional limit")
                    .isEqualTo("8");
            assertThat(stringField(postReport, 58))
                    .as("rejection Text should reference the notional limit")
                    .contains("notional");
        } finally {
            // Restore the exact original config so sibling tests are unaffected.
            riskConfigReloader.reload(original);
        }
    }
}
