package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InMemoryInstrumentService;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;

import quickfix.Message;
import quickfix.SessionID;
import quickfix.field.MsgType;
import quickfix.field.SecurityStatusReqID;
import quickfix.field.SubscriptionRequestType;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SecurityStatusRequestHandlerTest {

    private static final SessionID SESSION =
            new SessionID("FIX.4.4", "MARKET", "CLIENT");

    private SessionTradingStateCache cache;
    private InMemoryInstrumentService instruments;
    private List<SessionID> loggedIn;
    private List<SessionID> captured;
    private SecurityStatusBroadcaster broadcaster;
    private SecurityStatusRequestHandler handler;

    @BeforeEach
    void setUp() {
        cache = new SessionTradingStateCache();
        instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(
                new Instrument(7, "INST-7", 100L, 0L, 0L, 1L, 0L,
                        TradingMode.ORDER, 0L, 0L, false, null, 0, 0L,
                        false, false, "DEFAULT", 0L, 0L),
                Principal.SYSTEM);
        loggedIn = new ArrayList<>();
        loggedIn.add(SESSION);
        captured = new ArrayList<>();
        MarketFeatureSet features = new MarketFeatureSet(
                null, null, null, null, null, null, null, null, null,
                EnumSet.of(MarketDataFeature.SECURITY_STATUS),
                null, null, null);
        broadcaster = new SecurityStatusBroadcaster(
                cache, instruments, () -> loggedIn, features,
                (msg, sid) -> { captured.add(sid); return true; });
        handler = new SecurityStatusRequestHandler(broadcaster, cache, instruments);
    }

    @Test
    void snapshotRequest_sendsOneStatus_andDoesNotChangeOptOut() {
        cache.setState(7, TradingState.HALTED);
        captured.clear();

        handler.onSecurityStatusRequest(
                buildRequest("INST-7", SubscriptionRequestType.SNAPSHOT), SESSION);

        assertThat(captured).containsExactly(SESSION);
        assertThat(broadcaster.isOptedOut(SESSION)).isFalse();
    }

    @Test
    void snapshotPlusUpdates_clearsOptOut_andSendsSnapshot() {
        broadcaster.setOptOut(SESSION, true);
        assertThat(broadcaster.isOptedOut(SESSION)).isTrue();

        handler.onSecurityStatusRequest(
                buildRequest("INST-7", SubscriptionRequestType.SNAPSHOT_UPDATES), SESSION);

        assertThat(broadcaster.isOptedOut(SESSION)).isFalse();
        assertThat(captured).containsExactly(SESSION);
    }

    @Test
    void disableSubscription_setsOptOut_andSendsNothing() {
        handler.onSecurityStatusRequest(
                buildRequest("INST-7",
                        SubscriptionRequestType.DISABLE_PREVIOUS_SNAPSHOT_UPDATE_REQUEST),
                SESSION);

        assertThat(broadcaster.isOptedOut(SESSION)).isTrue();
        assertThat(captured).isEmpty();
    }

    @Test
    void unknownSymbol_isIgnored() {
        handler.onSecurityStatusRequest(
                buildRequest("MISSING", SubscriptionRequestType.SNAPSHOT), SESSION);

        assertThat(captured).isEmpty();
        assertThat(broadcaster.isOptedOut(SESSION)).isFalse();
    }

    @Test
    void missingSubscriptionRequestType_isIgnored() {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "e");
        msg.setString(SecurityStatusReqID.FIELD, "REQ-1");
        msg.setString(Symbol.FIELD, "INST-7");

        handler.onSecurityStatusRequest(msg, SESSION);

        assertThat(captured).isEmpty();
        assertThat(broadcaster.isOptedOut(SESSION)).isFalse();
    }

    private static Message buildRequest(final String symbol, final char subscriptionRequestType) {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "e");
        msg.setString(SecurityStatusReqID.FIELD, "REQ-1");
        msg.setString(Symbol.FIELD, symbol);
        msg.setChar(SubscriptionRequestType.FIELD, subscriptionRequestType);
        return msg;
    }
}
