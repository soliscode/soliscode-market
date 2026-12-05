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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.UnavailableRefAction;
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
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/// T-0485 (Feature 040 §6.6, Rule TS-1): an order's `NoTradingSessions (386)` group on FIX 4.4, through the
/// translator. `TradingSessionID (336)` 1 is taken; `TradingSessionSubID (625)` 2 makes the order an
/// at-the-opening one and 4 an at-the-close one, with a time in force of Day or the auction's own; every other
/// value, and every other shape of the group, is refused with `OrdRejReason` 11.
@Tag("unit")
class ArtioFixTranslatorTradingSessionTest {

    private static final int FUTURE = 1;
    private static final int EQUITY = 2;
    private static final long FUTURE_MULTIPLIER = 50L;
    private static final String AAPL = "35=D|21=1|55=AAPL|54=1|";
    private static final String DAY_LIMIT = "11=L|38=100|40=2|44=150|";

    @SuppressWarnings("NullAway")
    private ArtioFixTranslator translator;
    @SuppressWarnings("NullAway")
    private OrderContextStore store;
    private final SessionTradingStateCache states = new SessionTradingStateCache();
    private final List<String> rejections = new ArrayList<>();
    private final List<Integer> codes = new ArrayList<>();
    private final List<String> accepted = new ArrayList<>();
    private long orderId;

    @BeforeEach
    void setUp() {
        setUp(-1L);
    }

    private void setUp(final long maxOrderNotional) {
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(new Instrument(FUTURE, "ESZ6", PriceScale.parse("0.25"),
                PriceScale.parse("1"), PriceScale.parse("10000"), 1, 0, TradingMode.BOTH, 0, 0, false, null, 0, 0,
                false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        instruments.applyInstrumentCreated(new Instrument(EQUITY, "AAPL", PriceScale.parse("0.01"),
                PriceScale.parse("1"), PriceScale.parse("1000"), 1, 0, TradingMode.BOTH, 0, 0, false, null, 0, 0,
                false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        InMemoryMembershipService membership = new InMemoryMembershipService();
        membership.applyFirmCreated(new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);
        membership.applyAccountCreated(new Account(1, 1, "ACCT1", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);
        SessionRegistry sessions = new SessionRegistry();
        sessions.register(new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 0, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        sessions.bindSessionId(1, Objects.requireNonNull(sessions.get("MARKET", "CLIENT1")));
        MarketStateManager msm = new MarketStateManager();
        msm.open();
        states.setState(FUTURE, TradingState.CONTINUOUS);
        states.setState(EQUITY, TradingState.CONTINUOUS);
        PreTradeValidator validator = new PreTradeValidator(instruments, new LastTradePriceCache(16),
                new BestPriceCache(16), msm, states, sessions, new KillSwitchRegistry(), membership,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                null, null, null, null, limits(maxOrderNotional), Long.MAX_VALUE, Long.MAX_VALUE,
                Integer.MAX_VALUE);
        validator.setNotionalBasisLookup(new EffectiveConfigLookup() {
            @Override
            public <T> @Nullable T effectiveValue(final int instrumentId, final GroupableField<T> field) {
                return null;
            }

            @Override
            public NotionalBasis notionalBasis(final int instrumentId) {
                return instrumentId == FUTURE ? new NotionalBasis(PriceBasis.PER_UNIT, FUTURE_MULTIPLIER)
                        : NotionalBasis.DEFAULT;
            }
        });
        validator.setPegConfig(new PegConfig(true, Set.of(PegType.MID_PEG.wireValue()), OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD, NonContPhaseAction.HOLD_DORMANT, 8));
        store = new OrderContextStore();
        translator = new ArtioFixTranslator(instruments, membership, sessions, store, validator,
                new CapturingFactory(), new MarketFeatureSet(EnumSet.allOf(OrderTypeFeature.class),
                        EnumSet.allOf(TifFeature.class), EnumSet.of(SideFeature.BUY, SideFeature.SELL),
                        EnumSet.allOf(PegTypeFeature.class), EnumSet.allOf(ExecInstFeature.class),
                        EnumSet.noneOf(MassOpFeature.class), EnumSet.noneOf(QuoteFeature.class),
                        EnumSet.noneOf(CrossMultilegFeature.class), EnumSet.noneOf(PostTradeFeature.class),
                        EnumSet.noneOf(MarketDataFeature.class), EnumSet.noneOf(PreTradeFeature.class),
                        EnumSet.noneOf(SessionLayerFeature.class), EnumSet.noneOf(AuxChannelFeature.class)));
    }

    private static LimitResolver limits(final long maxOrderNotional) {
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, -1, -1, -1, maxOrderNotional);
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        for (final LimitType type : LimitType.values()) {
            svc.applyReplayed(Objects.requireNonNull(RiskKeys.BY_LIMIT_TYPE.get(type)), config.limitFor(type));
        }
        return new LimitResolver(svc);
    }

    // ------------------------------------------------------------- supported

    @Test
    @DisplayName("without the group an order is as before")
    void withoutTheGroupAnOrderIsAsBefore() {
        assertThat(raw(AAPL + DAY_LIMIT)).as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("tif0/type0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"386=1|336=1|", "386=01|336=1|", "386=0|", "386=1|336=1|59=0|", "386=1|336=1|59=1|"})
    @DisplayName("session 1 alone, and an empty group, change nothing")
    void sessionOneAloneChangesNothing(final String fields) {
        assertThat(raw(AAPL + DAY_LIMIT + fields)).as("%s", rejections).isNotNull();
        assertThat(accepted).hasSize(1);
        assertThat(accepted.get(0)).isEqualTo(fields.contains("59=1") ? "tif1/type0" : "tif0/type0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"386=1|336=1|625=2|", "386=1|625=2|", "386=1|336=1|625=2|59=0|",
        "386=1|625=2|59=2|"})
    @DisplayName("625=2 makes a Day or at-the-opening limit order a limit-on-open, in pre-open")
    void subSessionTwoIsAtTheOpening(final String fields) {
        states.setState(EQUITY, TradingState.PRE_OPEN);
        assertThat(raw(AAPL + DAY_LIMIT + fields)).as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("tif2/type7");
    }

    @ParameterizedTest
    @ValueSource(strings = {"386=1|336=1|625=4|", "386=1|625=4|", "386=1|625=4|59=0|", "386=1|625=4|59=5|"})
    @DisplayName("625=4 makes a Day or at-the-close limit order a limit-on-close, in pre-close")
    void subSessionFourIsAtTheClose(final String fields) {
        states.setState(EQUITY, TradingState.PRE_CLOSE);
        assertThat(raw(AAPL + DAY_LIMIT + fields)).as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("tif5/type9");
    }

    @Test
    @DisplayName("625=2 and 4 make a market order a market-on-open and a market-on-close")
    void marketOrdersBecomeMooAndMoc() {
        states.setState(EQUITY, TradingState.PRE_OPEN);
        assertThat(raw(AAPL + "11=M1|38=100|40=1|386=1|625=2|")).as("%s", rejections).isNotNull();
        states.setState(EQUITY, TradingState.PRE_CLOSE);
        assertThat(raw(AAPL + "11=M2|38=100|40=1|386=1|625=4|")).as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("tif2/type6", "tif5/type8");
    }

    @Test
    @DisplayName("an order for the closing auction is refused in continuous trading, as an at-the-close order is")
    void anAuctionOrderKeepsToItsPhases() {
        assertThat(raw(AAPL + DAY_LIMIT + "386=1|625=4|")).isNull();
        assertThat(raw(AAPL + DAY_LIMIT + "59=5|")).isNull();
        assertThat(rejections).hasSize(2);
        assertThat(rejections.get(0)).isEqualTo(rejections.get(1));
        assertThat(accepted).as("it never trades in continuous trading").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"40=3|99=149|", "40=4|44=150|99=149|"})
    @DisplayName("stop and stop-limit orders are refused with 625=2, as with an auction time in force")
    void nonAuctionOrderTypesAreRefused(final String fields) {
        states.setState(EQUITY, TradingState.PRE_OPEN);
        assertThat(raw(AAPL + "11=S1|38=100|" + fields + "386=1|625=2|")).isNull();
        assertThat(raw(AAPL + "11=S2|38=100|" + fields + "59=2|")).isNull();
        assertThat(rejections).hasSize(2);
        assertThat(rejections.get(0)).isEqualTo(rejections.get(1));
        assertThat(accepted).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"40=P|44=150|1094=2|", "40=2|44=150|1094=2|"})
    @DisplayName("625=2 and 4 are refused on both forms of pegged order (#582)")
    void peggedOrdersAreRefused(final String fields) {
        states.setState(EQUITY, TradingState.PRE_OPEN);
        assertThat(raw(AAPL + "11=P1|38=100|" + fields + "386=1|625=2|")).isNull();
        assertThat(raw(AAPL + "11=P2|38=100|" + fields + "386=1|625=4|")).isNull();
        assertThat(rejections).containsExactly(
                "ORDER:TradingSessionSubID (625) 2 does not apply to a pegged order",
                "ORDER:TradingSessionSubID (625) 4 does not apply to a pegged order");
        assertThat(codes).containsExactly(11, 11);
        assertThat(accepted).isEmpty();
    }

    @Test
    @DisplayName("an execution instruction goes with 625=2 as it goes with an at-the-opening order")
    void anInstructionGoesWithTheAuction() {
        states.setState(EQUITY, TradingState.PRE_OPEN);
        assertThat(raw(AAPL + "11=I1|38=100|40=2|44=150|18=G|386=1|625=2|")).as("%s", rejections).isNotNull();
        assertThat(raw(AAPL + "11=I2|38=100|40=2|44=150|18=G|59=2|")).as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("tif2/type7", "tif2/type7");
    }

    // ------------------------------------------------------------- refused

    @ParameterizedTest
    @ValueSource(strings = {"2", "3", "4", "5", "6", "7", "01", "DAY", "", "1 "})
    @DisplayName("a session other than 1 is refused with OrdRejReason 11")
    void anotherSessionIsRefused(final String value) {
        assertThat(raw(AAPL + DAY_LIMIT + "386=1|336=" + value + "|")).isNull();
        assertThat(rejections).containsExactly(
                "ORDER:Unsupported TradingSessionID (336) value " + value + "; the venue's session is 1");
        assertThat(codes).containsExactly(11);
        assertThat(accepted).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "3", "5", "6", "7", "8", "9", "10", "11", "12", "13", "02", "", "x"})
    @DisplayName("a sub-session other than 2 and 4, continuous included, is refused with OrdRejReason 11")
    void anotherSubSessionIsRefused(final String value) {
        assertThat(raw(AAPL + DAY_LIMIT + "386=1|336=1|625=" + value + "|")).isNull();
        assertThat(rejections).containsExactly("ORDER:Unsupported TradingSessionSubID (625) value " + value);
        assertThat(codes).containsExactly(11);
        assertThat(accepted).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"2;1;Good Till Cancel", "2;3;Immediate or Cancel", "2;4;Fill or Kill",
        "2;5;At the Close", "4;1;Good Till Cancel", "4;3;Immediate or Cancel", "4;4;Fill or Kill",
        "4;2;At the Opening", "2;6;Good Till Date", "4;6;Good Till Date"})
    @DisplayName("a sub-session whose auction does not fit the time in force is refused")
    void aSubSessionThatDoesNotFitTheTimeInForceIsRefused(final String spec) {
        String[] p = spec.split(";");
        String gtd = p[1].equals("6") ? "432=20991231|" : "";
        assertThat(raw(AAPL + DAY_LIMIT + "59=" + p[1] + "|" + gtd + "386=1|625=" + p[0] + "|")).isNull();
        assertThat(rejections).containsExactly(
                "ORDER:TradingSessionSubID (625) " + p[0] + " does not fit TimeInForce (59) " + p[2]);
        assertThat(codes).containsExactly(11);
        assertThat(accepted).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"386=2|336=1|336=1|", "386=2|625=2|625=4|", "386=1|336=1|625=2|336=1|",
        "336=1|", "625=2|", "386=1|", "386=0|336=1|", "386=x|336=1|", "386=|336=1|", "386=1|386=1|336=1|",
        "386=1000|336=1|", "386=2|336=1|", "625=4|386=1|", "336=1|386=1|", "386=1|1=ACCT1|336=1|",
        "386=1|336=1|1=ACCT1|625=4|", "386=1|625=4|336=1|"})
    @DisplayName("every other shape of the group, a field out of place included, is refused with OrdRejReason 11")
    void everyOtherShapeIsRefused(final String fields) {
        assertThat(raw(AAPL + DAY_LIMIT + fields)).isNull();
        assertThat(rejections).containsExactly("ORDER:" + OrderTradingSessions.SHAPE_REFUSAL);
        assertThat(codes).containsExactly(11);
        assertThat(accepted).isEmpty();
    }

    @Test
    @DisplayName("a long value is cut, never to a supported one")
    void aLongValueIsNeverCutToASupportedOne() {
        assertThat(raw(AAPL + DAY_LIMIT + "386=1|336=1" + "x".repeat(40) + "|")).isNull();
        assertThat(raw(AAPL + DAY_LIMIT + "386=1|625=4" + "0".repeat(40) + "|")).isNull();
        assertThat(rejections).hasSize(2);
        assertThat(accepted).isEmpty();
    }

    // ------------------------------------------------------------- replaces

    @Test
    @DisplayName("a replace's 625 does what its 59 does: a replace that leaves an order OPG is refused either way")
    void aReplacesSubSessionDoesWhatItsTimeInForceDoes() {
        states.setState(EQUITY, TradingState.PRE_OPEN);
        assertThat(raw(AAPL + "11=D1|38=100|40=2|44=150|")).as("%s", rejections).isNotNull();
        assertThat(raw(AAPL + "11=O1|38=100|40=2|44=150|386=1|625=2|")).as("%s", rejections).isNotNull();
        assertThat(raw(AAPL + "11=O2|38=100|40=2|44=150|59=2|")).as("%s", rejections).isNotNull();
        String body = "21=1|55=AAPL|54=1|38=100|40=2|44=151|";
        // A Day order made OPG (#581), and an OPG order kept OPG, by 625 and by 59: refused alike.
        assertThat(rawReplace("41=D1|11=D2|" + body + "386=1|625=2|")).isNull();
        assertThat(rawReplace("41=D1|11=D3|" + body + "59=2|")).isNull();
        assertThat(rawReplace("41=O1|11=O3|" + body)).isNull();
        assertThat(rawReplace("41=O2|11=O4|" + body)).isNull();
        assertThat(rawReplace("41=O1|11=O5|" + body + "386=1|336=1|625=2|")).isNull();
        assertThat(rejections).hasSize(5).containsOnly(
                "CANCEL:" + OeCodes.CXL_REJ_OTHER + ":Incoherent OrdType/TIF combination");
        // 59=0 makes either a Day order, as today.
        assertThat(rawReplace("41=O1|11=O6|" + body + "59=0|")).as("%s", rejections).isNotNull();
        assertThat(rawReplace("41=O2|11=O7|" + body + "59=0|")).as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("tif0/type0", "tif2/type7", "tif2/type7", "tif0/type0", "tif0/type0");
    }

    @Test
    @DisplayName("a replace with session 1 alone is taken, as the same replace without the group")
    void aReplaceWithSessionOneIsTaken() {
        assertThat(raw(AAPL + "11=G1|38=100|40=2|44=150|")).as("%s", rejections).isNotNull();
        assertThat(rawReplace("41=G1|11=G2|21=1|55=AAPL|54=1|38=100|40=2|44=151|386=1|336=1|"))
                .as("%s", rejections).isNotNull();
        assertThat(raw(AAPL + "11=G3|38=100|40=2|44=150|")).as("%s", rejections).isNotNull();
        assertThat(rawReplace("41=G3|11=G4|21=1|55=AAPL|54=1|38=100|40=2|44=152|59=0|386=1|336=1|"))
                .as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("tif0/type0", "tif0/type0", "tif0/type0", "tif0/type0");
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("the risk check values an order with 625=4 as it values the same order at the close")
    void theRiskCheckValuesTheOrderByWhatItMeans() {
        // 100 shares at 150 is 15,000; the limit, in currency x 10^4, is just below, then exactly it.
        setUp(14_999L * 10_000L);
        states.setState(EQUITY, TradingState.PRE_CLOSE);
        assertThat(raw(AAPL + "11=K1|38=100|40=2|44=150|386=1|625=4|")).isNull();
        assertThat(raw(AAPL + "11=K2|38=100|40=2|44=150|59=5|")).isNull();
        assertThat(rejections).containsExactly("ORDER:" + PreTradeValidator.ORDER_NOTIONAL_EXCEEDED,
                "ORDER:" + PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
        rejections.clear();
        setUp(15_000L * 10_000L);
        states.setState(EQUITY, TradingState.PRE_CLOSE);
        assertThat(raw(AAPL + "11=K3|38=100|40=2|44=150|386=1|625=4|")).as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("tif5/type9");
    }

    @Test
    @DisplayName("a refused replace leaves the order as it was")
    void aRefusedReplaceLeavesTheOrderAsItWas() {
        states.setState(EQUITY, TradingState.PRE_OPEN);
        assertThat(raw(AAPL + "11=Q1|38=100|40=2|44=150|386=1|625=2|")).as("%s", rejections).isNotNull();
        long id = orderId;
        assertThat(rawReplace("41=Q1|11=Q2|21=1|55=AAPL|54=1|38=100|40=2|44=151|386=1|625=4|")).isNull();
        assertThat(rawReplace("41=Q1|11=Q3|21=1|55=AAPL|54=1|38=100|40=2|44=151|386=1|336=2|")).isNull();
        assertThat(rawReplace("41=Q1|11=Q4|21=1|55=AAPL|54=1|38=100|40=2|44=151|386=2|625=2|625=2|")).isNull();
        assertThat(rejections).containsExactly(
                "CANCEL:" + OeCodes.CXL_REJ_OTHER + ":TradingSessionSubID (625) 4 does not fit TimeInForce (59) "
                        + "At the Opening",
                "CANCEL:" + OeCodes.CXL_REJ_OTHER + ":Unsupported TradingSessionID (336) value 2; the venue's "
                        + "session is 1",
                "CANCEL:" + OeCodes.CXL_REJ_OTHER + ":" + OrderTradingSessions.SHAPE_REFUSAL);
        MutableOrderContext order = Objects.requireNonNull(store.get(id));
        assertThat(order.clOrdId()).isEqualTo("Q1");
        assertThat(order.timeInForce()).isEqualTo(2);
        assertThat(accepted).containsExactly("tif2/type7");
    }

    // ------------------------------------------------------------- helpers

    /// A FIX 4.4 message from its body's fields, `|` between them.
    private @Nullable MatchingCommand raw(final String fields) {
        orderId++;
        String body = (fields + "60=20260101-00:00:00.000|").replace('|', '\u0001');
        byte[] bytes = ("8=FIX.4.4\u00019=" + body.length() + "\u0001" + body + "10=000\u0001")
                .getBytes(StandardCharsets.US_ASCII);
        return translator.translateNewOrder(new UnsafeBuffer(bytes), 0, bytes.length, 1, orderId, 1, "CLIENT1", 0,
                null, callback());
    }

    /// A FIX 4.4 `OrderCancelReplaceRequest` from its body's fields, `|` between them.
    private @Nullable MatchingCommand rawReplace(final String fields) {
        String body = ("35=G|" + fields + "60=20260101-00:00:00.000|").replace('|', '\u0001');
        byte[] bytes = ("8=FIX.4.4\u00019=" + body.length() + "\u0001" + body + "10=000\u0001")
                .getBytes(StandardCharsets.US_ASCII);
        return translator.translateCancelReplace(new UnsafeBuffer(bytes), 0, bytes.length, 1, 1, "CLIENT1", 0, null,
                callback());
    }

    private ArtioFixTranslator.RejectionCallback callback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final long id, final String reason) {
                rejections.add("ORDER:" + reason);
            }

            @Override
            public void rejectOrderWithReason(final long id, final int ordRejReason, final String reason) {
                codes.add(ordRejReason);
                rejections.add("ORDER:" + reason);
            }

            @Override
            public void rejectCancel(final String reason) {
                rejections.add("CANCEL:" + reason);
            }

            @Override
            public void rejectCancel(final int cxlRejReason, final @Nullable MutableOrderContext order,
                                     final String reason) {
                rejections.add("CANCEL:" + cxlRejReason + ":" + reason);
            }

            @Override
            public void rejectQuote(final String quoteReqId, final @Nullable String quoteId, final int quoteStatus,
                                    final String reason) {
                rejections.add("QUOTE:" + quoteReqId + ":" + quoteId + ":" + reason);
            }
        };
    }

    /// Notes each order it is asked to build: its time in force (the venue's number) and its order type.
    private final class CapturingFactory implements ArtioFixTranslator.MatchingCommandFactory {
        private final MatchingCommand built = mock(MatchingCommand.class);

        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long id,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            accepted.add("tif" + timeInForce + "/type" + orderType);
            return built;
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long id) {
            return built;
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long id,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            accepted.add("tif" + timeInForce + "/type" + orderType);
            return built;
        }
    }
}
