package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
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
import com.soliscode.market.api.features.MarketFeatureSet;

import quickfix.Message;
import quickfix.SessionID;
import quickfix.UnsupportedMessageType;
import quickfix.field.MsgType;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Verifies that `SessionHandler.onMessage` throws
/// `UnsupportedMessageType` for any application MsgType other than
/// `D`, `F`, or `G`. The QFJ acceptor will then emit a
/// `BusinessMessageReject` (35=j) per FIX 4.4 to the sending session.
///
/// Covers AC-FS-NN — see
/// `docs/system-design/features/005-fix-session/requirements.md`.
@Tag("unit")
class SessionHandlerUnsupportedMsgTypeTest {

    private SessionHandler handler;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER, 0, 0, false, null, 0, 0,
                        false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        InMemoryMembershipService membershipService = new InMemoryMembershipService();

        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);

        OrderContextStore orderContextStore = new OrderContextStore();

        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, sessionRegistry,
                new KillSwitchRegistry(),
                membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        FIXTranslator translator = new FIXTranslator(
                instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator,
                new StubMatchingCommandFactory());

        RecordingTransport transport = new RecordingTransport();
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[]{transport};
        SessionDispatcher sessionDispatcher = new SessionDispatcher(shards, new int[]{0});

        SessionID fixSessionId = new SessionID("FIX.4.4", "SENDER", "TARGET");
        handler = SessionHandler.builder()
                .sessionId(1)
                .fixSessionId(fixSessionId)
                .translator(translator)
                .sessionDispatcher(sessionDispatcher)
                .orderContextStore(orderContextStore)
                .bestPriceCache(new BestPriceCache(16))
                .sessionTransport(transport)
                .featureSet(MarketFeatureSet.empty())
                // Trivial factory — test does not exercise 35=q.
                .cancelAllCommandFactory(sid -> null)
                .build();
    }

    private static Message msgWithType(final String msgType) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, msgType);
        return msg;
    }

    @Test
    void multilegOrderRouted_isCatalogRejectNotThrown() throws Exception {
        // 35=AB (NewOrderMultileg) is now routed through the Feature 034
        // catalog gate. With MarketFeatureSet.empty() the multi-leg
        // feature is disabled, so the handler emits a
        // BusinessMessageReject (35=j) directly via Session.sendToTarget
        // rather than throwing UnsupportedMessageType. The session-layer
        // QFJ stack is initialised in the test bootstrap, so the send
        // call succeeds (or silently no-ops if QFJ has no live session
        // by this CompID); either way `onMessage` does not throw.
        Message msg = msgWithType("AB");
        assertThatCode(() -> handler.onMessage(msg, 0, "SENDER"))
                .doesNotThrowAnyException();
    }

    @Test
    void unknownMsgType_throwsUnsupportedMessageType() throws Exception {
        // 35=ZZ is not in the catalog map — falls through to the FIX
        // baseline UnsupportedMessageType path, which causes QFJ to emit
        // a BusinessMessageReject (35=j) per FIX 4.4.
        Message msg = msgWithType("ZZ");
        assertThatThrownBy(() -> handler.onMessage(msg, 0, "SENDER"))
                .isInstanceOf(UnsupportedMessageType.class);
    }

    @Test
    void quoteRequest_isCatalogRejectNotThrown() throws Exception {
        // 35=R (QuoteRequest) is now catalog-gated (QuoteFeature.RFQ).
        // With MarketFeatureSet.empty() it is disabled; the gate emits
        // BusinessMessageReject directly without throwing.
        Message msg = msgWithType("R");
        assertThatCode(() -> handler.onMessage(msg, 0, "SENDER"))
                .doesNotThrowAnyException();
    }

    @Test
    void massActionOnOrderEntryPort_catalogDisabled_isCatalogRejectNotThrown() throws Exception {
        // 35=CA (OrderMassActionRequest) is catalog-gated
        // (MassOpFeature.MASS_ACTION). The handler under test uses
        // `MarketFeatureSet.empty()` so MASS_ACTION is DISABLED. Per
        // T-0042, the catalog-disabled path produces
        // `BusinessRejectReason=3 (UnsupportedMessageType)` (the
        // venue itself does not accept the MsgType). The handler
        // emits the reject without throwing.
        Message msg = msgWithType("CA");
        assertThatCode(() -> handler.onMessage(msg, 0, "SENDER"))
                .doesNotThrowAnyException();
    }

    @Test
    void newOrderSingle_doesNotThrow() throws Exception {
        Message msg = msgWithType("D");

        // D is dispatched to handleNewOrder; the message lacks required fields
        // and the dispatch will internally produce a rejection, but no
        // UnsupportedMessageType should be thrown out of onMessage().
        assertThatCode(() -> handler.onMessage(msg, 0, "SENDER"))
                .doesNotThrowAnyException();
    }

    @Test
    void cancelRequest_doesNotThrow() throws Exception {
        Message msg = msgWithType("F");
        assertThatCode(() -> handler.onMessage(msg, 0, "SENDER"))
                .doesNotThrowAnyException();
    }

    @Test
    void cancelReplace_doesNotThrow() throws Exception {
        Message msg = msgWithType("G");
        assertThatCode(() -> handler.onMessage(msg, 0, "SENDER"))
                .doesNotThrowAnyException();
    }

    @Test
    void messageWithoutMsgType_isSwallowed() throws Exception {
        // No MsgType — onMessage logs a warning and returns silently
        Message msg = new Message();
        assertThatCode(() -> handler.onMessage(msg, 0, "SENDER"))
                .doesNotThrowAnyException();
    }

    // --- helper stubs ---

    private static final class RecordingTransport
            implements Transport<MatchingCommand, MatchingEvent> {
        private final List<MatchingCommand> sent = new ArrayList<>();

        @Override
        public boolean send(final MatchingCommand command) {
            sent.add(command);
            return true;
        }

        @Override public @Nullable MatchingEvent poll() {
            return null;
        }
        @Override public int drain(final Consumer<MatchingEvent> handler, final int limit) {
            return 0;
        }
        @Override public void close() {
        }
    }

    private static final class StubMatchingCommandFactory
            implements FIXTranslator.MatchingCommandFactory {
        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce,
                final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            throw new UnsupportedOperationException("not used in this test");
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            throw new UnsupportedOperationException("not used in this test");
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce,
                final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            throw new UnsupportedOperationException("not used in this test");
        }
    }
}
