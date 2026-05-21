package com.soliscode.market.rfq;

import org.jctools.queues.MpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.RfqEvent;

/// Publishes `RfqEvent` messages to a shared outbound queue drained by
/// `RfqResponsePoller`.
///
/// Phase F of `docs/implementation-gap-plan.md` replaced the broken
/// per-session `Transport.send(null)` with a single
/// `MpscArrayQueue` that the poller thread drains and converts to FIX
/// messages. The MPSC queue is safe for the single RFQ engine producer thread;
/// the poller is the single consumer.
///
/// In Topology B/C, checks `isHeld()` before each write to prevent
/// stale primary from producing events.
///
/// Thread safety: called from the RFQ consumer thread only (producer side).
/// The poller thread is the single consumer.
public class RfqEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(RfqEventPublisher.class);

    private final MpscArrayQueue<RfqEvent> outboundQueue;
    private final LeaseManager leaseManager;

    /// Creates a publisher writing to the given outbound queue.
    ///
    /// @param outboundQueueArg MPSC queue drained by the response poller
    /// @param leaseManagerArg lease manager for primary/standby gating
    public RfqEventPublisher(
            final MpscArrayQueue<RfqEvent> outboundQueueArg,
            final LeaseManager leaseManagerArg) {
        this.outboundQueue = outboundQueueArg;
        this.leaseManager = leaseManagerArg;
    }

    /// Publishes a quote request broadcast to a dealer.
    ///
    /// @param targetSessionId target dealer session ID
    /// @param rfqId the RFQ identifier
    /// @param instrumentId the instrument identifier
    /// @param side the RFQ side wire value
    /// @param quantity requested quantity
    public void publishQuoteRequestBroadcast(final int targetSessionId, final long rfqId,
            final int instrumentId, final int side, final long quantity) {
        publish(targetSessionId, new SimpleRfqEvent(1, targetSessionId, 0,
                rfqId, 0, instrumentId, side, 0, quantity));
    }

    /// Publishes a quote status update to a participant.
    ///
    /// @param targetSessionId target session ID
    /// @param rfqId the RFQ identifier
    /// @param quoteId the quote identifier
    /// @param quoteStatus FIX QuoteStatus wire value
    /// @param text optional status detail text
    @SuppressWarnings("UnusedVariable") // text reserved for rejection/status detail wire field
    public void publishQuoteStatusUpdate(final int targetSessionId, final long rfqId,
            final long quoteId, final int quoteStatus, final @Nullable String text) {
        publish(targetSessionId, new SimpleRfqEvent(2, targetSessionId, quoteStatus,
                rfqId, quoteId, 0, 0, 0, 0));
    }

    /// Publishes a quote-presented event to the requester.
    ///
    /// @param targetSessionId requester session ID
    /// @param rfqId the RFQ identifier
    /// @param quoteId the quote identifier
    /// @param instrumentId the instrument identifier
    /// @param side the RFQ side wire value
    /// @param price quoted price (fixed-point)
    /// @param quantity quoted quantity
    public void publishQuotePresented(final int targetSessionId, final long rfqId,
            final long quoteId, final int instrumentId, final int side, final long price, final long quantity) {
        publish(targetSessionId, new SimpleRfqEvent(3, targetSessionId, 0,
                rfqId, quoteId, instrumentId, side, price, quantity));
    }

    /// Publishes a trade-executed event to a participant.
    ///
    /// @param targetSessionId target session ID
    /// @param rfqId the RFQ identifier
    /// @param instrumentId the instrument identifier
    /// @param side the trade side wire value
    /// @param price execution price (fixed-point)
    /// @param quantity executed quantity
    public void publishTradeExecuted(final int targetSessionId, final long rfqId,
            final int instrumentId, final int side, final long price, final long quantity) {
        publish(targetSessionId, new SimpleRfqEvent(4, targetSessionId, 0,
                rfqId, 0, instrumentId, side, price, quantity));
    }

    /// Publishes an RFQ-cancelled event with a reason code.
    ///
    /// @param targetSessionId target session ID
    /// @param rfqId the RFQ identifier
    /// @param reason cancellation reason code
    public void publishRfqCancelled(final int targetSessionId, final long rfqId, final int reason) {
        publish(targetSessionId, new SimpleRfqEvent(5, targetSessionId, reason,
                rfqId, 0, 0, 0, 0, 0));
    }

    /// Publishes an RFQ-expired event.
    ///
    /// @param targetSessionId target session ID
    /// @param rfqId the RFQ identifier
    /// @param text expiry reason text
    public void publishRfqExpired(final int targetSessionId, final long rfqId, final String text) {
        publish(targetSessionId, new SimpleRfqEvent(5, targetSessionId, 2,
                rfqId, 0, 0, 0, 0, 0));
    }

    /// Publishes a quote-expired event.
    ///
    /// @param targetSessionId target session ID
    /// @param rfqId the RFQ identifier
    /// @param quoteId the expired quote identifier
    public void publishQuoteExpired(final int targetSessionId, final long rfqId, final long quoteId) {
        publish(targetSessionId, new SimpleRfqEvent(6, targetSessionId, 0,
                rfqId, quoteId, 0, 0, 0, 0));
    }

    /// Publishes a done-away notification to a losing dealer.
    ///
    /// @param targetSessionId target dealer session ID
    /// @param rfqId the RFQ identifier
    public void publishDoneAway(final int targetSessionId, final long rfqId) {
        publish(targetSessionId, new SimpleRfqEvent(5, targetSessionId, 3,
                rfqId, 0, 0, 0, 0, 0));
    }

    /// Publishes a counter-received event to the target dealer.
    ///
    /// @param targetSessionId target dealer session ID
    /// @param rfqId the RFQ identifier
    /// @param quoteId the counter-targeted quote identifier
    /// @param bidPrice counter bid price (fixed-point)
    /// @param askPrice counter ask price (fixed-point)
    /// @param quantity counter quantity
    public void publishCounterReceived(final int targetSessionId, final long rfqId,
            final long quoteId, final long bidPrice, final long askPrice, final long quantity) {
        publish(targetSessionId, new SimpleRfqEvent(2, targetSessionId, 6,
                rfqId, quoteId, 0, 0, bidPrice, quantity));
    }

    /// Publishes an RFQ rejection.
    ///
    /// @param targetSessionId target session ID
    /// @param rfqId the RFQ identifier
    /// @param text rejection reason text
    public void publishReject(final int targetSessionId, final long rfqId, final String text) {
        publish(targetSessionId, new SimpleRfqEvent(5, targetSessionId, 5,
                rfqId, 0, 0, 0, 0, 0));
    }

    /// Publishes a quote-level rejection.
    ///
    /// @param targetSessionId target session ID
    /// @param rfqId the RFQ identifier
    /// @param text rejection reason text
    public void publishQuoteReject(final int targetSessionId, final long rfqId, final String text) {
        publish(targetSessionId, new SimpleRfqEvent(2, targetSessionId, 5,
                rfqId, 0, 0, 0, 0, 0));
    }

    /// Publishes a quote-status-expired event.
    ///
    /// @param targetSessionId target session ID
    /// @param rfqId the RFQ identifier
    public void publishQuoteStatusExpired(final int targetSessionId, final long rfqId) {
        publish(targetSessionId, new SimpleRfqEvent(2, targetSessionId, 8,
                rfqId, 0, 0, 0, 0, 0));
    }

    private void publish(final int targetSessionId, final RfqEvent event) {
        if (!leaseManager.isHeld()) {
            return; // standby -- suppress output
        }
        if (!outboundQueue.offer(event)) {
            log.warn("RFQ event dropped (queue full) for sessionId={} rfqId={}",
                     targetSessionId, event.rfqId());
        }
    }

    /// Simple POJO implementation of `RfqEvent` for outbound events.
    private record SimpleRfqEvent(
            int eventType,
            int targetSessionId,
            int status,
            long rfqId,
            long quoteId,
            int instrumentId,
            int side,
            long price,
            long quantity) implements RfqEvent {
    }
}
