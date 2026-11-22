/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.UnavailableRefAction;
import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.features.FeatureRejectText;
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
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0425: the branches of [ArtioFixTranslator]'s NewOrderSingle and OrderCancelReplaceRequest
/// checks that the message-by-message tests leave out: OrdType, TIF, Side and PegPriceType values the
/// catalog does not enable or the venue does not know, an auction order's price, a stop-limit IOC,
/// the optional order fields carried to the command, and a replacement's instrument, OrdType,
/// expiry, DNR and ExecInst.
@Tag("unit")
class ArtioFixTranslatorBranchesTest {

    private static final String NOW = "20260101-00:00:00.000";
    private static final long FUTURE_EXPIRY = 4_102_444_800_000L; // 2100-01-01

    private final InMemoryInstrumentService instruments = new InMemoryInstrumentService();
    private final InMemoryMembershipService membership = new InMemoryMembershipService();
    private final OrderContextStore store = new OrderContextStore();
    private final CapturingFactory commands = new CapturingFactory();
    private final List<String> rejections = new ArrayList<>();
    @SuppressWarnings("NullAway")
    private PreTradeValidator validator;
    @SuppressWarnings("NullAway")
    private SessionRegistry sessions;
    private int lastLength;

    @BeforeEach
    void setUp() {
        instruments.applyInstrumentCreated(new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        instruments.applyInstrumentCreated(new Instrument(2, "UST10Y", 1, 0, 0, 1, 0, TradingMode.ORDER,
                0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0, InstrumentConfigOverrides.NONE,
                new InstrumentReference("TNOTE", "91282CJL6", SecurityIdSource.CUSIP, null, null, null, "USD")),
                Principal.SYSTEM);
        membership.applyFirmCreated(new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);
        membership.applyAccountCreated(new Account(7, 1, "ACCT7", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);
        sessions = new SessionRegistry();
        sessions.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        sessions.bindSessionId(1, Objects.requireNonNull(sessions.get("SENDER", "TARGET")));
        MarketStateManager market = new MarketStateManager();
        market.open();
        SessionTradingStateCache states = new SessionTradingStateCache();
        states.setState(1, TradingState.CONTINUOUS);
        states.setState(2, TradingState.CONTINUOUS);
        validator = new PreTradeValidator(
                instruments, new LastTradePriceCache(16), new BestPriceCache(16), market, states, sessions,
                new KillSwitchRegistry(), membership,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
        validator.setPegConfig(new PegConfig(true,
                Set.of(PegType.MID_PEG.wireValue(), PegType.BID_PEG.wireValue(), PegType.ASK_PEG.wireValue()),
                OffsetMode.ANY_OFFSET, UnavailableRefAction.ACCEPT_AND_HOLD, NonContPhaseAction.HOLD_DORMANT, 8));
    }

    // ------------------------------------------------------ NewOrderSingle

    @Test
    @DisplayName("an OrdType the venue does not know or does not enable is refused")
    void anOrdTypeTheVenueDoesNotKnowOrEnableIsRefused() {
        assertThat(newOrder(translator(), "40=Z|44=10|")).isNull();
        assertThat(newOrder(restricted(), "40=3|99=10|")).isNull();
        assertThat(rejections).containsExactly("ORDER:Unsupported OrdType value",
                "ORDER:" + FeatureRejectText.forValue(OrderTypeFeature.STOP));
    }

    @Test
    @DisplayName("an auction order's price is refused on MOO and MOC and required on LOO and LOC")
    void anAuctionOrdersPriceIsCheckedForItsType() {
        ArtioFixTranslator t = translator();
        assertThat(newOrder(t, "40=1|59=2|44=10|")).isNull();
        assertThat(newOrder(t, "40=1|59=5|44=10|")).isNull();
        assertThat(newOrder(t, "40=2|59=2|")).isNull();
        assertThat(newOrder(t, "40=2|59=5|")).isNull();
        assertThat(rejections).containsExactly("ORDER:MOO requires no Price", "ORDER:MOC requires no Price",
                "ORDER:LOO requires Price", "ORDER:LOC requires Price");
    }

    @Test
    @DisplayName("a TIF or Side the catalog does not enable, or a Side the venue does not know, is refused")
    void aTifOrSideTheCatalogDoesNotEnableIsRefused() {
        ArtioFixTranslator t = restricted();
        assertThat(newOrder(t, "40=2|44=10|59=6|432=20991231|")).isNull();
        assertThat(newOrder(t, "40=2|44=10|", "54=5|")).isNull();
        assertThat(newOrder(t, "40=2|44=10|", "54=9|")).isNull();
        assertThat(rejections).containsExactly(
                "ORDER:" + FeatureRejectText.forValue(TifFeature.GTD),
                "ORDER:" + FeatureRejectText.forValue(SideFeature.SELL_SHORT),
                "ORDER:Unsupported Side value");
    }

    @Test
    @DisplayName("a stop limit order may not be IOC")
    void aStopLimitOrderMayNotBeIoc() {
        assertThat(newOrder(translator(), "40=4|59=3|99=9|44=10|")).isNull();
        assertThat(rejections).containsExactly("ORDER:Stop orders may not be IOC or FOK");
    }

    @Test
    @DisplayName("a PegPriceType the catalog does not enable is refused")
    void aPegPriceTypeTheCatalogDoesNotEnableIsRefused() {
        assertThat(newOrder(restricted(), "40=P|1094=2|")).isNull();
        assertThat(rejections).containsExactly("ORDER:" + FeatureRejectText.forValue(PegTypeFeature.MIDPOINT));
    }

    @Test
    @DisplayName("an order's optional fields reach its context and its command")
    void anOrdersOptionalFieldsReachItsContextAndItsCommand() {
        assertThat(newOrder(translator(), "40=4|44=10|99=9|111=40|110=20|1=ACCT7|")).isNotNull();
        assertThat(rejections).isEmpty();
        Captured c = commands.last();
        assertThat(c.stopPrice()).isEqualTo(PriceScale.parse("9"));
        assertThat(c.displayQty()).isEqualTo(40L);
        assertThat(c.minQty()).isEqualTo(20L);
        assertThat(c.accountId()).isEqualTo(7);
        assertThat(c.orderType()).as("stop limit").isEqualTo(5);

        assertThat(newOrder(translator(), "40=P|44=10|1094=2|211=3|1096=11|", "54=2|", "PEG-1")).isNotNull();
        assertThat(rejections).isEmpty();
        c = commands.last();
        assertThat(c.pegType()).isEqualTo(PegType.MID_PEG.wireValue());
        assertThat(c.pegOffset()).isEqualTo(3);
        assertThat(c.pegLimitPrice()).isEqualTo(PriceScale.parse("11"));
        assertThat(Objects.requireNonNull(store.get(c.orderId())).pegType()).isEqualTo(PegType.MID_PEG.wireValue());
    }

    @Test
    @DisplayName("a primary peg takes the side's own best price")
    void aPrimaryPegTakesTheSidesOwnBestPrice() {
        assertThat(newOrder(translator(), "40=P|44=10|1094=5|", "54=1|", "PEG-B")).isNotNull();
        assertThat(commands.last().pegType()).isEqualTo(PegType.BID_PEG.wireValue());
        assertThat(newOrder(translator(), "40=P|44=10|1094=5|", "54=2|", "PEG-A")).isNotNull();
        assertThat(commands.last().pegType()).isEqualTo(PegType.ASK_PEG.wireValue());
        assertThat(rejections).isEmpty();
    }

    // ------------------------------------------- OrderCancelReplaceRequest

    @Test
    @DisplayName("a replacement naming another or an unknown instrument by SecurityID is refused")
    void aReplacementNamingAnotherInstrumentBySecurityIdIsRefused() {
        seed(10L, "ORD-10", 0, 0, 0L, 0);
        ArtioFixTranslator t = translator();
        assertThat(replace(t, "11=R-1|41=ORD-10|48=91282CJL6|22=1|54=1|40=2|38=100|44=10|")).isNull();
        assertThat(replace(t, "11=R-2|41=ORD-10|48=000000000|22=1|54=1|40=2|38=100|44=10|")).isNull();
        assertThat(rejections).containsExactly("CANCEL:Symbol mismatch",
                "CANCEL:Unknown SecurityID 000000000 (SecurityIDSource 1)");
    }

    @Test
    @DisplayName("a replacement without OrdType keeps the order's market or limit type")
    void aReplacementWithoutOrdTypeKeepsTheOrdersType() {
        seed(20L, "ORD-20", 1, 0, 0L, 0);
        seed(21L, "ORD-21", 0, 0, 0L, 0);
        ArtioFixTranslator t = translator();
        assertThat(replace(t, "11=R-20|41=ORD-20|55=AAPL|54=1|38=120|")).isNotNull();
        assertThat(commands.last().orderType()).as("market").isEqualTo(1);
        assertThat(replace(t, "11=R-21|41=ORD-21|55=AAPL|54=1|38=120|44=10|")).isNotNull();
        assertThat(commands.last().orderType()).as("limit").isEqualTo(0);
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("a replacement's optional fields reach its command")
    void aReplacementsOptionalFieldsReachItsCommand() {
        seed(30L, "ORD-30", 0, 0, 0L, 0);
        assertThat(replace(translator(), "11=R-30|41=ORD-30|55=AAPL|54=1|40=2|38=120|44=10|1=ACCT7|111=40|"
                + "110=20|211=2|1096=12|")).isNotNull();
        assertThat(rejections).isEmpty();
        Captured c = commands.last();
        assertThat(c.accountId()).isEqualTo(7);
        assertThat(c.displayQty()).isEqualTo(40L);
        assertThat(c.minQty()).isEqualTo(20L);
        assertThat(c.pegOffset()).isEqualTo(2);
        assertThat(c.pegLimitPrice()).isEqualTo(PriceScale.parse("12"));
        assertThat(Objects.requireNonNull(store.get(30L)).pegOffset()).as("applied to the order").isEqualTo(2);
    }

    @Test
    @DisplayName("a good till date replacement takes the expiry it names and otherwise keeps the order's")
    void aGoodTillDateReplacementTakesTheExpiryItNamesOrKeepsTheOrders() {
        seed(40L, "ORD-40", 0, 6, FUTURE_EXPIRY, 0);
        ArtioFixTranslator t = translator();
        assertThat(replace(t, "11=R-40|41=ORD-40|55=AAPL|54=1|40=2|38=120|44=10|")).isNotNull();
        assertThat(pendingExpiry(40L)).isEqualTo(FUTURE_EXPIRY);

        seed(41L, "ORD-41", 0, 6, FUTURE_EXPIRY, 0);
        assertThat(replace(t, "11=R-41|41=ORD-41|55=AAPL|54=1|40=2|38=120|44=10|126=20990103-14:30:00|"))
                .isNotNull();
        assertThat(pendingExpiry(41L)).isEqualTo(java.time.Instant.parse("2099-01-03T14:30:00Z").toEpochMilli());

        seed(42L, "ORD-42", 0, 6, FUTURE_EXPIRY, 0);
        assertThat(replace(t, "11=R-42|41=ORD-42|55=AAPL|54=1|40=2|38=120|44=10|432=20990105|")).isNotNull();
        assertThat(pendingExpiry(42L)).isEqualTo(java.time.LocalDate.of(2099, 1, 6)
                .atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli());

        seed(43L, "ORD-43", 0, 6, FUTURE_EXPIRY, 0);
        assertThat(replace(t, "11=R-43|41=ORD-43|55=AAPL|54=1|40=2|38=120|44=10|59=0|")).isNotNull();
        assertThat(pendingExpiry(43L)).as("a Day replacement has no expiry").isZero();
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("a DNR order may not be reduced and an unknown ExecInst flag is refused")
    void aDnrOrderMayNotBeReduced() {
        seed(50L, "ORD-50", 0, 0, 0L, ExecInstFlags.DNR);
        ArtioFixTranslator t = translator();
        assertThat(replace(t, "11=R-50|41=ORD-50|55=AAPL|54=1|40=2|38=90|44=10|")).isNull();
        assertThat(replace(t, "11=R-51|41=ORD-50|55=AAPL|54=1|40=2|38=120|44=10|18=Z|")).isNull();
        assertThat(rejections).containsExactly("CANCEL:DNR: quantity may not reduce on cancel/replace",
                "CANCEL:Unsupported ExecInst flag: Z");
    }

    // ------------------------------------------------------------- helpers

    private long pendingExpiry(final long orderId) {
        MutableOrderContext.PendingRequest request =
                Objects.requireNonNull(Objects.requireNonNull(store.get(orderId)).pendingRequest());
        return Objects.requireNonNull(request.replacement()).gtdExpireAt();
    }

    private ArtioFixTranslator translator() {
        return new ArtioFixTranslator(instruments, membership, sessions, store, validator, commands);
    }

    /// No STOP order type, no GTD, no SELL_SHORT, no peg types.
    private ArtioFixTranslator restricted() {
        MarketFeatureSet features = new MarketFeatureSet(
                EnumSet.of(OrderTypeFeature.LIMIT, OrderTypeFeature.MARKET, OrderTypeFeature.PEGGED),
                EnumSet.of(TifFeature.DAY, TifFeature.GTC, TifFeature.IOC, TifFeature.FOK),
                EnumSet.of(SideFeature.BUY, SideFeature.SELL),
                EnumSet.noneOf(PegTypeFeature.class),
                EnumSet.noneOf(ExecInstFeature.class),
                EnumSet.noneOf(MassOpFeature.class),
                EnumSet.noneOf(QuoteFeature.class),
                EnumSet.noneOf(CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.noneOf(MarketDataFeature.class),
                EnumSet.noneOf(PreTradeFeature.class),
                EnumSet.noneOf(SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class));
        return new ArtioFixTranslator(instruments, membership, sessions, store, validator, commands, features);
    }

    private void seed(final long orderId, final String clOrdId, final int orderType, final int tif,
            final long gtdExpireAt, final int execInst) {
        store.put(new MutableOrderContext(new OrderContext(orderId, clOrdId, 1, 1, 0, orderType, tif,
                orderType == 1 ? 0L : 100_000L, 100L, 0L, 0L, 0, 0, gtdExpireAt, 0L, null, 0L, (byte) 0, 0, 0L,
                execInst), "AAPL", null));
    }

    private @Nullable MatchingCommand newOrder(final ArtioFixTranslator t, final String fields) {
        return newOrder(t, fields, "54=1|");
    }

    private @Nullable MatchingCommand newOrder(final ArtioFixTranslator t, final String fields, final String side) {
        return newOrder(t, fields, side, "NOS-" + commands.next);
    }

    private @Nullable MatchingCommand newOrder(final ArtioFixTranslator t, final String fields, final String side,
            final String clOrdId) {
        long orderId = 1_000L + commands.next++;
        UnsafeBuffer b = message("35=D|11=" + clOrdId + "|21=1|55=AAPL|" + side + "38=100|" + fields
                + "60=" + NOW + "|");
        return t.translateNewOrder(b, 0, lastLength, 1, orderId, 0, "SENDER", 0, null, callback());
    }

    private @Nullable MatchingCommand replace(final ArtioFixTranslator t, final String fields) {
        UnsafeBuffer b = message("35=G|" + fields + "60=" + NOW + "|");
        return t.translateCancelReplace(b, 0, lastLength, 1, 0, "SENDER", 0, null, callback());
    }

    private UnsafeBuffer message(final String pipeDelimitedBody) {
        String body = pipeDelimitedBody.replace('|', '\u0001');
        byte[] bytes = ("8=FIX.4.4\u00019=" + body.length() + "\u0001" + body + "10=000\u0001")
                .getBytes(StandardCharsets.US_ASCII);
        lastLength = bytes.length;
        return new UnsafeBuffer(bytes);
    }

    private ArtioFixTranslator.RejectionCallback callback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }

            @Override
            public void rejectCancel(final String reason) {
                rejections.add("CANCEL:" + reason);
            }
        };
    }

    /// What the factory was given for one command.
    private record Captured(long orderId, int orderType, int accountId, long stopPrice, long displayQty,
            long minQty, byte pegType, int pegOffset, long pegLimitPrice) { }

    private static final class CapturingFactory implements ArtioFixTranslator.MatchingCommandFactory {
        private final List<Captured> captured = new ArrayList<>();
        private int next;

        Captured last() {
            return captured.get(captured.size() - 1);
        }

        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            captured.add(new Captured(orderId, orderType, accountId, stopPrice, displayQty, minQty, pegType,
                    pegOffset, pegLimitPrice));
            return command(orderId);
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            return command(orderId);
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            captured.add(new Captured(orderId, orderType, accountId, stopPrice, displayQty, minQty, pegType,
                    pegOffset, pegLimitPrice));
            return command(orderId);
        }

        private static MatchingCommand command(final long ordId) {
            return new MatchingCommand() {
                @Override public int commandType()          { return 1; }
                @Override public int sessionId()            { return 1; }
                @Override public int instrumentId()         { return 1; }
                @Override public long orderId()             { return ordId; }
                @Override public int side()                 { return 0; }
                @Override public int orderType()            { return 0; }
                @Override public int accountId()            { return 0; }
                @Override public int firmId()               { return 0; }
                @Override public long price()               { return 0; }
                @Override public long stopPrice()           { return 0; }
                @Override public long quantity()            { return 0; }
                @Override public long displayQuantity()     { return 0; }
                @Override public long minQuantity()         { return 0; }
                @Override public long receiptTimestampNs()  { return 0; }
                @Override public String clOrdId()           { return ""; }
            };
        }
    }
}
