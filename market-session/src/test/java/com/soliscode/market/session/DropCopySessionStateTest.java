package com.soliscode.market.session;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/// Unit tests for [DropCopySessionState] (T-0164): bind / unbind / connected
/// transitions and queue retention across rebinds.
@Tag("unit")
class DropCopySessionStateTest {

    private static MpscArrayQueue<DropCopyTradeRecord> queue() {
        return new MpscArrayQueue<>(16);
    }

    @Test
    void newState_isConnected_boundToGivenSession() {
        Session session = mock(Session.class);
        MpscArrayQueue<DropCopyTradeRecord> q = queue();
        var state = new DropCopySessionState(session, 7, q);

        assertThat(state.connected()).isTrue();
        assertThat(state.session()).isSameAs(session);
        assertThat(state.firmId()).isEqualTo(7);
        assertThat(state.queue()).isSameAs(q);
    }

    @Test
    void unbind_marksDisconnected_keepsSessionReferenceAndQueue() {
        Session session = mock(Session.class);
        MpscArrayQueue<DropCopyTradeRecord> q = queue();
        var state = new DropCopySessionState(session, 7, q);

        state.unbind();

        assertThat(state.connected()).isFalse();
        assertThat(state.queue()).isSameAs(q);
    }

    @Test
    void bind_swapsSession_reconnects_keepsQueue() {
        Session original = mock(Session.class);
        Session fresh = mock(Session.class);
        MpscArrayQueue<DropCopyTradeRecord> q = queue();
        var state = new DropCopySessionState(original, 7, q);
        state.unbind();

        state.bind(fresh);

        assertThat(state.connected()).isTrue();
        assertThat(state.session()).isSameAs(fresh);
        assertThat(state.queue()).isSameAs(q);
    }
}
