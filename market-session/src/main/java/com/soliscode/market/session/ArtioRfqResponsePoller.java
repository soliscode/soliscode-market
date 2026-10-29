package com.soliscode.market.session;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

import org.jctools.queues.MpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.session.artiogen.builder.ExecutionReportEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteStatusReportEncoder;

import uk.co.real_logic.artio.session.Session;

/// Artio replacement for the former QFJ `RfqResponsePoller`. T-0129 Slice 3 — drains the
/// shared RFQ outbound queue and delivers FIX messages to Artio
/// `Session` instances via [Session#trySend].
///
/// **Mapping shape.** Where the QFJ-side keyed `Map<Integer, SessionID>`,
/// the Artio sibling keys `Map<Integer, Session>` — the live session
/// reference returned by Artio's `SessionAcquireHandler`. The owner is
/// the [ArtioMarketAcceptor]; this poller reads but does not mutate.
///
/// **Field-set divergence from QFJ.** The former QFJ-side `RfqResponsePoller`
/// writes `Symbol (55)`, `OrderQty (38)`, `LastPx (31)`, `LastQty (32)`,
/// and `Side (54)` onto `QuoteStatusReport (35=AI)` via
/// `Message.setField`/`setDouble`/`setString` — bypassing the FIX 4.4
/// schema, which does not declare those tags on QuoteStatusReport. The
/// Artio strict encoder rejects undeclared setters, so the sibling
/// drops these on QSR. The `ExecutionReport (35=8)` fill carries the
/// instrument/qty/px (declared in FIX 4.4), so the trade-executed leg
/// preserves byte-for-byte parity through the encoder.
///
/// Thread safety: single-threaded consumer of the MPSC queue. Outbound
/// session.trySend calls happen on this thread.
public final class ArtioRfqResponsePoller implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioRfqResponsePoller.class);
    private static final long IDLE_PARK_NANOS = 100_000L;



    // FIX QuoteStatus values (FIX 4.4 dictionary).
    private static final int QUOTE_STATUS_ACCEPTED = 0;
    private static final int QUOTE_STATUS_EXPIRED  = 7;
    private static final int QUOTE_STATUS_PENDING  = 10;
    private static final int QUOTE_STATUS_CANCELED = 17;

    // T-0129 slice 4c2h — events older than PENDING_MAX_AGE_NANOS are
    // dropped from the pending retry queue.
    private static final long PENDING_MAX_AGE_NANOS = 5_000_000_000L; // 5s

    private final MpscArrayQueue<RfqEvent> outboundQueue;
    private final Map<Integer, Session> sessionIdToFixSession;
    /// T-0301: each client's own ids, put on the messages it is sent.
    private RfqIds rfqIds = new RfqIds(1);
    private volatile boolean running = true;
    private @Nullable Thread thread;

    // Pending queue for events whose target session is not yet
    // registered (race between RFQ broadcast and Artio's
    // onSessionAcquired callback completing).
    private final Deque<PendingEvent> pendingEvents = new ArrayDeque<>();

    /// Creates a poller for the given RFQ outbound queue.
    ///
    /// @param outboundQueueArg the MPSC queue to drain
    /// @param sessionIdToFixSessionArg maps int sessionId to Artio Session
    /// @param sessionRegistryArg participant metadata (no longer read: T-0301 routes by the
    ///     target's session or dealer id only)
    public ArtioRfqResponsePoller(
            final MpscArrayQueue<RfqEvent> outboundQueueArg,
            final Map<Integer, Session> sessionIdToFixSessionArg,
            final SessionRegistry sessionRegistryArg) {
        this.outboundQueue = outboundQueueArg;
        this.sessionIdToFixSession = sessionIdToFixSessionArg;
    }

    /// T-0301: sets the RFQ id store shared with the translator.
    ///
    /// @param rfqIdsArg the store
    public void setRfqIds(final RfqIds rfqIdsArg) {
        this.rfqIds = rfqIdsArg;
    }

    /// Starts the background poller thread.
    public void start() {
        thread = new Thread(this, "artio-rfq-response-poller");
        thread.setDaemon(true);
        thread.start();
        LOG.info("ArtioRfqResponsePoller started");
    }

    /// Stops the poller thread and waits for termination.
    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        LOG.info("ArtioRfqResponsePoller stopped");
    }

    @Override
    public void run() {
        while (running) {
            // Drain newly arrived events first.
            RfqEvent event = outboundQueue.poll();
            boolean didWork = false;
            if (event != null) {
                try {
                    routeEvent(event);
                } catch (RuntimeException e) {
                    LOG.warn("Error processing RFQ event type={} rfqId={}",
                            event.eventType(), event.rfqId(), e);
                }
                didWork = true;
            }
            // Retry pending events whose dealer session may now be registered.
            if (!pendingEvents.isEmpty()) {
                drainPending();
                didWork = true;
            }
            if (!didWork) {
                LockSupport.parkNanos(IDLE_PARK_NANOS);
            }
        }
    }

    private void drainPending() {
        long now = System.nanoTime();
        Iterator<PendingEvent> it = pendingEvents.iterator();
        while (it.hasNext()) {
            PendingEvent p = it.next();
            Session fixSession = sessionIdToFixSession.get(p.targetId);
            if (fixSession != null) {
                it.remove();
                try {
                    dispatch(p.event, fixSession);
                } catch (RuntimeException e) {
                    LOG.warn("Error dispatching pending RFQ event type={} rfqId={}",
                            p.event.eventType(), p.event.rfqId(), e);
                }
            } else if (now - p.enqueuedNanos > PENDING_MAX_AGE_NANOS) {
                it.remove();
                LOG.warn("Dropping RFQ event type={} rfqId={} — no FIX session for target {} after {}s",
                        p.event.eventType(), p.event.rfqId(), p.targetId,
                        (now - p.enqueuedNanos) / 1_000_000_000L);
            }
        }
    }

    /// Provides a live reference to the session map for runtime
    /// updates.
    ///
    /// @return the mutable session map
    public Map<Integer, Session> sessionMap() {
        return sessionIdToFixSession;
    }

    /// Drains all currently queued events synchronously, without
    /// starting the background thread. Intended for use in unit tests.
    void drainAll() {
        RfqEvent event;
        while ((event = outboundQueue.poll()) != null) {
            try {
                routeEvent(event);
            } catch (RuntimeException e) {
                LOG.warn("Error processing RFQ event type={} rfqId={}",
                        event.eventType(), event.rfqId(), e);
            }
        }
    }

    private void routeEvent(final RfqEvent event) {
        int targetId = event.targetSessionId();
        Session fixSession = sessionIdToFixSession.get(targetId);
        if (fixSession == null) {
            // T-0129 slice 4c2h — dealer session may not be registered
            // yet (race between RFQ broadcast and Artio's
            // onSessionAcquired completing). Stash for retry.
            pendingEvents.addLast(new PendingEvent(event, targetId, System.nanoTime()));
            return;
        }
        dispatch(event, fixSession);
    }

    /// Pending RFQ event awaiting dealer session registration.
    private static final class PendingEvent {
        final RfqEvent event;
        final int targetId;
        final long enqueuedNanos;

        PendingEvent(final RfqEvent eventArg, final int targetIdArg, final long enqueuedNanosArg) {
            this.event = eventArg;
            this.targetId = targetIdArg;
            this.enqueuedNanos = enqueuedNanosArg;
        }
    }

    /// T-0301: the QuoteReqID the target knows the RFQ by: the requester's own, or for a dealer
    /// the venue's RFQ id (`R` and digits).
    String quoteReqIdFor(final RfqEvent event) {
        RfqIds.Rfq rfq = rfqIds.rfq(event.rfqId());
        if (rfq != null && rfq.requesterSessionId() == event.targetSessionId()) {
            return rfq.quoteReqId();
        }
        return RfqIds.venueRfqId(event.rfqId());
    }

    /// T-0301: the QuoteID the target knows the quote by: for the requester the venue's QuoteID
    /// (`Q` and digits), for the dealer its own; `null` when the event names no quote.
    @Nullable String quoteIdFor(final RfqEvent event) {
        if (event.quoteId() <= 0) {
            return null;
        }
        RfqIds.Rfq rfq = rfqIds.rfq(event.rfqId());
        if (rfq != null && rfq.requesterSessionId() == event.targetSessionId()) {
            return RfqIds.venueQuoteId(event.quoteId());
        }
        RfqIds.Quote quote = rfqIds.quote(event.quoteId());
        return quote != null ? quote.dealerQuoteId() : RfqIds.venueQuoteId(event.quoteId());
    }

    private void dispatch(final RfqEvent event, final Session fixSession) {
        int eventType = event.eventType();
        switch (eventType) {
            case 1 -> sendQuoteStatusReport(buildQuoteRequestBroadcast(event), fixSession);
            case 2 -> sendQuoteStatusReport(buildQuoteStatusUpdate(event), fixSession);
            case 3 -> sendQuoteStatusReport(buildQuotePresented(event), fixSession);
            case 4 -> sendExecutionReport(buildTradeExecuted(event), fixSession);
            case 5 -> sendQuoteStatusReport(buildRfqTerminal(event), fixSession);
            case 6 -> sendQuoteStatusReport(buildQuoteExpired(event), fixSession);
            default -> LOG.warn("Unknown RFQ event type: {}", eventType);
        }
    }

    private void sendQuoteStatusReport(final QuoteStatusReportEncoder enc, final Session fixSession) {
        // T-0152: all sends serialize through SessionOutboundWriter.
        final long pos = SessionOutboundWriter.send(fixSession, enc);
        if (pos < 0L) {
            LOG.warn("Artio backpressure on QuoteStatusReport rc={} session={}",
                    pos, fixSession.compositeKey());
        }
    }

    private void sendExecutionReport(final ExecutionReportEncoder enc, final Session fixSession) {
        // T-0152: all sends serialize through SessionOutboundWriter.
        final long pos = SessionOutboundWriter.send(fixSession, enc);
        if (pos < 0L) {
            LOG.warn("Artio backpressure on ExecutionReport rc={} session={}",
                    pos, fixSession.compositeKey());
        }
    }

    /// QuoteRequestBroadcast → QuoteStatusReport (35=AI) with
    /// QuoteStatus=10 (Pending).
    QuoteStatusReportEncoder buildQuoteRequestBroadcast(final RfqEvent event) {
        QuoteStatusReportEncoder enc = new QuoteStatusReportEncoder();
        enc.quoteReqID(quoteReqIdFor(event));
        enc.quoteStatus(QUOTE_STATUS_PENDING);
        return enc;
    }

    /// QuoteStatusUpdate → QuoteStatusReport (35=AI) with the given
    /// status code.
    QuoteStatusReportEncoder buildQuoteStatusUpdate(final RfqEvent event) {
        QuoteStatusReportEncoder enc = new QuoteStatusReportEncoder();
        enc.quoteReqID(quoteReqIdFor(event));
        String quoteId = quoteIdFor(event);
        if (quoteId != null) {
            enc.quoteID(quoteId);
        }
        enc.quoteStatus(event.status());
        return enc;
    }

    /// QuotePresented → QuoteStatusReport (35=AI) with QuoteStatus=0
    /// (Accepted).
    QuoteStatusReportEncoder buildQuotePresented(final RfqEvent event) {
        QuoteStatusReportEncoder enc = new QuoteStatusReportEncoder();
        enc.quoteReqID(quoteReqIdFor(event));
        String quoteId = quoteIdFor(event);
        if (quoteId != null) {
            enc.quoteID(quoteId);
        }
        enc.quoteStatus(QUOTE_STATUS_ACCEPTED);
        return enc;
    }

    /// TradeExecuted → ExecutionReport (35=8) with ExecType=F (Fill).
    ExecutionReportEncoder buildTradeExecuted(final RfqEvent event) {
        ExecutionReportEncoder enc = new ExecutionReportEncoder();
        enc.orderID(Long.toString(event.rfqId()));
        enc.execID(Long.toString(System.nanoTime()));
        enc.execType('F');
        enc.ordStatus('2');
        enc.side(event.side() == 0 ? '1' : '2');
        enc.lastPx(PriceScale.mantissa(event.price()), PriceScale.exponent(event.price()));
        enc.lastQty(event.quantity(), 0);
        enc.leavesQty(0L, 0);
        enc.cumQty(event.quantity(), 0);
        enc.avgPx(PriceScale.mantissa(event.price()), PriceScale.exponent(event.price()));
        return enc;
    }

    /// RfqCancelled/Expired/DoneAway → QuoteStatusReport (35=AI).
    ///
    /// Branches on `event.status()`: status=3 (DoneAway) emits
    /// `QuoteStatus=17` (Canceled) + `Text="Done Away"`; all other
    /// terminal events emit `QuoteStatus=7` (Expired).
    QuoteStatusReportEncoder buildRfqTerminal(final RfqEvent event) {
        QuoteStatusReportEncoder enc = new QuoteStatusReportEncoder();
        enc.quoteReqID(quoteReqIdFor(event));
        if (event.status() == 3) {
            enc.quoteStatus(QUOTE_STATUS_CANCELED);
            enc.text("Done Away");
        } else {
            enc.quoteStatus(QUOTE_STATUS_EXPIRED);
        }
        return enc;
    }

    /// QuoteExpired → QuoteStatusReport (35=AI) with QuoteStatus=7
    /// (Expired).
    QuoteStatusReportEncoder buildQuoteExpired(final RfqEvent event) {
        QuoteStatusReportEncoder enc = new QuoteStatusReportEncoder();
        enc.quoteReqID(quoteReqIdFor(event));
        String quoteId = quoteIdFor(event);
        if (quoteId != null) {
            enc.quoteID(quoteId);
        }
        enc.quoteStatus(QUOTE_STATUS_EXPIRED);
        return enc;
    }
}
