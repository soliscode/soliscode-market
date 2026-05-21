package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;

/// Phase 9 — shared fixtures for `RfqEngine`-level unit tests.
///
/// The production `RfqEventPublisher.publishReject` (and friends) write to a
/// `Transport` via `transport.send(null)` — see the comment in
/// `RfqEventPublisher.publish`: it always passes `null` as the command and
/// acknowledges the wiring is incomplete. Tests that need to observe what the engine
/// *would* publish therefore subclass `RfqEventPublisher` and intercept
/// each public method, capturing the call into a list. The base-class private
/// `publish` method is never invoked because every public entry point is
/// overridden.
///
/// This file is package-private and intended only for use by other test classes in
/// `com.soliscode.market.rfq`.
final class RfqEngineTestSupport {

    private RfqEngineTestSupport() {}

    /// Mutable `RfqCommand` POJO usable as a builder. All getters return the
    /// stored field; tests can mutate before passing to `RfqEngine.onCommand`.
    static final class TestRfqCommand implements RfqCommand {
        int commandType;
        int sessionId;
        int side;
        int timerType;
        int quoteType = 0xFF; // not specified by default
        long rfqId;
        long quoteId;
        int instrumentId;
        long bidPrice;
        long askPrice;
        long bidQuantity;
        long askQuantity;
        long quantity;

        @Override public int  commandType()  { return commandType; }
        @Override public int  sessionId()    { return sessionId; }
        @Override public int  side()         { return side; }
        @Override public int  timerType()    { return timerType; }
        @Override public int  quoteType()    { return quoteType; }
        @Override public long rfqId()        { return rfqId; }
        @Override public long quoteId()      { return quoteId; }
        @Override public int  instrumentId() { return instrumentId; }
        @Override public long bidPrice()     { return bidPrice; }
        @Override public long askPrice()     { return askPrice; }
        @Override public long bidQuantity()  { return bidQuantity; }
        @Override public long askQuantity()  { return askQuantity; }
        @Override public long quantity()     { return quantity; }

        static TestRfqCommand quoteRequest(final long rfqId, final int requesterSessionId,
                                           final int instrumentId, final int side, final long quantity) {
            TestRfqCommand c = new TestRfqCommand();
            c.commandType = 1; // QuoteRequest
            c.sessionId   = requesterSessionId;
            c.rfqId       = rfqId;
            c.instrumentId = instrumentId;
            c.side        = side;
            c.quantity    = quantity;
            return c;
        }

        static TestRfqCommand quote(final long rfqId, final int dealerSessionId, final long quoteId,
                                    final long bidPrice, final long askPrice, final long quantity,
                                    final int quoteType) {
            TestRfqCommand c = new TestRfqCommand();
            c.commandType = 2; // Quote
            c.sessionId   = dealerSessionId;
            c.rfqId       = rfqId;
            c.quoteId     = quoteId;
            c.bidPrice    = bidPrice;
            c.askPrice    = askPrice;
            c.quantity    = quantity;
            c.quoteType   = quoteType;
            return c;
        }

        static TestRfqCommand hitLift(final long rfqId, final int requesterSessionId, final long quoteId) {
            TestRfqCommand c = new TestRfqCommand();
            c.commandType = 4; // QuoteResponse
            c.sessionId   = requesterSessionId;
            c.rfqId       = rfqId;
            c.quoteId     = quoteId;
            c.side        = 0; // QuoteRespType.HIT_LIFT (RfqEngine reads side as quoteRespType)
            return c;
        }

        static TestRfqCommand requesterPass(final long rfqId, final int requesterSessionId) {
            TestRfqCommand c = new TestRfqCommand();
            c.commandType = 4; // QuoteResponse
            c.sessionId   = requesterSessionId;
            c.rfqId       = rfqId;
            c.side        = 5; // QuoteRespType.PASS
            return c;
        }

        static TestRfqCommand requesterCancel(final long rfqId, final int requesterSessionId) {
            TestRfqCommand c = new TestRfqCommand();
            c.commandType = 3; // QuoteCancel
            c.sessionId   = requesterSessionId;
            c.rfqId       = rfqId;
            return c;
        }
    }

    /// Captured event from a `CapturingRfqEventPublisher` call.
    record CapturedEvent(
            String method,
            int targetSessionId,
            long rfqId,
            long quoteId,
            int instrumentId,
            int side,
            long price,
            long quantity,
            int status,
            String text) {
    }

    /// `RfqEventPublisher` that intercepts every published event and stores it
    /// in `.events()`. Bypasses the broken `transport.send(null)` path in
    /// the production publisher.
    static final class CapturingRfqEventPublisher extends RfqEventPublisher {

        private final List<CapturedEvent> events = new ArrayList<>();

        CapturingRfqEventPublisher() {
            super(new org.jctools.queues.MpscArrayQueue<>(256), new AlwaysHeldLeaseManager());
        }

        List<CapturedEvent> events() { return events; }

        List<CapturedEvent> eventsForSession(final int sessionId) {
            return events.stream().filter(e -> e.targetSessionId() == sessionId).toList();
        }

        List<CapturedEvent> eventsByMethod(final String method) {
            return events.stream().filter(e -> e.method().equals(method)).toList();
        }

        @Override
        public void publishQuoteRequestBroadcast(final int targetSessionId, final long rfqId,
                final int instrumentId, final int side, final long quantity) {
            events.add(new CapturedEvent("QuoteRequestBroadcast", targetSessionId, rfqId, 0,
                    instrumentId, side, 0, quantity, 0, ""));
        }

        @Override
        public void publishQuoteStatusUpdate(final int targetSessionId, final long rfqId,
                final long quoteId, final int quoteStatus, final @Nullable String text) {
            events.add(new CapturedEvent("QuoteStatusUpdate", targetSessionId, rfqId, quoteId,
                    0, 0, 0, 0, quoteStatus, text == null ? "" : text));
        }

        @Override
        public void publishQuotePresented(final int targetSessionId, final long rfqId,
                final long quoteId, final int instrumentId, final int side, final long price, final long quantity) {
            events.add(new CapturedEvent("QuotePresented", targetSessionId, rfqId, quoteId,
                    instrumentId, side, price, quantity, 0, ""));
        }

        @Override
        public void publishTradeExecuted(final int targetSessionId, final long rfqId,
                final int instrumentId, final int side, final long price, final long quantity) {
            events.add(new CapturedEvent("TradeExecuted", targetSessionId, rfqId, 0,
                    instrumentId, side, price, quantity, 0, null));
        }

        @Override
        public void publishRfqCancelled(final int targetSessionId, final long rfqId, final int reason) {
            events.add(new CapturedEvent("RfqCancelled", targetSessionId, rfqId, 0,
                    0, 0, 0, 0, reason, ""));
        }

        @Override
        public void publishRfqExpired(final int targetSessionId, final long rfqId, final @NonNull String text) {
            events.add(new CapturedEvent("RfqExpired", targetSessionId, rfqId, 0,
                    0, 0, 0, 0, 0, text));
        }

        @Override
        public void publishQuoteExpired(final int targetSessionId, final long rfqId, final long quoteId) {
            events.add(new CapturedEvent("QuoteExpired", targetSessionId, rfqId, quoteId,
                    0, 0, 0, 0, 0, ""));
        }

        @Override
        public void publishDoneAway(final int targetSessionId, final long rfqId) {
            events.add(new CapturedEvent("DoneAway", targetSessionId, rfqId, 0,
                    0, 0, 0, 0, 0, ""));
        }

        @Override
        public void publishCounterReceived(final int targetSessionId, final long rfqId,
                final long quoteId, final long bidPrice, final long askPrice, final long quantity) {
            events.add(new CapturedEvent("CounterReceived", targetSessionId, rfqId, quoteId,
                    0, 0, bidPrice, quantity, 0, ""));
        }

        @Override
        public void publishReject(final int targetSessionId, final long rfqId, final @NonNull String text) {
            events.add(new CapturedEvent("Reject", targetSessionId, rfqId, 0,
                    0, 0, 0, 0, 0, text));
        }

        @Override
        public void publishQuoteReject(final int targetSessionId, final long rfqId, final @NonNull String text) {
            events.add(new CapturedEvent("QuoteReject", targetSessionId, rfqId, 0,
                    0, 0, 0, 0, 0, text));
        }

        @Override
        public void publishQuoteStatusExpired(final int targetSessionId, final long rfqId) {
            events.add(new CapturedEvent("QuoteStatusExpired", targetSessionId, rfqId, 0,
                    0, 0, 0, 0, 0, ""));
        }
    }

    /// No-op transport for tests; never enqueues anything.
    static final class NoopTransport implements Transport<RfqCommand, RfqEvent> {
        @Override public boolean send(final RfqCommand command) { return true; }
        @Override public RfqEvent poll() { return null; }
        @Override public int drain(final @NonNull Consumer<RfqEvent> handler, final int limit) { return 0; }
        @Override public void close() {}
    }

    /// Always-held lease manager so `RfqEventPublisher.publish` would not short-circuit.
    static final class AlwaysHeldLeaseManager implements LeaseManager {
        @Override public long tryAcquire() { return 1L; }
        @Override public void heartbeat(final long fencingToken) {}
        @Override public void release(final long fencingToken) {}
        @Override public boolean isHeld() { return true; }
        @Override public long currentFencingToken() { return 1L; }
    }
}
