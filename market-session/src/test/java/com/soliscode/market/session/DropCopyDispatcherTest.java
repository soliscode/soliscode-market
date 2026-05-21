package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import quickfix.Message;
import quickfix.SessionID;
import quickfix.field.MsgType;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class DropCopyDispatcherTest {

    private DropCopyDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        dispatcher = new DropCopyDispatcher(128);
    }

    private SessionID sid(final String sender, final String target) {
        return new SessionID("FIX.4.4", sender, target);
    }

    private Message stubMessage() {
        Message msg = new Message();
        msg.getHeader().setField(new MsgType("AE"));
        return msg;
    }

    @Test
    void should_registerDcSession_onLogon() {
        dispatcher.register(sid("DC1", "MARKET"), 1);
        assertThat(dispatcher.allSessions()).hasSize(1);
    }

    @Test
    void should_unregisterDcSession_onLogout() {
        SessionID id = sid("DC1", "MARKET");
        dispatcher.register(id, 1);
        dispatcher.unregister(id, 1);
        assertThat(dispatcher.allSessions()).isEmpty();
    }

    @Test
    void should_fanOutToSingleFirm_whenOneFirmInvolved() {
        SessionID id = sid("DC1", "MARKET");
        dispatcher.register(id, 1);
        Message msg = stubMessage();
        // self-trade same firm
        dispatcher.fanOut(1, 1, msg);
        // Message should be in the DC session's queue (exactly once for self-trade)
        assertThat(dispatcher.allSessions().get(0).queue().poll()).isSameAs(msg);
    }

    @Test
    void should_fanOutToBothFirms_whenCrossFirmTrade() {
        dispatcher.register(sid("DC1", "MARKET"), 1);
        dispatcher.register(sid("DC2", "MARKET"), 2);
        Message msg = stubMessage();
        dispatcher.fanOut(1, 2, msg);
        // Both firm DC sessions should have the message
        assertThat(dispatcher.allSessions().get(0).queue().poll()).isNotNull();
        assertThat(dispatcher.allSessions().get(1).queue().poll()).isNotNull();
    }

    @Test
    void should_deduplicate_whenSelfTrade_sameFirm() {
        dispatcher.register(sid("DC1", "MARKET"), 1);
        Message msg = stubMessage();
        // same firm
        dispatcher.fanOut(1, 1, msg);
        // Should only be offered once
        assertThat(dispatcher.allSessions().get(0).queue().poll()).isNotNull();
        assertThat(dispatcher.allSessions().get(0).queue().poll()).isNull();
    }

    @Test
    void should_notSendToUnregisteredFirm() {
        dispatcher.register(sid("DC1", "MARKET"), 1);
        // firm 2 not registered
        dispatcher.fanOut(2, 2, stubMessage());
        assertThat(dispatcher.allSessions().get(0).queue().poll()).isNull();
    }

    @Test
    void should_notSendToDisconnectedSession_afterUnregister() {
        SessionID id = sid("DC1", "MARKET");
        dispatcher.register(id, 1);
        dispatcher.unregister(id, 1);
        dispatcher.fanOut(1, 1, stubMessage());
        // No sessions left
        assertThat(dispatcher.allSessions()).isEmpty();
    }

    @Test
    void should_sendToAllDcSessions_whenFirmHasMultipleSessions() {
        dispatcher.register(sid("DC1", "MARKET"), 1);
        // same firm
        dispatcher.register(sid("DC2", "MARKET"), 1);
        dispatcher.fanOut(1, 1, stubMessage());
        assertThat(dispatcher.allSessions().get(0).queue().poll()).isNotNull();
        assertThat(dispatcher.allSessions().get(1).queue().poll()).isNotNull();
    }

    @Test
    void should_allSessions_reflectCurrentConnectedState() {
        dispatcher.register(sid("DC1", "MARKET"), 1);
        dispatcher.register(sid("DC2", "MARKET"), 2);
        assertThat(dispatcher.allSessions()).hasSize(2);
        dispatcher.unregister(sid("DC1", "MARKET"), 1);
        assertThat(dispatcher.allSessions()).hasSize(1);
    }

    @Test
    void should_notSendToWrongFirm() {
        dispatcher.register(sid("DC1", "MARKET"), 1);
        dispatcher.register(sid("DC2", "MARKET"), 2);
        // only firm 1
        dispatcher.fanOut(1, 1, stubMessage());
        // Only firm 1's DC session should get it
        assertThat(dispatcher.allSessions().get(0).queue().poll()).isNotNull();
        assertThat(dispatcher.allSessions().get(1).queue().poll()).isNull();
    }

    @Test
    void should_handleNegativeFirmId_asNoFirmAssociated() {
        dispatcher.register(sid("DC1", "MARKET"), 1);
        dispatcher.fanOut(1, -1, stubMessage());
        // Only aggressor firm 1 gets the report; passive firm -1 is skipped (not > 0)
        assertThat(dispatcher.allSessions().get(0).queue().poll()).isNotNull();
    }

    @Test
    void should_returnNonBlockingAfterOffer() {
        dispatcher.register(sid("DC1", "MARKET"), 1);
        // Just verify it completes without blocking
        dispatcher.fanOut(1, 1, stubMessage());
    }
}
