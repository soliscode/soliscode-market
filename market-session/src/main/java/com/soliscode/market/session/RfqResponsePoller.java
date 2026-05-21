package com.soliscode.market.session;

import java.util.Map;
import java.util.concurrent.locks.LockSupport;

import org.jctools.queues.MpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.RfqEvent;

import quickfix.Message;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionNotFound;
import quickfix.field.AvgPx;
import quickfix.field.CumQty;
import quickfix.field.ExecID;
import quickfix.field.ExecType;
import quickfix.field.LastPx;
import quickfix.field.LastQty;
import quickfix.field.LeavesQty;
import quickfix.field.MsgType;
import quickfix.field.OrdStatus;
import quickfix.field.OrderID;
import quickfix.field.OrderQty;
import quickfix.field.QuoteID;
import quickfix.field.QuoteReqID;
import quickfix.field.QuoteStatus;
import quickfix.field.Side;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.fix44.ExecutionReport;

/// Single daemon thread that drains the shared RFQ outbound queue and delivers
/// FIX messages to the target sessions.
///
/// Converts each `RfqEvent` into the appropriate FIX message
/// (`QuoteStatusReport` 35=AI for most lifecycle events,
/// `ExecutionReport` 35=8 for trade execution) and calls
/// `Session.sendToTarget`.
///
/// Thread safety: single-threaded consumer of the MPSC queue. FIX message
/// construction and delivery happen on this thread.
public final class RfqResponsePoller implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(RfqResponsePoller.class);
    // 100 us
    private static final long IDLE_PARK_NANOS = 100_000L;

    private final MpscArrayQueue<RfqEvent> outboundQueue;
    private final Map<Integer, SessionID> sessionIdToFixSession;
    private final InstrumentService instrumentService;
    private final SessionRegistry sessionRegistry;
    private volatile boolean running = true;
    private @Nullable Thread thread;

    /// Creates a poller for the given RFQ outbound queue.
    ///
    /// @param outboundQueueArg the MPSC queue to drain
    /// @param sessionIdToFixSessionArg maps sessionId to QFJ session
    /// @param instrumentServiceArg instrument symbol resolver
    /// @param sessionRegistryArg participant metadata
    public RfqResponsePoller(
            final MpscArrayQueue<RfqEvent> outboundQueueArg,
            final Map<Integer, SessionID> sessionIdToFixSessionArg,
            final InstrumentService instrumentServiceArg,
            final SessionRegistry sessionRegistryArg) {
        this.outboundQueue = outboundQueueArg;
        this.sessionIdToFixSession = sessionIdToFixSessionArg;
        this.instrumentService = instrumentServiceArg;
        this.sessionRegistry = sessionRegistryArg;
    }

    /// Starts the background poller thread.
    public void start() {
        thread = new Thread(this, "rfq-response-poller");
        thread.setDaemon(true);
        thread.start();
        log.info("RfqResponsePoller started");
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
        log.info("RfqResponsePoller stopped");
    }

    @Override
    public void run() {
        while (running) {
            RfqEvent event = outboundQueue.poll();
            if (event != null) {
                try {
                    routeEvent(event);
                } catch (Exception e) {
                    log.warn("Error processing RFQ event type={} rfqId={}",
                             event.eventType(), event.rfqId(), e);
                }
            } else {
                LockSupport.parkNanos(IDLE_PARK_NANOS);
            }
        }
    }

    /// Provides a live reference to the session map for runtime
    /// updates.
    ///
    /// @return the mutable session map
    public Map<Integer, SessionID> sessionMap() {
        return sessionIdToFixSession;
    }

    /// Drains all currently queued events synchronously, without starting the
    /// background thread. Intended for use in unit tests.
    void drainAll() {
        RfqEvent event;
        while ((event = outboundQueue.poll()) != null) {
            try {
                routeEvent(event);
            } catch (Exception e) {
                log.warn("Error processing RFQ event type={} rfqId={}",
                         event.eventType(), event.rfqId(), e);
            }
        }
    }

    private void routeEvent(final RfqEvent event) {
        int targetId = event.targetSessionId();
        /// The targetId may be an integer sessionId (assigned at logon) or a
        /// firmId (from DealerRouter, which stores firmIds at startup). Try
        /// direct sessionId lookup first; if not found, scan for a session
        /// whose firmId matches. This is O(N) per event but N is small and
        /// RFQ is low-frequency.
        SessionID fixSessionId = sessionIdToFixSession.get(targetId);
        if (fixSessionId == null) {
            fixSessionId = resolveByFirmId(targetId);
        }
        if (fixSessionId == null) {
            log.debug("No FIX session for RFQ target id={}", targetId);
            return;
        }

        Message msg = buildMessage(event);
        if (msg == null) {
            return;
        }

        try {
            Session.sendToTarget(msg, fixSessionId);
        } catch (SessionNotFound e) {
            log.warn("Session not found for RFQ event delivery: {}", fixSessionId);
        }
    }

    /// Scans active sessions to find one whose firmId matches the target.
    /// Used when the DealerRouter stores firmIds (assigned at startup) rather
    /// than integer sessionIds (assigned at logon).
    private @Nullable SessionID resolveByFirmId(final int firmId) {
        for (var entry : sessionIdToFixSession.entrySet()) {
            SessionRegistry.SessionInfo info =
                    sessionRegistry.getBySessionId(entry.getKey());
            if (info != null && info.firmId() == firmId) {
                return entry.getValue();
            }
        }
        return null;
    }

    private @Nullable Message buildMessage(final RfqEvent event) {
        int eventType = event.eventType();
        return switch (eventType) {
            // QuoteRequestBroadcast → dealer
            case 1 -> buildQuoteRequestBroadcast(event);
            // QuoteStatusUpdate
            case 2 -> buildQuoteStatusUpdate(event);
            // QuotePresented → requester
            case 3 -> buildQuotePresented(event);
            // TradeExecuted
            case 4 -> buildTradeExecuted(event);
            // RfqCancelled/Expired
            case 5 -> buildRfqTerminal(event);
            // QuoteExpired → dealer
            case 6 -> buildQuoteExpired(event);
            default -> {
                log.warn("Unknown RFQ event type: {}", eventType);
                yield null;
            }
        };
    }

    /// QuoteRequestBroadcast → QuoteStatusReport (35=AI) to dealer with
    /// QuoteStatus=10 (Pending), carrying the instrument and quantity.
    private Message buildQuoteRequestBroadcast(final RfqEvent event) {
        Message msg = new Message();
        // QuoteStatusReport
        msg.getHeader().setField(new MsgType("AI"));
        msg.setString(QuoteReqID.FIELD, Long.toString(event.rfqId()));
        // Pending
        msg.setInt(QuoteStatus.FIELD, 10);
        if (event.instrumentId() > 0) {
            String symbol = instrumentService.findInstrument(event.instrumentId())
                    .map(Instrument::symbol).orElse(null);
            if (symbol != null) {
                msg.setField(new Symbol(symbol));
            }
        }
        if (event.side() == 0) {
            // Buy
            msg.setField(new Side('1'));
        } else if (event.side() == 1) {
            // Sell
            msg.setField(new Side('2'));
        }
        if (event.quantity() > 0) {
            msg.setDouble(OrderQty.FIELD, (double) event.quantity());
        }
        return msg;
    }

    /// QuoteStatusUpdate → QuoteStatusReport (35=AI) with the given status code.
    private Message buildQuoteStatusUpdate(final RfqEvent event) {
        Message msg = new Message();
        msg.getHeader().setField(new MsgType("AI"));
        msg.setString(QuoteReqID.FIELD, Long.toString(event.rfqId()));
        if (event.quoteId() > 0) {
            msg.setString(QuoteID.FIELD, Long.toString(event.quoteId()));
        }
        msg.setInt(QuoteStatus.FIELD, event.status());
        return msg;
    }

    /// QuotePresented → QuoteStatusReport (35=AI) with price/qty for requester.
    private Message buildQuotePresented(final RfqEvent event) {
        Message msg = new Message();
        msg.getHeader().setField(new MsgType("AI"));
        msg.setString(QuoteReqID.FIELD, Long.toString(event.rfqId()));
        if (event.quoteId() > 0) {
            msg.setString(QuoteID.FIELD, Long.toString(event.quoteId()));
        }
        // Accepted
        msg.setInt(QuoteStatus.FIELD, 0);
        if (event.instrumentId() > 0) {
            String symbol = instrumentService.findInstrument(event.instrumentId())
                    .map(Instrument::symbol).orElse(null);
            if (symbol != null) {
                msg.setField(new Symbol(symbol));
            }
        }
        if (event.price() > 0) {
            msg.setDouble(LastPx.FIELD, event.price() / 10_000.0);
        }
        if (event.quantity() > 0) {
            msg.setDouble(LastQty.FIELD, (double) event.quantity());
        }
        return msg;
    }

    /// TradeExecuted → ExecutionReport (35=8) with ExecType=F (Fill).
    private Message buildTradeExecuted(final RfqEvent event) {
        ExecutionReport er = new ExecutionReport();
        er.set(new OrderID(Long.toString(event.rfqId())));
        er.set(new ExecID(Long.toString(System.nanoTime())));
        er.set(new ExecType('F'));
        // Filled
        er.set(new OrdStatus('2'));
        char side = event.side() == 0 ? '1' : '2';
        er.set(new Side(side));
        if (event.instrumentId() > 0) {
            String symbol = instrumentService.findInstrument(event.instrumentId())
                    .map(Instrument::symbol).orElse(null);
            if (symbol != null) {
                er.set(new Symbol(symbol));
            }
        }
        er.set(new LastPx(event.price() / 10_000.0));
        er.set(new LastQty(event.quantity()));
        er.set(new LeavesQty(0));
        er.set(new CumQty(event.quantity()));
        er.set(new AvgPx(event.price() / 10_000.0));
        return er;
    }

    /// RfqCancelled/Expired/DoneAway → QuoteStatusReport (35=AI).
    ///
    /// Branches on `event.status()`: status=3 (DoneAway) emits
    /// QuoteStatus=17 (Canceled) + Text="Done Away" per AC-RFQ-36; all other
    /// terminal events emit QuoteStatus=7 (Expired).
    private Message buildRfqTerminal(final RfqEvent event) {
        Message msg = new Message();
        msg.getHeader().setField(new MsgType("AI"));
        msg.setString(QuoteReqID.FIELD, Long.toString(event.rfqId()));
        if (event.status() == 3) {
            msg.setInt(QuoteStatus.FIELD, 17);
            msg.setString(Text.FIELD, "Done Away");
        } else {
            msg.setInt(QuoteStatus.FIELD, 7);
        }
        return msg;
    }

    /// QuoteExpired → QuoteStatusReport (35=AI) with QuoteStatus=7 (Expired) to dealer.
    private Message buildQuoteExpired(final RfqEvent event) {
        Message msg = new Message();
        msg.getHeader().setField(new MsgType("AI"));
        msg.setString(QuoteReqID.FIELD, Long.toString(event.rfqId()));
        if (event.quoteId() > 0) {
            msg.setString(QuoteID.FIELD, Long.toString(event.quoteId()));
        }
        // Expired
        msg.setInt(QuoteStatus.FIELD, 7);
        return msg;
    }
}
