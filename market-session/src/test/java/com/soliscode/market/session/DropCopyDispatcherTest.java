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
    void unhold_dropsSubscription() {
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionA, 7);
        dispatcher.unhold("FIX.4.4:DC->CLIENT1");

        assertThat(dispatcher.allSessions()).isEmpty();
        // A subsequent fan-out for that firm reaches nobody (no exception).
        dispatcher.fanOut(record(7, 7));
    }

    /// T-0307 (Feature 017 Rule DC-7): a configured session that has not logged on yet has a
    /// subscription from start-up; reports queue for it, and its logon binds the subscription.
    @Test
    void aHeldSession_queuesReportsBeforeItsFirstLogon_andItsLogonBindsThem() {
        dispatcher.hold("FIX.4.4:DC->CLIENT1", 7);
        dispatcher.fanOut(record(7, 9));
        DropCopySessionState held = dispatcher.allSessions().get(0);
        assertThat(held.connected()).isFalse();
        assertThat(held.session()).isNull();

        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionA, 7);

        assertThat(dispatcher.allSessions()).singleElement().isSameAs(held);
        assertThat(held.connected()).isTrue();
        assertThat(held.queue().size()).isEqualTo(1);
    }

    /// T-0307: a clean logout of a configured session keeps its queue; the trades in between reach
    /// it at its next logon.
    @Test
    void aCleanLogout_keepsTheQueue_forTheNextLogon() {
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionA, 7);
        dispatcher.remove("FIX.4.4:DC->CLIENT1");
        dispatcher.fanOut(record(7, 7));
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionB, 7);

        DropCopySessionState state = dispatcher.allSessions().get(0);
        assertThat(state.session()).isSameAs(sessionB);
        assertThat(state.queue().size()).isEqualTo(1);
    }

    /// T-0307: the test reset holds the configured sessions again.
    @Test
    void theReset_holdsTheConfiguredSessionsAgain() {
        dispatcher.hold("FIX.4.4:DC->CLIENT1", 7);
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionA, 7);

        dispatcher.reset();

        assertThat(dispatcher.allSessions()).singleElement().satisfies(s -> {
            assertThat(s.connected()).isFalse();
            assertThat(s.queue().isEmpty()).isTrue();
        });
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
    void reset_clearsAllSubscriptions_andHoldsTheConfiguredOnesAgain() {
        dispatcher.register("FIX.4.4:DC->CLIENT1", sessionA, 7);
        dispatcher.register("FIX.4.4:DC->CLIENT2", sessionB, 8);
        dispatcher.fanOut(record(7, 8));

        dispatcher.reset();

        // T-0307: the sessions that logged on are configured: held again, unbound, their queues empty.
        assertThat(dispatcher.allSessions()).hasSize(2).allSatisfy(s -> {
            assertThat(s.connected()).isFalse();
            assertThat(s.queue().isEmpty()).isTrue();
        });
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

    /// T-0307 (Feature 017 Rule DC-7): a report made at start-up, before the configured sessions are
    /// held (a poller's catch-up after a restart), waits, and reaches the sessions held once they are
    /// known.
    @Test
    void aReportMadeBeforeTheConfiguredSessionsAreHeld_reachesThemOnceHeld() {
        dispatcher.awaitConfiguredSessions();
        dispatcher.fanOut(record(7, 9));
        assertThat(dispatcher.allSessions()).isEmpty();

        dispatcher.holdConfigured(java.util.Map.of("FIX.4.4:DC->CLIENT1", 7, "FIX.4.4:DC->CLIENT9", 9));

        assertThat(dispatcher.allSessions()).hasSize(2).allSatisfy(s -> assertThat(s.queue().size()).isEqualTo(1));
        dispatcher.fanOut(record(7, 7));
        assertThat(dispatcher.allSessions()).anySatisfy(s -> assertThat(s.queue().size()).isEqualTo(2));
    }
}
