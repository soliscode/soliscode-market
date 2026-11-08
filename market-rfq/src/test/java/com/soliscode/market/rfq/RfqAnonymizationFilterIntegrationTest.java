package com.soliscode.market.rfq;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AnonymizationStrategy;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturedEvent;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.NoopTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.AnonymousStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.FirstResponseStrategy;
import com.soliscode.market.rfq.strategy.FullDisclosureStrategy;
import com.soliscode.market.rfq.strategy.PostTradeDisclosureStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase 9 — drives a small one-dealer RFQ to `TRADE_EXECUTED` through the
/// `RfqEngine` under each `AnonymizationStrategy` and asserts whether
/// the dealer-side TradeExecuted event carries the real dealer sessionId or a
/// masked opaque identifier (lower 16 bits of `quoteId`).
///
/// Verifies the AC-RFQ-31 (ANONYMOUS) and AC-RFQ-32 (POST_TRADE) acceptance
/// criteria at the engine boundary, complementing the existing
/// `AnonymizationFilterTest` which exercises the strategies in isolation.
///
/// Note: the requester-side TradeExecuted is always sent to the real requester
/// sessionId — anonymization applies only to the dealer identity that the
/// requester sees and to the dealer-side notifications. The relevant invariant
/// checked here is that for ANONYMOUS the dealer-side notification is delivered
/// to a masked sessionId (not the real dealer's), so the dealer's identity
/// cannot be inferred from outbound routing.
@Tag("unit")
class RfqAnonymizationFilterIntegrationTest {

    private static final int REQUESTER_SESSION = 1;
    private static final int DEALER_SESSION    = 2;
    private static final int INSTRUMENT        = 100;
    private static final long RFQ_ID           = 7L;
    /// Chosen so that `(quoteId & 0xFFFF) != DEALER_SESSION`.
    private static final long QUOTE_ID         = 0xC0DEL;

    private CapturingRfqEventPublisher publisher;
    private RfqProcessorPool pool;
    private RfqEngine engine;

    private void buildEngine(final AnonymizationStrategy strategy) {
        publisher = new CapturingRfqEventPublisher();
        pool = new RfqProcessorPool(/* maxRfqs */ 4, /* maxDealers */ 8,
                new QuoteTypeEnforcer(false, /* default Tradeable */ 1));
        engine = new RfqEngine(
                pool,
                new RfqCommandConsumer(new org.jctools.queues.MpscArrayQueue<>(16)),
                publisher,
                new FirstResponseStrategy(60),
                new BestPriceStrategy(),
                strategy,
                new DealerRouter(
                        Map.of(INSTRUMENT, new int[] { DEALER_SESSION }),
                        new int[] { DEALER_SESSION }),
                RfqTradeReporter.none(),
                /* leaseHolder */ null,
                new RfqTimerCommandPublisher(new NoopTransport()),
                new QuoteTypeEnforcer(false, 1),
                4,
                false,
                false,
                false,
                /* quantityMatching = EXACT */ 0,
                /* executionMode = EXPLICIT */ 0,
                0,
                0,
                60L);
    }

    private void driveToExecuted() {
        engine.onCommand(TestRfqCommand.quoteRequest(
                RFQ_ID, REQUESTER_SESSION, INSTRUMENT, /* BUY */ 0, 100L));
        engine.onCommand(TestRfqCommand.quote(
                RFQ_ID, DEALER_SESSION, QUOTE_ID,
                10_0000L, 10_0500L, 100L, /* Tradeable */ 1));
        engine.onCommand(TestRfqCommand.hitLift(RFQ_ID, REQUESTER_SESSION, QUOTE_ID));
    }

    private List<CapturedEvent> tradeEvents() {
        return publisher.eventsByMethod("TradeExecuted");
    }

    /// ---------------------------------------------------------------------
    /// ANONYMOUS strategy
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should route dealer side trade executed to the dealer under anonymous strategy")
    void shouldRouteDealerSideTradeExecutedToTheDealerUnderAnonymousStrategy() {
        buildEngine(new AnonymousStrategy());
        driveToExecuted();

        List<CapturedEvent> trades = tradeEvents();
        assertThat(trades).hasSize(2);

        // T-0301 (#292): each fill goes to its owner whatever the strategy. Anonymization decides
        // which identities the other side is shown, never where a report is delivered; before, the
        // dealer's fill went to an id derived from the quote, which could be another participant's.
        assertThat(trades).anyMatch(e -> e.targetSessionId() == REQUESTER_SESSION);
        assertThat(trades).anyMatch(e -> e.targetSessionId() == DEALER_SESSION);
        int masked = (int) (QUOTE_ID & 0xFFFF);
        assertThat(trades).noneMatch(e -> e.targetSessionId() == masked);
    }

    /// ---------------------------------------------------------------------
    /// POST_TRADE strategy
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should reveal real dealer id at trade execution under post trade strategy")
    void shouldRevealRealDealerIdAtTradeExecutionUnderPostTradeStrategy() {
        buildEngine(new PostTradeDisclosureStrategy());
        driveToExecuted();

        List<CapturedEvent> trades = tradeEvents();
        assertThat(trades).hasSize(2);

        // Both events go to the real session IDs because POST_TRADE discloses at
        // TRADE_EXECUTION.
        assertThat(trades).anyMatch(e -> e.targetSessionId() == REQUESTER_SESSION);
        assertThat(trades).anyMatch(e -> e.targetSessionId() == DEALER_SESSION);
    }

    /// ---------------------------------------------------------------------
    /// FULL_DISCLOSURE strategy
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should route both sides to real sessions under full disclosure strategy")
    void shouldRouteBothSidesToRealSessionsUnderFullDisclosureStrategy() {
        buildEngine(new FullDisclosureStrategy());
        driveToExecuted();

        List<CapturedEvent> trades = tradeEvents();
        assertThat(trades).hasSize(2);
        assertThat(trades).anyMatch(e -> e.targetSessionId() == REQUESTER_SESSION);
        assertThat(trades).anyMatch(e -> e.targetSessionId() == DEALER_SESSION);
    }
}
