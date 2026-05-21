package com.soliscode.market.rfq;

import org.agrona.concurrent.AtomicBuffer;
import org.jctools.queues.MessagePassingQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Emits trade reports on RFQ execution to the market-data fill queue and
/// the session layer's last-trade-price cache.
///
/// On TRADE_EXECUTED:
///
///   - Claims a pre-allocated `FillEvent` from the pool and populates
///       it with instrumentId, price, quantity, and source=RFQ (source value 1).
///   - Calls `fillEventQueue.offer(fillEvent)`. If the queue is full,
///       the `FillEvent` is returned to the pool and `fillsDropped`
///       is incremented (drop-on-full semantics).
///
///
/// If `fillEventQueue` is `null` (field groups disabled), steps 1
/// and 2 are skipped entirely.
///
/// Thread safety: NOT thread-safe. Single-threaded access from the RFQ consumer thread.
public class RfqTradeReporter {

    private static final Logger log = LoggerFactory.getLogger(RfqTradeReporter.class);
    private static final int FILLS_DROPPED_OFFSET = 0;

    /// Queue is null when market-data fill broadcast is disabled.
    private final @Nullable MessagePassingQueue<MutableFillEvent> fillEventQueue;
    private final MutableFillEvent[] fillEventPool;
    private int fillEventPoolTop;
    private final AtomicBuffer fillsDroppedCounter;

    /// Creates a reporter with the given fill event queue and pool.
    ///
    /// @param fillEventQueueArg outbound fill queue, or `null` if disabled
    /// @param fillEventPoolArg pre-allocated fill event pool
    /// @param fillsDroppedCounterArg counter for dropped fills
    public RfqTradeReporter(
            final @Nullable MessagePassingQueue<MutableFillEvent> fillEventQueueArg,
            final MutableFillEvent[] fillEventPoolArg,
            final AtomicBuffer fillsDroppedCounterArg) {
        this.fillEventQueue = fillEventQueueArg;
        this.fillEventPool = fillEventPoolArg;
        this.fillEventPoolTop = fillEventPoolArg.length;
        this.fillsDroppedCounter = fillsDroppedCounterArg;
    }

    /// Reports a completed RFQ trade.
    ///
    /// @param instrumentId integer instrument identifier
    /// @param price execution price, fixed-point x 10,000
    /// @param quantity executed quantity
    public void reportTrade(final int instrumentId, final long price, final long quantity) {
        if (fillEventQueue != null) {
            if (fillEventPoolTop > 0) {
                MutableFillEvent event = fillEventPool[--fillEventPoolTop];
                event.set(instrumentId, price, quantity, 1 /* source=RFQ */);
                boolean offered = fillEventQueue.offer(event);
                if (!offered) {
                    fillEventPool[fillEventPoolTop++] = event;
                    fillsDroppedCounter.getAndAddLong(FILLS_DROPPED_OFFSET, 1L);
                    log.debug("RFQ fill event dropped for instrumentId={}", instrumentId);
                }
                // On successful offer, market-data consumer returns FillEvent to pool
            } else {
                fillsDroppedCounter.getAndAddLong(FILLS_DROPPED_OFFSET, 1L);
                log.warn("RFQ fill event pool exhausted for instrumentId={}", instrumentId);
            }
        }
    }

    /// Returns a fill event to the pool. Called by the market-data consumer after reading.
    ///
    /// @param event the fill event to return
    public void returnToPool(final MutableFillEvent event) {
        fillEventPool[fillEventPoolTop++] = event;
    }

    /// Mutable FillEvent value holder -- pre-allocated, reset between uses.
    public static final class MutableFillEvent {
        private int instrumentId;
        private long price;
        private long quantity;
        private int source; // 0=CLOB, 1=RFQ

        /// Creates an uninitialized fill event. Call `set` before use.
        public MutableFillEvent() {}

        /// Sets all fields for a trade fill.
        ///
        /// @param instrumentIdArg the instrument identifier
        /// @param priceArg execution price (fixed-point)
        /// @param quantityArg executed quantity
        /// @param sourceArg fill source (0=CLOB, 1=RFQ)
        public void set(final int instrumentIdArg, final long priceArg, final long quantityArg, final int sourceArg) {
            this.instrumentId = instrumentIdArg;
            this.price = priceArg;
            this.quantity = quantityArg;
            this.source = sourceArg;
        }

        /// Returns the instrument identifier.
        ///
        /// @return the instrument ID
        public int instrumentId() { return instrumentId; }

        /// Returns the execution price (fixed-point).
        ///
        /// @return the price
        public long price()       { return price; }

        /// Returns the executed quantity.
        ///
        /// @return the quantity
        public long quantity()    { return quantity; }

        /// Returns the fill source (0=CLOB, 1=RFQ).
        ///
        /// @return the source code
        public int source()       { return source; }
    }
}
