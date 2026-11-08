package com.soliscode.market.rfq;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.NoopTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.AnonymousStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.FirstResponseStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase 9 — exercises `RfqEngine`'s claim/release interaction with
/// `RfqProcessorPool`. The pre-existing `RfqProcessorPoolTest`
/// verifies the pool's claim/release/exhaustion contract in isolation; this
/// class exercises the pool through the engine to verify:
///
///
///   - Each `QuoteRequest` consumes exactly one slot from the pool.
///   - A processor is returned to the pool when the RFQ reaches a terminal
///       state (EXECUTED via HIT_LIFT, CANCELLED via QuoteCancel, etc.).
///   - Released processors can be re-claimed by subsequent QuoteRequests
///       (the engine re-uses them safely after `reset()`).
///   - Distinct concurrent RFQs receive distinct `RfqProcessor`
///       instances — the pool never hands out the same instance twice without
///       a release in between.
@Tag("unit")
class RfqProcessorPoolDispatchTest {

    private static final int REQUESTER_SESSION = 1;
    private static final int DEALER_SESSION    = 2;
    private static final int INSTRUMENT        = 100;
    private static final int POOL_SIZE         = 3;

    private CapturingRfqEventPublisher publisher;
    private RfqProcessorPool pool;
    private RfqRegistry observableRegistry;
    private RfqEngine engine;

    @BeforeEach
    void setUp() {
        publisher = new CapturingRfqEventPublisher();
        pool = new RfqProcessorPool(POOL_SIZE, /* maxDealers */ 4,
                new QuoteTypeEnforcer(false, /* default Tradeable */ 1));
        observableRegistry = new RfqRegistry(8);
        engine = new RfqEngine(
                new RecordingPool(pool, observableRegistry),
                new RfqCommandConsumer(new org.jctools.queues.MpscArrayQueue<>(16)),
                publisher,
                new FirstResponseStrategy(60),
                new BestPriceStrategy(),
                new AnonymousStrategy(),
                new DealerRouter(
                        Map.of(INSTRUMENT, new int[] { DEALER_SESSION }),
                        new int[] { DEALER_SESSION }),
                RfqTradeReporter.none(),
                /* leaseHolder */ null,
                new RfqTimerCommandPublisher(new NoopTransport()),
                new QuoteTypeEnforcer(false, 1),
                POOL_SIZE,
                false,
                false,
                false,
                0, 0, 0, 0, 60L);
    }

    /// A wrapper pool that records every claimed processor in `.handedOut`
    /// so the test can verify uniqueness across concurrent (in-flight) RFQs.
    /// Released processors are removed from the set.
    private static final class RecordingPool extends RfqProcessorPool {
        final Set<RfqProcessor> handedOut = new HashSet<>();
        private final RfqProcessorPool delegate;
        private final RfqRegistry registry;

        RecordingPool(final RfqProcessorPool delegateArg, final RfqRegistry registryArg) {
            super(/* maxConcurrentRfqs */ 1, /* maxDealers */ 1,
                    new QuoteTypeEnforcer(false, 1));
            this.delegate = delegateArg;
            this.registry = registryArg;
        }

        @Override
        public RfqProcessor claim() {
            RfqProcessor p = delegate.claim();
            if (p != null) {
                // Each claim must yield a processor not already in flight.
                if (!handedOut.add(p)) {
                    throw new AssertionError("Pool re-issued a processor that is "
                            + "still in flight: " + p);
                }
            }
            return p;
        }

        @Override
        public void release(final RfqProcessor processor) {
            handedOut.remove(processor);
            delegate.release(processor);
        }

        @Override
        public int available() { return delegate.available(); }
    }

    @Test
    @DisplayName("should consume one slot per open rfq and release on terminal")
    void shouldConsumeOneSlotPerOpenRfqAndReleaseOnTerminal() {
        engine.onCommand(TestRfqCommand.quoteRequest(
                1L, REQUESTER_SESSION, INSTRUMENT, /* BUY */ 0, 100L));
        assertThat(pool.available()).isEqualTo(POOL_SIZE - 1);

        // Drive RFQ 1 to EXECUTED.
        engine.onCommand(TestRfqCommand.quote(
                1L, DEALER_SESSION, 5001L, 10_0000L, 10_0500L, 100L, 1));
        engine.onCommand(TestRfqCommand.hitLift(1L, REQUESTER_SESSION, 5001L));
        assertThat(pool.available()).isEqualTo(POOL_SIZE);
    }

    @Test
    @DisplayName("should hand out distinct processors when multiple rfqs are in flight")
    void shouldHandOutDistinctProcessorsWhenMultipleRfqsAreInFlight() {
        // Cast through field reflection isn't needed — the recording pool wraps
        // the engine's view of the pool. Engine is constructed with the recording
        // pool; the assertion is performed by RecordingPool.claim().
        for (long rfqId = 1; rfqId <= POOL_SIZE; rfqId++) {
            engine.onCommand(TestRfqCommand.quoteRequest(
                    rfqId, REQUESTER_SESSION, INSTRUMENT, 0, 100L));
        }
        assertThat(pool.available()).isZero();

        // End one in the middle and re-issue: pool should have 1 free slot
        // and the next claim is allowed. (T-0301: the requester passes; a QuoteCancel is the dealer's.)
        engine.onCommand(TestRfqCommand.requesterPass(2L, REQUESTER_SESSION));
        assertThat(pool.available()).isEqualTo(1);

        engine.onCommand(TestRfqCommand.quoteRequest(
                42L, REQUESTER_SESSION, INSTRUMENT, 0, 100L));
        assertThat(pool.available()).isZero();
    }

    @Test
    @DisplayName("should release processor on cancel")
    void shouldReleaseProcessorOnCancel() {
        engine.onCommand(TestRfqCommand.quoteRequest(
                1L, REQUESTER_SESSION, INSTRUMENT, 0, 100L));
        // T-0301: the requester ends its RFQ by passing (a QuoteCancel is the dealer's).
        engine.onCommand(TestRfqCommand.requesterPass(1L, REQUESTER_SESSION));
        assertThat(pool.available()).isEqualTo(POOL_SIZE);
    }

    @Test
    @DisplayName("should reject further requests when pool fully saturated and none terminal")
    void shouldRejectFurtherRequestsWhenPoolFullySaturatedAndNoneTerminal() {
        for (long rfqId = 1; rfqId <= POOL_SIZE; rfqId++) {
            engine.onCommand(TestRfqCommand.quoteRequest(
                    rfqId, REQUESTER_SESSION, INSTRUMENT, 0, 100L));
        }
        publisher.events().clear();

        engine.onCommand(TestRfqCommand.quoteRequest(
                999L, REQUESTER_SESSION, INSTRUMENT, 0, 100L));

        assertThat(publisher.eventsByMethod("RequestRejected"))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.rfqId()).isEqualTo(999L);
                    assertThat(e.text()).isEqualTo("RFQ capacity exceeded");
                });
        // Pool stayed at 0 — no spurious slot was returned.
        assertThat(pool.available()).isZero();
    }
}
