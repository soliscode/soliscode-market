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
import org.junit.jupiter.params.provider.CsvSource;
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
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelReplaceRequestEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/// T-0482 (Feature 040 §6.4, Rule PT-1): an order's `PriceType (423)` on FIX 4.4, through the
/// translator. A bond priced as a percentage of par takes a discount, a premium or a percentage; an
/// equity priced per unit takes per unit; every other value, and one that does not fit the
/// instrument, is refused, and the order trades at the venue's price, never at the value as sent.
@Tag("unit")
class ArtioFixTranslatorPriceTypeTest {

    private static final int BOND = 1;
    private static final int EQUITY = 2;
    /// A 32nd of a point.
    private static final long BOND_TICK = PriceScale.parse("0.03125");

    @SuppressWarnings("NullAway")
    private ArtioFixTranslator translator;
    @SuppressWarnings("NullAway")
    private OrderContextStore store;
    private final SessionTradingStateCache states = new SessionTradingStateCache();
    private final List<String> rejections = new ArrayList<>();
    private final List<Integer> codes = new ArrayList<>();
    private long acceptedPrice = -1;
    private long acceptedStop = -1;
    private long orderId;

    @BeforeEach
    void setUp() {
        setUp(-1L);
    }

    private void setUp(final long maxOrderNotional) {
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(new Instrument(BOND, "UST10Y", BOND_TICK, BOND_TICK,
                PriceScale.parse("200"), 1, 0, TradingMode.BOTH, 0, 0, false, null, 0, 0, false, false, "DEFAULT",
                0, 0), Principal.SYSTEM);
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
        states.setState(BOND, TradingState.CONTINUOUS);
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
                return instrumentId == BOND ? new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 1L)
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
    @DisplayName("a discount on a bond is 100 less the discount, for the limit and the stop")
    void aDiscountIsOneHundredLessTheDiscount() {
        assertThat(newOrder(bond("D-1").priceType(4).price(5L, 1))).isNotNull();
        assertThat(acceptedPrice).isEqualTo(PriceScale.parse("99.5"));
        NewOrderSingleEncoder stopLimit = bond("D-2").priceType(4).price(5L, 1).stopPx(1L, 0);
        stopLimit.ordType('4');
        assertThat(newOrder(stopLimit)).isNotNull();
        assertThat(acceptedPrice).isEqualTo(PriceScale.parse("99.5"));
        assertThat(acceptedStop).isEqualTo(PriceScale.parse("99"));
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("a premium on a bond is 100 plus the premium")
    void aPremiumIsOneHundredPlusThePremium() {
        assertThat(newOrder(bond("P-1").priceType(5).price(25L, 2))).isNotNull();
        assertThat(acceptedPrice).isEqualTo(PriceScale.parse("100.25"));
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("a percentage on a bond and per unit on an equity are the prices as sent")
    void theInstrumentsOwnTypeIsThePriceAsSent() {
        assertThat(newOrder(bond("C-1").priceType(1).price(995L, 1))).isNotNull();
        assertThat(acceptedPrice).isEqualTo(PriceScale.parse("99.5"));
        assertThat(newOrder(equity("C-2").priceType(2).price(15025L, 2))).isNotNull();
        assertThat(acceptedPrice).isEqualTo(PriceScale.parse("150.25"));
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("without PriceType a price is the instrument's own, as before")
    void withoutPriceTypeAPriceIsTheInstrumentsOwn() {
        assertThat(newOrder(bond("C-3").price(5L, 1))).isNotNull();
        assertThat(acceptedPrice).as("0.5, not 99.5").isEqualTo(PriceScale.parse("0.5"));
    }

    @Test
    @DisplayName("a market order takes a discount and has nothing to convert")
    void aMarketOrderTakesADiscount() {
        NewOrderSingleEncoder market = bond("M-1").priceType(4);
        market.ordType('1');
        market.timeInForce('3');
        assertThat(newOrder(market)).isNotNull();
        assertThat(acceptedPrice).isZero();
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "40=2|44=0.5|59=0|;99.5;0", "40=2|44=0.5|59=1|;99.5;0", "40=2|44=0.5|59=3|;99.5;0",
        "40=2|44=0.5|59=4|;99.5;0", "40=2|44=0.5|59=6|432=20991231|;99.5;0", "40=2|44=0.5|18=G|;99.5;0",
        "40=2|44=0.5|18=6|;99.5;0", "40=2|44=0.5|18=E|;99.5;0", "40=2|44=0.5|18=F|;99.5;0",
        "40=2|44=0.5|18=d|;99.5;0", "40=3|99=1|;0;99", "40=4|44=0.5|99=1|;99.5;99", "40=1|;0;0"})
    @DisplayName("a discount goes with every order type, time in force and instruction, at its venue prices")
    void aDiscountGoesWithEveryOrderTypeTimeInForceAndInstruction(final String fields, final String price,
            final String stop) {
        assertThat(raw("35=D|11=X|21=1|55=UST10Y|54=1|38=1000|423=4|" + fields)).as("%s", rejections).isNotNull();
        assertThat(acceptedPrice).isEqualTo(PriceScale.parse(price));
        assertThat(acceptedStop).isEqualTo(PriceScale.parse(stop));
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {"40=1|59=2|;PRE_OPEN;0", "40=2|44=0.5|59=2|;PRE_OPEN;99.5",
        "40=1|59=5|;PRE_CLOSE;0", "40=2|44=0.5|59=5|;PRE_CLOSE;99.5"})
    // On this venue FIX 4.4's at-the-close is 5, and 7 is refused (fix-conformance.md; #337).
    @DisplayName("a discount goes with MOO, LOO, MOC and LOC (FIX 4.4's at-the-close is 5), in their phases")
    void aDiscountGoesWithTheAuctionOrders(final String fields, final TradingState phase, final String price) {
        states.setState(BOND, phase);
        assertThat(raw("35=D|11=A|21=1|55=UST10Y|54=1|38=1000|423=4|" + fields)).as("%s", rejections).isNotNull();
        assertThat(acceptedPrice).isEqualTo(PriceScale.parse(price));
    }

    @ParameterizedTest
    @ValueSource(strings = {"59=0|", "59=1|", "59=6|432=20991231|", "18=G|", "18=6|", "18=E|", "18=F|", "18=d|",
        ""})
    @DisplayName("a replace's discount goes with every time in force and instruction, and without OrdType")
    void aReplacesDiscountGoesWithEveryTimeInForceAndInstruction(final String fields) {
        assertThat(raw("35=D|11=Y|21=1|55=UST10Y|54=1|38=1000|40=2|44=1|423=4|" + fields)).isNotNull();
        String type = fields.isEmpty() ? "" : "40=2|";
        assertThat(rawReplace("41=Y|11=Y2|21=1|55=UST10Y|54=1|38=1000|" + type + "44=0.5|423=4|" + fields))
                .as("%s", rejections).isNotNull();
        assertThat(acceptedPrice).isEqualTo(PriceScale.parse("99.5"));
    }

    @Test
    @DisplayName("a suspended discount order is held at its venue price")
    void aSuspendedDiscountOrderIsHeldAtItsVenuePrice() {
        assertThat(raw("35=D|11=S-1|21=1|55=UST10Y|54=1|38=1000|40=2|44=0.5|423=4|18=S|")).as("held, not sent")
                .isNull();
        assertThat(rejections).isEmpty();
        assertThat(Objects.requireNonNull(store.get(orderId)).price()).isEqualTo(PriceScale.parse("99.5"));
    }

    // ------------------------------------------------------------- refused

    @Test
    @DisplayName("an empty or zero price with a discount is no price, refused as it is without one")
    void anEmptyOrZeroPriceWithADiscountIsNoPrice() {
        assertThat(raw("35=D|11=Z-1|21=1|55=UST10Y|54=1|38=1000|40=2|44=|423=4|")).isNull();
        assertThat(raw("35=D|11=Z-2|21=1|55=UST10Y|54=1|38=1000|40=2|44=0|423=5|")).isNull();
        assertThat(rejections).containsExactly("ORDER:Price required for this order type",
                "ORDER:Price required for this order type");
        assertThat(acceptedPrice).as("nothing at par").isEqualTo(-1);
        // An empty StopPx is what it is without the type: never a stop at par.
        boolean without = raw("35=D|11=Z-3|21=1|55=UST10Y|54=1|38=1000|40=3|99=|") != null;
        long stopWithout = acceptedStop;
        assertThat(raw("35=D|11=Z-4|21=1|55=UST10Y|54=1|38=1000|40=3|99=|423=4|") != null).isEqualTo(without);
        assertThat(acceptedStop).isEqualTo(stopWithout).isNotEqualTo(OrderPriceTypes.PAR);
    }

    @Test
    @DisplayName("on FIX 4.4 a repeated PriceType is refused, whatever its values")
    void aRepeatedPriceTypeIsRefused() {
        assertThat(raw("35=D|11=RP-1|21=1|55=UST10Y|54=1|38=1000|40=2|44=1|423=4|423=1|")).isNull();
        assertThat(raw("35=D|11=RP-2|21=1|55=UST10Y|54=1|38=1000|40=2|44=1|423=4|423=4|")).isNull();
        assertThat(rejections).containsExactly("ORDER:Invalid PriceType (423)", "ORDER:Invalid PriceType (423)");
        assertThat(acceptedPrice).isEqualTo(-1);
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 0, 26, 99})
    @DisplayName("every other value is refused with OrdRejReason 11, on a bond and an equity")
    void everyOtherValueIsRefused(final int value) {
        assertThat(newOrder(bond("R-" + value).priceType(value).price(5L, 1))).isNull();
        assertThat(newOrder(equity("E-" + value).priceType(value).price(100L, 0))).isNull();
        String text = "ORDER:Unsupported PriceType (423) value " + value;
        assertThat(rejections).containsExactly(text, text);
        assertThat(codes).containsExactly(11, 11);
        assertThat(acceptedPrice).as("nothing built").isEqualTo(-1);
    }

    @Test
    @DisplayName("a type that does not fit the instrument's basis is refused")
    void aTypeThatDoesNotFitTheBasisIsRefused() {
        assertThat(newOrder(bond("F-1").priceType(2).price(995L, 1))).isNull();
        for (final int type : new int[] {1, 4, 5}) {
            assertThat(newOrder(equity("F-E" + type).priceType(type).price(100L, 0))).isNull();
        }
        assertThat(rejections).containsExactly(
                "ORDER:PriceType (423) 2 does not apply to UST10Y, priced as a percentage of par",
                "ORDER:PriceType (423) 1 does not apply to AAPL, priced per unit",
                "ORDER:PriceType (423) 4 does not apply to AAPL, priced per unit",
                "ORDER:PriceType (423) 5 does not apply to AAPL, priced per unit");
        assertThat(codes).containsOnly(11);
    }

    @Test
    @DisplayName("a negative discount or premium, or a discount that leaves no price, is refused")
    void aNegativeOrTooLargeDiscountIsRefused() {
        assertThat(newOrder(bond("N-1").priceType(4).price(-5L, 1))).isNull();
        assertThat(newOrder(bond("N-2").priceType(5).price(-5L, 1))).isNull();
        assertThat(newOrder(bond("N-3").priceType(4).price(120L, 0))).isNull();
        assertThat(newOrder(bond("N-4").priceType(4).price(100L, 0))).isNull();
        assertThat(rejections).containsExactly(
                "ORDER:PriceType (423) 4 needs a discount of 0 or more; send 5 for a premium",
                "ORDER:PriceType (423) 5 needs a premium of 0 or more; send 4 for a discount",
                "ORDER:Discount 120 gives a price of -20",
                "ORDER:Discount 100 gives a price of 0");
        assertThat(codes).containsOnly(0);
    }

    @Test
    @DisplayName("a premium whose price cannot be held is refused as exceeding a limit")
    void aPremiumTooLargeIsRefused() {
        assertThat(newOrder(bond("L-1").priceType(5).price(Long.MAX_VALUE / PriceScale.UNIT - 50, 0))).isNull();
        assertThat(rejections).singleElement().asString().startsWith("ORDER:Premium ")
                .endsWith(" gives a price too large for the venue to hold");
        assertThat(codes).containsExactly(3);
    }

    @Test
    @DisplayName("a converted price off the tick is refused as any price is")
    void aConvertedPriceOffTheTickIsRefused() {
        assertThat(newOrder(bond("T-1").priceType(4).price(3L, 1))).isNull();
        assertThat(rejections).containsExactly("ORDER:Price not a multiple of tick size");
    }

    @Test
    @DisplayName("a pegged order takes no discount or premium")
    void aPeggedOrderTakesNoDiscountOrPremium() {
        NewOrderSingleEncoder peg = bond("G-1").priceType(4);
        peg.ordType('P');
        assertThat(newOrder(peg)).isNull();
        assertThat(rejections).containsExactly("ORDER:PriceType (423) 4 is not supported on a pegged order");
        assertThat(codes).containsExactly(11);
    }

    @Test
    @DisplayName("the risk check values a discount order at its venue price")
    void theRiskCheckValuesTheVenuePrice() {
        // 1,000 face at 99.5 is 995; at 0.5 it would be 5. The limit, 500, is in currency x 10^4.
        setUp(500L * 10_000L);
        assertThat(newOrder(bond("K-1").priceType(4).price(5L, 1))).isNull();
        assertThat(rejections).containsExactly("ORDER:" + PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
        rejections.clear();
        assertThat(newOrder(bond("K-2").priceType(4).price(995L, 1))).as("0.5 is 5").isNotNull();
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("on FIX 4.4 a value that is not one or two digits is refused, and never echoed")
    void aValueThatIsNotOneOrTwoDigitsIsRefused() {
        for (final String value : List.of("", "abc", "123", "4.0", "-4", "1 ")) {
            assertThat(raw("35=D|11=V-" + value.length() + "|21=1|55=UST10Y|54=1|38=1000|40=2|44=0.5|423=" + value
                    + "|")).as(value).isNull();
        }
        assertThat(rejections).hasSize(6).containsOnly("ORDER:Invalid PriceType (423)");
        assertThat(codes).containsOnly(11);
    }

    // ------------------------------------------------------------- replaces

    @Test
    @DisplayName("a replace's PriceType applies to its own prices, and one without it has the instrument's")
    void aReplacesPriceTypeAppliesToItsOwnPrices() {
        assertThat(newOrder(bond("O-1").priceType(4).price(5L, 1))).isNotNull();
        assertThat(replace("O-1", "O-1R", 4, 25L, 2)).isNotNull();
        assertThat(acceptedPrice).isEqualTo(PriceScale.parse("99.75"));
        assertThat(newOrder(bond("O-1B").priceType(4).price(5L, 1))).isNotNull();
        assertThat(replace("O-1B", "O-1C", -1, 99L, 0)).as("%s", rejections).isNotNull();
        assertThat(acceptedPrice).as("the instrument's own price").isEqualTo(PriceScale.parse("99"));
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("a refused replace leaves the order as it was")
    void aRefusedReplaceLeavesTheOrderAsItWas() {
        assertThat(newOrder(bond("O-2").priceType(4).price(5L, 1))).isNotNull();
        long id = orderId;
        assertThat(replace("O-2", "O-2R", 9, 5L, 1)).isNull();
        assertThat(replace("O-2", "O-2S", 2, 99L, 0)).isNull();
        assertThat(rejections).containsExactly(
                "CANCEL:" + OeCodes.CXL_REJ_OTHER + ":Unsupported PriceType (423) value 9",
                "CANCEL:" + OeCodes.CXL_REJ_OTHER
                        + ":PriceType (423) 2 does not apply to UST10Y, priced as a percentage of par");
        MutableOrderContext order = Objects.requireNonNull(store.get(id));
        assertThat(order.price()).isEqualTo(PriceScale.parse("99.5"));
        assertThat(order.clOrdId()).isEqualTo("O-2");
    }

    @Test
    @DisplayName("a replace with a discount and no OrdType of an order pegged now is refused")
    void aReplaceOfAPeggedOrderTakesNoDiscount() {
        assertThat(raw("35=D|11=O-3|21=1|55=UST10Y|54=1|38=1000|40=P|44=99.5|1094=2|"))
                .as("pegged, as the venue holds it: %s", rejections).isNotNull();
        long id = orderId;
        assertThat(Objects.requireNonNull(store.get(id)).pegType()).isNotEqualTo(PegType.NONE.wireValue());
        assertThat(rawReplace("41=O-3|11=O-3R|21=1|55=UST10Y|54=1|38=1000|44=0.5|423=4|")).as("no OrdType").isNull();
        assertThat(rejections).containsExactly(
                "CANCEL:" + OeCodes.CXL_REJ_OTHER + ":PriceType (423) 4 is not supported on a pegged order");
        assertThat(Objects.requireNonNull(store.get(id)).clOrdId()).isEqualTo("O-3");
    }

    // ------------------------------------------------------------- helpers

    private @Nullable MatchingCommand newOrder(final NewOrderSingleEncoder enc) {
        orderId++;
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateNewOrder(f.buffer(), f.offset(), f.length(),
                1, orderId, 1, "CLIENT1", 0, null, callback());
    }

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

    private @Nullable MatchingCommand replace(final String orig, final String clOrdId, final int priceType,
            final long mantissa, final int scale) {
        OrderCancelReplaceRequestEncoder enc = new OrderCancelReplaceRequestEncoder();
        enc.origClOrdID(orig);
        enc.clOrdID(clOrdId);
        enc.handlInst('1');
        enc.instrument().symbol("UST10Y");
        enc.side('1');
        enc.ordType('2');
        enc.orderQtyData().orderQty(1000L, 0);
        enc.price(mantissa, scale);
        if (priceType >= 0) {
            enc.priceType(priceType);
        }
        enc.transactTime("20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII));
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateCancelReplace(f.buffer(), f.offset(), f.length(), 1, 1, "CLIENT1", 0, null,
                callback());
    }

    private static NewOrderSingleEncoder bond(final String clOrdId) {
        return order(clOrdId, "UST10Y", 1000L);
    }

    private static NewOrderSingleEncoder equity(final String clOrdId) {
        return order(clOrdId, "AAPL", 100L);
    }

    private static NewOrderSingleEncoder order(final String clOrdId, final String symbol, final long qty) {
        NewOrderSingleEncoder enc = new NewOrderSingleEncoder();
        enc.clOrdID(clOrdId);
        enc.handlInst('1');
        enc.instrument().symbol(symbol);
        enc.side('1');
        enc.ordType('2');
        enc.orderQtyData().orderQty(qty, 0);
        enc.transactTime("20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII));
        return enc;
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

    /// Notes the prices of each order it is asked to build.
    private final class CapturingFactory implements ArtioFixTranslator.MatchingCommandFactory {
        private final MatchingCommand built = mock(MatchingCommand.class);

        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long id,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            acceptedPrice = price;
            acceptedStop = stopPrice;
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
            acceptedPrice = price;
            acceptedStop = stopPrice;
            return built;
        }
    }
}
