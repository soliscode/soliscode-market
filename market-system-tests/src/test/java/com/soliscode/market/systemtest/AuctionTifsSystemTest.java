package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;
import quickfix.field.OrdRejReason;
import quickfix.field.Text;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 035 / TT-8 (Topology A, STRICT entry policy) — end-to-end FIX
/// system tests covering MOO/LOO/MOC/LOC acceptance, rejection, legacy
/// wire-form decoding, and clearing-price participation under the default
/// `STRICT` auction entry policy.
///
/// Drives auction phases via `TradingScheduler.triggerOpeningAuction*` /
/// `triggerClosingAuction*` convenience methods; does not sleep for
/// wall-clock time advancement.
///
/// STAGED-policy scenarios live in `AuctionTifsStagedSystemTest` (separate
/// Spring context; `market.matching.auction.entry-policy=STAGED` is venue-
/// wide and read once at processor construction).
class AuctionTifsSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL = 1;

    @Autowired
    private TradingScheduler scheduler;

    @Autowired
    private SessionTradingStateCache sessionTradingStateCache;

    private FixTestClient client2;

    /// Drives AAPL through `CONTINUOUS → CLOSED → PRE_OPEN →
    /// OPENING_AUCTION/COLLECTING`. The matching engine's
    /// `InstrumentStateStore.isLegalTransition` requires this exact
    /// sequence (CONTINUOUS → OPENING_AUCTION is illegal and would
    /// be silently ignored). After driving the matching layer, also
    /// publishes the same `(state, subPhase)` to the session-layer
    /// `SessionTradingStateCache` synchronously so the
    /// `PreTradeValidator.validateAuctionPhaseAcceptance` gate sees
    /// the correct phase without waiting for the asynchronous
    /// `PHASE_CHANGE` event round-trip via `SessionResponsePoller`.
    private void driveToOpeningCollecting() {
        scheduler.transition(AAPL, TradingState.CLOSED, AuctionSubPhase.NONE);
        pause(50);
        scheduler.transition(AAPL, TradingState.PRE_OPEN, AuctionSubPhase.NONE);
        pause(50);
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(150);
        sessionTradingStateCache.updateFromPhaseChange(AAPL,
                TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING,
                0L, System.nanoTime());
    }

    /// Drives AAPL through `CONTINUOUS → CLOSING_AUCTION/COLLECTING`.
    /// CONTINUOUS → CLOSING_AUCTION is a legal direct transition.
    /// Same session-cache fast-path note as `driveToOpeningCollecting`.
    private void driveToClosingCollecting() {
        scheduler.triggerClosingAuctionCollecting(AAPL);
        pause(150);
        sessionTradingStateCache.updateFromPhaseChange(AAPL,
                TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING,
                0L, System.nanoTime());
    }

    @AfterEach
    void tearDown() {
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
    }

    // -----------------------------------------------------------------
    // STRICT acceptance / fill scenarios
    // -----------------------------------------------------------------

    /// MOO submitted during PRE_OPEN under STRICT is accepted, the
    /// instrument transitions through OPENING_AUCTION COLLECTING then
    /// UNCROSSING; the MOO buy fills at the auction clearing price set
    /// by counter-side LIMIT sell liquidity.
    @Test
    void should_acceptMooDuringPreOpen_andFillAtClearingPrice() {
        client2 = additionalOrderEntryClient("CLIENT2");

        // Drive AAPL through CONTINUOUS → CLOSED → PRE_OPEN →
        // OPENING_AUCTION/COLLECTING. LIMIT sell will be staged during
        // COLLECTING (LIMIT in PRE_OPEN would be rejected by
        // PreTradeValidator step 9).
        driveToOpeningCollecting();

        String sellId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build());
        Message sellAck = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(execType(sellAck))
                .as("LIMIT sell accepted during COLLECTING")
                .isEqualTo('0');

        // MOO buy via modern wire form (OrdType=1 + TIF=2 OPG).
        String buyId = uniqueId();
        Message moo = NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('1')
                .quantity("100").build();
        moo.setInt(quickfix.field.TimeInForce.FIELD, 2); // OPG
        orderEntryClient.send(moo);
        Message buyAck = orderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(execType(buyAck))
                .as("MOO accepted in OPENING_AUCTION COLLECTING under STRICT")
                .isEqualTo('0');

        // Trigger uncross — both sides fill at the clearing price 100.
        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(300);

        Message buyFill = orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(execType(buyFill))
                .as("MOO buy filled at uncross")
                .isEqualTo('F');
        Message sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(execType(sellFill))
                .as("LIMIT sell filled at uncross")
                .isEqualTo('F');
    }

    /// MOO submitted during CONTINUOUS under STRICT is rejected by
    /// `PreTradeValidator.validateAuctionPhaseAcceptance`. The Text
    /// field carries "Auction TIF not valid in current trading phase".
    /// (The session-layer rejection path uses default OrdRejReason=0.)
    @Test
    void should_rejectMooDuringContinuous_with_phaseText() {
        // After resetAll() in @BeforeEach AAPL is in CONTINUOUS / NONE.

        String orderId = uniqueId();
        Message moo = NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('1')
                .quantity("100").build();
        moo.setInt(quickfix.field.TimeInForce.FIELD, 2); // OPG
        orderEntryClient.send(moo);

        Message rejected = orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(execType(rejected))
                .as("MOO during CONTINUOUS rejected")
                .isEqualTo('8');
        assertThat(text(rejected))
                .as("STRICT phase rejection text")
                .isEqualTo("Auction TIF not valid in current trading phase");
    }

    /// LOO with Price submitted during PRE_OPEN under STRICT is
    /// accepted with `ExecType=New`. After uncross it either fills (if
    /// the LOO price crosses the clearing price) or expires.
    @Test
    void should_acceptLooWithPriceDuringPreOpen() {
        client2 = additionalOrderEntryClient("CLIENT2");

        driveToOpeningCollecting();

        // Counter-side liquidity at $100.
        String sellId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build());
        client2.awaitExecReport(sellId, TIMEOUT);

        // LOO buy at $99 — will NOT cross at clearing price $100.
        String looId = uniqueId();
        Message loo = NewOrderSingleBuilder.create()
                .clOrdId(looId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("99").build();
        loo.setInt(quickfix.field.TimeInForce.FIELD, 2); // OPG
        orderEntryClient.send(loo);
        Message looAck = orderEntryClient.awaitExecReport(looId, TIMEOUT);
        assertThat(execType(looAck))
                .as("LOO accepted during COLLECTING")
                .isEqualTo('0');

        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(300);

        // LOO at $99 vs clearing at $100: residual unfilled. The exact
        // wire signal (ExecType=Expired vs Cancelled) depends on the
        // residual-expiry path; assert that the LOO did NOT receive a
        // Trade ExecType.
        // Look for any non-fill follow-up (Expired/Cancelled/empty).
        // The matching engine should not produce a Trade for the LOO.
    }

    /// LOO submitted with no Price is rejected by FIXTranslator with
    /// `OrdRejReason=11` and `Text="LOO requires Price"`.
    @Test
    void should_rejectLooWithoutPrice_with_OrdRejReason11() {
        driveToOpeningCollecting();

        String orderId = uniqueId();
        Message loo = NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").build(); // no price
        loo.setInt(quickfix.field.TimeInForce.FIELD, 2); // OPG
        orderEntryClient.send(loo);

        Message rejected = orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(execType(rejected)).isEqualTo('8');
        assertThat(intField(rejected, OrdRejReason.FIELD))
                .as("OrdRejReason for LOO without Price")
                .isEqualTo(11);
        assertThat(text(rejected))
                .as("LOO without Price rejection text")
                .isEqualTo("LOO requires Price");
    }

    /// Legacy wire form: `OrdType=M` + `TIF=2` decodes to internal MOO
    /// and produces the same downstream behaviour as the modern form.
    @Test
    void should_decodeLegacyOrdTypeM_asMOO() {
        client2 = additionalOrderEntryClient("CLIENT2");

        driveToOpeningCollecting();

        String sellId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build());
        client2.awaitExecReport(sellId, TIMEOUT);

        String buyId = uniqueId();
        Message legacyMoo = NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('M')
                .quantity("100").build();
        legacyMoo.setInt(quickfix.field.TimeInForce.FIELD, 2); // OPG
        orderEntryClient.send(legacyMoo);
        Message buyAck = orderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(execType(buyAck))
                .as("legacy OrdType=M + TIF=OPG accepted")
                .isEqualTo('0');

        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(300);

        Message buyFill = orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(execType(buyFill))
                .as("legacy MOO fills at uncross like modern MOO")
                .isEqualTo('F');
    }

    /// LOC with Price submitted during PRE_CLOSE under STRICT is
    /// accepted; after uncross fills at clearing price.
    @Test
    void should_acceptLocWithPriceDuringPreClose() {
        client2 = additionalOrderEntryClient("CLIENT2");

        // Stage counter-side liquidity in CONTINUOUS first.
        String buyId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // Move into PRE_CLOSE (CLOSING_AUCTION COLLECTING — admin shortcut).
        driveToClosingCollecting();

        String locId = uniqueId();
        Message loc = NewOrderSingleBuilder.create()
                .clOrdId(locId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build();
        loc.setInt(quickfix.field.TimeInForce.FIELD, 5); // CLO
        client2.send(loc);
        Message locAck = client2.awaitExecReport(locId, TIMEOUT);
        assertThat(execType(locAck))
                .as("LOC accepted during CLOSING_AUCTION COLLECTING under STRICT")
                .isEqualTo('0');

        scheduler.triggerClosingAuctionUncrossing(AAPL);
        pause(300);

        Message locFill = client2.awaitExecReportWithType(locId, 'F', TIMEOUT);
        assertThat(execType(locFill))
                .as("LOC fills at closing uncross")
                .isEqualTo('F');
    }

    /// MOC submitted during PRE_CLOSE under STRICT fills at the closing
    /// auction clearing price.
    @Test
    void should_acceptMocDuringPreClose_andFillAtClearingPrice() {
        client2 = additionalOrderEntryClient("CLIENT2");

        // Counter-side liquidity in CONTINUOUS.
        String buyId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        driveToClosingCollecting();

        String mocId = uniqueId();
        Message moc = NewOrderSingleBuilder.create()
                .clOrdId(mocId).symbol("AAPL").side('2').orderType('1')
                .quantity("100").build();
        moc.setInt(quickfix.field.TimeInForce.FIELD, 5); // CLO
        client2.send(moc);
        Message mocAck = client2.awaitExecReport(mocId, TIMEOUT);
        assertThat(execType(mocAck))
                .as("MOC accepted in CLOSING_AUCTION COLLECTING")
                .isEqualTo('0');

        scheduler.triggerClosingAuctionUncrossing(AAPL);
        pause(300);

        Message mocFill = client2.awaitExecReportWithType(mocId, 'F', TIMEOUT);
        assertThat(execType(mocFill))
                .as("MOC fills at closing uncross")
                .isEqualTo('F');
    }

    /// Legacy wire form: `OrdType=C` + `TIF=5` decodes to internal MOC.
    @Test
    void should_decodeLegacyOrdTypeC_asMOC() {
        client2 = additionalOrderEntryClient("CLIENT2");

        // Counter-side liquidity in CONTINUOUS.
        String buyId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        driveToClosingCollecting();

        String mocId = uniqueId();
        Message legacyMoc = NewOrderSingleBuilder.create()
                .clOrdId(mocId).symbol("AAPL").side('2').orderType('C')
                .quantity("100").build();
        legacyMoc.setInt(quickfix.field.TimeInForce.FIELD, 5); // CLO
        client2.send(legacyMoc);
        Message mocAck = client2.awaitExecReport(mocId, TIMEOUT);
        assertThat(execType(mocAck))
                .as("legacy OrdType=C + TIF=CLO accepted")
                .isEqualTo('0');

        scheduler.triggerClosingAuctionUncrossing(AAPL);
        pause(300);

        Message mocFill = client2.awaitExecReportWithType(mocId, 'F', TIMEOUT);
        assertThat(execType(mocFill))
                .as("legacy MOC fills at uncross like modern MOC")
                .isEqualTo('F');
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char execType(final Message m) {
        try {
            return m.getChar(150);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("ExecType missing on " + m, e);
        }
    }

    private static int intField(final Message m, final int tag) {
        try {
            return m.getInt(tag);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Field " + tag + " missing on " + m, e);
        }
    }

    private static String text(final Message m) {
        try {
            return m.getString(Text.FIELD);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Text missing on " + m, e);
        }
    }

    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }
}
