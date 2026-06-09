package com.soliscode.market.session;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/// Unit tests for [DropCopyDispatcher] and [DropCopySessionState] (T-0164):
/// register / mark-disconnected / re-register / remove / firm-reassignment /
/// reset lifecycle and fan-out routing. The Artio `Session` is mocked.
@Tag("unit")
class DropCopyDispatcherTest {

    private DropCopyDispatcher dispatcher;
    private Session sessionA;
    private Session sessionB;

    @BeforeEach
    void setUp() {
        dispatcher = new DropCopyDispatcher(64);
        sessionA = mock(Session.class);
        sessionB = mock(Session.class);
    }

    private static DropCopyTradeRecord record(final int aggressorFirm, final int passiveFirm) {
        DropCopyTradeRecord.DropCopySideSnapshot side = new DropCopyTradeRecord.DropCopySideSnapshot(
                1, 1L, "CL-1", 5L, 0L, "ACC", 0, '2');
        return new DropCopyTradeRecord(
                0, 10_000L, 5L, 0L, aggressorFirm, passiveFirm, "AAPL", side, side);
    }

    @Test
    void register_addsToAllSessions_connected() {
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionA, 7);

        assertThat(dispatcher.allSessions()).hasSize(1);
        DropCopySessionState state = dispatcher.allSessions().get(0);
        assertThat(state.firmId()).isEqualTo(7);
        assertThat(state.connected()).isTrue();
        assertThat(state.session()).isSameAs(sessionA);
    }

    @Test
    void markDisconnected_retainsStateAndQueue_butNotConnected() {
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionA, 7);
        DropCopySessionState state = dispatcher.allSessions().get(0);
        MpscArrayQueue<DropCopyTradeRecord> queue = state.queue();

        dispatcher.markDisconnected("FIX.4.4:DC->CLIENT1");

        // Still tracked, queue retained, but no longer sendable.
        assertThat(dispatcher.allSessions()).hasSize(1);
        assertThat(state.connected()).isFalse();
        assertThat(state.queue()).isSameAs(queue);
    }

    @Test
    void reregister_rebindsSession_keepsQueue_reconnects() {
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionA, 7);
        DropCopySessionState state = dispatcher.allSessions().get(0);
        MpscArrayQueue<DropCopyTradeRecord> originalQueue = state.queue();
        dispatcher.markDisconnected("FIX.4.4:DC->CLIENT1");

        // Reconnect on a fresh Artio Session, same firm.
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionB, 7);

        assertThat(dispatcher.allSessions()).hasSize(1);
        DropCopySessionState rebound = dispatcher.allSessions().get(0);
        assertThat(rebound).isSameAs(state);
        assertThat(rebound.session()).isSameAs(sessionB);
        assertThat(rebound.connected()).isTrue();
        assertThat(rebound.queue()).isSameAs(originalQueue);
    }

    @Test
    void remove_dropsSubscription() {
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionA, 7);
        dispatcher.remove("FIX.4.4:DC->CLIENT1");

        assertThat(dispatcher.allSessions()).isEmpty();
        // A subsequent fan-out for that firm reaches nobody (no exception).
        dispatcher.fanOut(record(7, 7));
    }

    @Test
    void firmReassignment_replacesStaleState() {
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionA, 7);
        DropCopySessionState first = dispatcher.allSessions().get(0);

        // Same composite key, different firm — stale state dropped, new one created.
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionB, 9);

        assertThat(dispatcher.allSessions()).hasSize(1);
        DropCopySessionState replacement = dispatcher.allSessions().get(0);
        assertThat(replacement).isNotSameAs(first);
        assertThat(replacement.firmId()).isEqualTo(9);
        assertThat(replacement.session()).isSameAs(sessionB);
    }

    @Test
    void reset_clearsAllSubscriptions() {
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionA, 7);
        dispatcher.register("FIX.4.4:DC->CLIENT2", sessionB, 8);

        dispatcher.reset();

        assertThat(dispatcher.allSessions()).isEmpty();
        // Fan-out after reset routes to nobody.
        dispatcher.fanOut(record(7, 8));
    }

    @Test
    void fanOut_deliversToBothFirms_whenDistinct() {
        dispatcher.register("FIX.4.4:DC->A", sessionA, 7);
        dispatcher.register("FIX.4.4:DC->B", sessionB, 8);

        dispatcher.fanOut(record(7, 8));

        assertThat(queueFor(7)).hasSize(1);
        assertThat(queueFor(8)).hasSize(1);
    }

    @Test
    void fanOut_deduplicates_whenSelfTrade() {
        dispatcher.register("FIX.4.4:DC->A", sessionA, 7);

        dispatcher.fanOut(record(7, 7));

        // Same firm on both sides: delivered exactly once.
        assertThat(queueFor(7)).hasSize(1);
    }

    private MpscArrayQueue<DropCopyTradeRecord> queueFor(final int firmId) {
        for (DropCopySessionState s : dispatcher.allSessions()) {
            if (s.firmId() == firmId) {
                return s.queue();
            }
        }
        throw new AssertionError("no subscription for firm " + firmId);
    }
}
