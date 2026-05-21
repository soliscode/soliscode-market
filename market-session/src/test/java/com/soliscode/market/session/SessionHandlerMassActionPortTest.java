package com.soliscode.market.session;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InMemoryInstrumentService;
import com.soliscode.market.api.InMemoryMembershipService;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PegTypeFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.PreTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;

import quickfix.Message;
import quickfix.SessionID;
import quickfix.field.MsgType;

import static org.assertj.core.api.Assertions.assertThatCode;

/// T-0042 — verifies the per-session authorisation reject path for
/// `OrderMassActionRequest (35=CA)` arriving on an order-entry session
/// when the venue catalog ENABLES `MASS_ACTION`. Expected behaviour:
/// the handler routes through the new `BusinessRejectReason=6
/// (Application Not Available)` path instead of the
/// catalog-disabled `BusinessRejectReason=3` path.
///
/// The catalog-disabled-`MASS_ACTION` case (rejected with
/// `BusinessRejectReason=3` per the existing Feature 034 gate) is
/// covered by [SessionHandlerUnsupportedMsgTypeTest].
@Tag("unit")
class SessionHandlerMassActionPortTest {

    private SessionHandler handler;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER, 0, 0,
                        false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        InMemoryMembershipService membershipService = new InMemoryMembershipService();
        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1,
                Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);

        OrderContextStore orderContextStore = new OrderContextStore();

        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, sessionRegistry,
                new KillSwitchRegistry(), membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        FIXTranslator translator = new FIXTranslator(
                instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator,
                new StubMatchingCommandFactory());

        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[]{
                new NoopTransport()};
        SessionDispatcher sessionDispatcher = new SessionDispatcher(shards, new int[]{0});

        // Catalog with MASS_ACTION ENABLED — venue accepts CA, but it
        // belongs on the admin port. The order-entry handler must
        // emit BusinessRejectReason=6 per T-0042.
        MarketFeatureSet featureSet = new MarketFeatureSet(
                EnumSet.of(OrderTypeFeature.LIMIT),
                EnumSet.noneOf(TifFeature.class),
                EnumSet.noneOf(SideFeature.class),
                EnumSet.noneOf(PegTypeFeature.class),
                EnumSet.noneOf(ExecInstFeature.class),
                EnumSet.of(MassOpFeature.MASS_ACTION),
                EnumSet.noneOf(QuoteFeature.class),
                EnumSet.noneOf(CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.noneOf(MarketDataFeature.class),
                EnumSet.noneOf(PreTradeFeature.class),
                EnumSet.noneOf(SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class));

        SessionID fixSessionId = new SessionID("FIX.4.4", "SENDER", "TARGET");
        handler = SessionHandler.builder()
                .sessionId(1)
                .fixSessionId(fixSessionId)
                .translator(translator)
                .sessionDispatcher(sessionDispatcher)
                .orderContextStore(orderContextStore)
                .bestPriceCache(new BestPriceCache(16))
                .sessionTransport(new NoopTransport())
                .featureSet(featureSet)
                .cancelAllCommandFactory(sid -> null)
                .build();
    }

    @Test
    void massActionOnOrderEntryPort_catalogEnabled_doesNotThrow() throws Exception {
        // 35=CA arriving on the order-entry port with MASS_ACTION
        // enabled in the catalog → the handler routes through the
        // BusinessRejectReason=6 (Application Not Available) path.
        // The reject is sent via Session.sendToTarget which is a no-op
        // in this test (no live QFJ session); what we verify is that
        // `onMessage` does not throw `UnsupportedMessageType` (which
        // would propagate up to QFJ as the wrong reject-reason code).
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "CA");
        assertThatCode(() -> handler.onMessage(msg, 0, "SENDER"))
                .doesNotThrowAnyException();
    }

    private static final class NoopTransport
            implements Transport<MatchingCommand, MatchingEvent> {
        @Override public boolean send(final MatchingCommand command) { return true; }
        @Override public @Nullable MatchingEvent poll() { return null; }
        @Override public int drain(final Consumer<MatchingEvent> handler, final int limit) { return 0; }
        @Override public void close() {}
    }
}
