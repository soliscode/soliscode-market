package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import quickfix.Message;
import quickfix.SessionID;
import quickfix.field.MsgType;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase 8.1 — additional fan-out and firm-isolation coverage for
/// `DropCopyDispatcher`. The pre-existing `DropCopyDispatcherTest`
/// covers basic register/unregister, single-firm fan-out and self-trade
/// deduplication. This class adds the two scenarios called out by the test
/// coverage plan that the basic test does not exercise end-to-end:
///
///
///   - Multiple drop-copy sessions registered for the SAME firm — every
///       active DC session for that firm receives the same TCR object on
///       a single fan-out call.
///   - **Firm isolation invariant (regulatory):** a TCR for a fill
///       between firms A and B must NEVER be enqueued onto a DC session
///       registered for an unrelated firm C. Three firms are registered
///       and after a cross-firm fan-out only the two involved firms see
///       the message.
@Tag("unit")
class DropCopyDispatcherFanoutTest {

    private DropCopyDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        dispatcher = new DropCopyDispatcher(128);
    }

    private SessionID sid(final String sender) {
        return new SessionID("FIX.4.4", sender, "MARKET");
    }

    private Message tcr() {
        Message msg = new Message();
        msg.getHeader().setField(new MsgType("AE"));
        return msg;
    }

    @Test
    void should_fanOutToAllSessionsOfSameFirm_whenFirmHasMultipleDcSessions() {
        /// Two DC sessions belonging to firm 1, plus an unrelated firm-2 session.
        SessionID firm1A = sid("DC1A");
        SessionID firm1B = sid("DC1B");
        SessionID firm2  = sid("DC2");
        dispatcher.register(firm1A, 1);
        dispatcher.register(firm1B, 1);
        dispatcher.register(firm2,  2);

        Message msg = tcr();
        // Self-trade within firm 1.
        dispatcher.fanOut(1, 1, msg);

        /// Both firm-1 sessions receive the same Message instance once.
        DropCopySessionState state1A = stateFor(firm1A);
        DropCopySessionState state1B = stateFor(firm1B);
        DropCopySessionState state2  = stateFor(firm2);

        assertThat(state1A.queue().poll()).isSameAs(msg);
        assertThat(state1A.queue().poll()).isNull();
        assertThat(state1B.queue().poll()).isSameAs(msg);
        assertThat(state1B.queue().poll()).isNull();
        // Firm 2 must not receive a TCR for a firm-1 trade.
        assertThat(state2.queue().poll()).isNull();
    }

    /// Regulatory invariant: a fill between firms A and B must never be
    /// delivered to drop-copy sessions of any other firm. This is the
    /// principal acceptance criterion called out by the Phase 8.1 plan.
    @Test
    void should_neverDeliverToUnrelatedFirm_whenCrossFirmTradeFansOut() {
        SessionID dcA = sid("DCA");
        SessionID dcB = sid("DCB");
        SessionID dcC = sid("DCC");
        dispatcher.register(dcA, 1);
        dispatcher.register(dcB, 2);
        // unrelated firm
        dispatcher.register(dcC, 3);

        Message msg = tcr();
        dispatcher.fanOut(1, 2, msg);

        assertThat(stateFor(dcA).queue().poll()).isSameAs(msg);
        assertThat(stateFor(dcB).queue().poll()).isSameAs(msg);
        // Firm 3 (regulator-distinct firm) must NEVER see this TCR.
        assertThat(stateFor(dcC).queue().poll()).isNull();
    }

    @Test
    void should_neverDeliverToUnrelatedFirm_whenSelfTradeFansOutToSingleFirm() {
        /// Two firms have DC sessions; only firm 1 trades.
        SessionID dcA = sid("DCA");
        SessionID dcB = sid("DCB");
        dispatcher.register(dcA, 1);
        dispatcher.register(dcB, 2);

        Message msg = tcr();
        dispatcher.fanOut(1, 1, msg);

        assertThat(stateFor(dcA).queue().poll()).isSameAs(msg);
        // dedup self-trade
        assertThat(stateFor(dcA).queue().poll()).isNull();
        // isolation
        assertThat(stateFor(dcB).queue().poll()).isNull();
    }

    @Test
    void should_isolatePerFirm_whenMultipleSessionsAcrossMultipleFirms() {
        /// Two firms, two DC sessions each.
        SessionID dc1a = sid("DC1A");
        SessionID dc1b = sid("DC1B");
        SessionID dc2a = sid("DC2A");
        SessionID dc2b = sid("DC2B");
        dispatcher.register(dc1a, 1);
        dispatcher.register(dc1b, 1);
        dispatcher.register(dc2a, 2);
        dispatcher.register(dc2b, 2);

        Message msg = tcr();
        dispatcher.fanOut(1, 2, msg);

        // All four sessions belong to one of the two firms involved → all see it.
        assertThat(stateFor(dc1a).queue().poll()).isSameAs(msg);
        assertThat(stateFor(dc1b).queue().poll()).isSameAs(msg);
        assertThat(stateFor(dc2a).queue().poll()).isSameAs(msg);
        assertThat(stateFor(dc2b).queue().poll()).isSameAs(msg);
    }

    private DropCopySessionState stateFor(final SessionID id) {
        return dispatcher.allSessions().stream()
                .filter(s -> s.sessionId().equals(id))
                .findFirst()
                .orElseThrow(() -> new AssertionError("DC session not registered: " + id));
    }
}
