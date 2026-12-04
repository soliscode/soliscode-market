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

/// T-0483 (Feature 040 §6.5, Rule QT-1): an order's `QtyType (854)` on FIX 4.4, through the
/// translator. Contracts (1) are taken on every instrument and units (0) on one whose contract
/// multiplier is 1; every other value, and units at a multiplier above 1, are refused. An order taken
/// keeps its quantities as sent: nothing is converted.
@Tag("unit")
class ArtioFixTranslatorQtyTypeTest {

    private static final int FUTURE = 1;
    private static final int EQUITY = 2;
    private static final long FUTURE_MULTIPLIER = 50L;
    private static final String AAPL = "35=D|21=1|55=AAPL|54=1|";
    private static final String ESZ6 = "35=D|21=1|55=ESZ6|54=1|";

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

    @ParameterizedTest
    @ValueSource(strings = {"0", "1", "00", "01"})
    @DisplayName("units and contracts on a multiplier-1 equity are the quantities as sent, leading zeros or not")
    void unitsAndContractsAtMultiplierOneAreTheQuantitiesAsSent(final String type) {
        assertThat(raw(AAPL + "11=U-" + type + "|38=300|40=2|44=150|111=100|110=100|854=" + type + "|"))
                .as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("300/100/100");
    }

    @Test
    @DisplayName("contracts on a future of multiplier 50 are the quantities as sent")
    void contractsOnAFutureAreTheQuantitiesAsSent() {
        assertThat(raw(ESZ6 + "11=C-1|38=10|40=2|44=5000|854=1|")).as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("10/0/0");
    }

    @Test
    @DisplayName("without QtyType the quantities are contracts, as before")
    void withoutQtyTypeTheQuantitiesAreContracts() {
        assertThat(raw(ESZ6 + "11=C-2|38=10|40=2|44=5000|")).as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("10/0/0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"40=2|44=150|59=0|", "40=2|44=150|59=1|", "40=2|44=150|59=3|", "40=2|44=150|59=4|",
        "40=2|44=150|59=6|432=20991231|", "40=2|44=150|18=G|", "40=2|44=150|18=6|", "40=2|44=150|18=E|",
        "40=2|44=150|18=F|", "40=2|44=150|18=d|", "40=3|99=149|", "40=4|44=150|99=149|", "40=1|",
        "40=P|44=150|1094=2|"})
    @DisplayName("units and contracts go with every order type, time in force and instruction")
    void unitsAndContractsGoWithEveryOrderTypeTimeInForceAndInstruction(final String fields) {
        for (final String type : List.of("0", "1")) {
            assertThat(raw(AAPL + "11=X" + type + "|38=300|854=" + type + "|" + fields))
                    .as("%s %s", type, rejections).isNotNull();
        }
        assertThat(accepted).containsExactly("300/0/0", "300/0/0");
        assertThat(rejections).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"40=1|59=2|;PRE_OPEN", "40=2|44=150|59=2|;PRE_OPEN", "40=1|59=5|;PRE_CLOSE",
        "40=2|44=150|59=5|;PRE_CLOSE"})
    // On this venue FIX 4.4's at-the-close is 5, and 7 is refused (fix-conformance.md; #337).
    @DisplayName("units and contracts go with MOO, LOO, MOC and LOC, in their phases")
    void unitsAndContractsGoWithTheAuctionOrders(final String fieldsAndPhase) {
        String[] parts = fieldsAndPhase.split(";");
        states.setState(EQUITY, TradingState.valueOf(parts[1]));
        assertThat(raw(AAPL + "11=A0|38=300|854=0|" + parts[0])).as("%s", rejections).isNotNull();
        assertThat(raw(AAPL + "11=A1|38=300|854=1|" + parts[0])).as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("300/0/0", "300/0/0");
    }

    @Test
    @DisplayName("the risk check values units and contracts as it values the order without QtyType")
    void theRiskCheckValuesTheOrderByWhatItMeans() {
        // 10 contracts at 5000 with a multiplier of 50 is 2,500,000; the limit, in currency x 10^4, is just below.
        setUp(2_499_999L * 10_000L);
        assertThat(raw(ESZ6 + "11=K-1|38=10|40=2|44=5000|854=1|")).isNull();
        assertThat(raw(ESZ6 + "11=K-2|38=10|40=2|44=5000|")).isNull();
        assertThat(rejections).containsExactly("ORDER:" + PreTradeValidator.ORDER_NOTIONAL_EXCEEDED,
                "ORDER:" + PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
        rejections.clear();
        // 300 shares at 150 is 45,000.
        setUp(45_000L * 10_000L);
        assertThat(raw(AAPL + "11=K-3|38=300|40=2|44=150|854=0|")).as("%s", rejections).isNotNull();
        assertThat(raw(AAPL + "11=K-4|38=301|40=2|44=150|854=0|")).isNull();
        assertThat(rejections).containsExactly("ORDER:" + PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);
    }

    // ------------------------------------------------------------- refused

    @Test
    @DisplayName("units on a future of multiplier 50 are refused with OrdRejReason 11, never divided")
    void unitsAboveMultiplierOneAreRefused() {
        assertThat(raw(ESZ6 + "11=R-1|38=500|40=2|44=5000|854=0|")).isNull();
        assertThat(rejections).containsExactly("ORDER:QtyType (854) 0 does not apply to ESZ6, whose contract "
                + "multiplier is 50; send 1 and the quantity in contracts");
        assertThat(codes).containsExactly(11);
        assertThat(accepted).as("nothing built").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3, 9, 12, 99})
    @DisplayName("every other value, 2 included, is refused with OrdRejReason 11, on both instruments")
    void everyOtherValueIsRefused(final int value) {
        assertThat(raw(AAPL + "11=E-" + value + "|38=300|40=2|44=150|854=" + value + "|")).isNull();
        assertThat(raw(ESZ6 + "11=F-" + value + "|38=10|40=2|44=5000|854=" + value + "|")).isNull();
        String text = "ORDER:Unsupported QtyType (854) value " + value;
        assertThat(rejections).containsExactly(text, text);
        assertThat(codes).containsExactly(11, 11);
        assertThat(accepted).isEmpty();
    }

    @Test
    @DisplayName("on FIX 4.4 a value that is not one or two digits is refused, and never echoed")
    void aValueThatIsNotOneOrTwoDigitsIsRefused() {
        for (final String value : List.of("", "abc", "123", "1.0", "-1", "1 ")) {
            assertThat(raw(AAPL + "11=V-" + value.length() + "|38=300|40=2|44=150|854=" + value + "|"))
                    .as(value).isNull();
        }
        assertThat(rejections).hasSize(6).containsOnly("ORDER:Invalid QtyType (854)");
        assertThat(codes).containsOnly(11);
    }

    @Test
    @DisplayName("00 is units on a future of multiplier 50, and refused; a fractional quantity is refused first")
    void leadingZerosAndTheOrderOfChecks() {
        assertThat(raw(ESZ6 + "11=Z-1|38=500|40=2|44=5000|854=00|")).isNull();
        assertThat(raw(AAPL + "11=Z-2|38=1.5|40=2|44=150|854=2|")).isNull();
        assertThat(rejections).hasSize(2);
        assertThat(rejections.get(0)).startsWith("ORDER:QtyType (854) 00 does not apply to ESZ6");
        assertThat(rejections.get(1)).as("T-0288's exactness check comes before 854's")
                .doesNotContain("QtyType");
    }

    @Test
    @DisplayName("on FIX 4.4 a repeated QtyType is refused, whatever its values")
    void aRepeatedQtyTypeIsRefused() {
        assertThat(raw(AAPL + "11=RP-1|38=300|40=2|44=150|854=0|854=1|")).isNull();
        assertThat(raw(AAPL + "11=RP-2|38=300|40=2|44=150|854=1|854=1|")).isNull();
        assertThat(rejections).containsExactly("ORDER:Invalid QtyType (854)", "ORDER:Invalid QtyType (854)");
        assertThat(accepted).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"854=1|231=50|", "231=50|", "854=1|231=50.0|", "854=1|231=050.00|"})
    @DisplayName("a ContractMultiplier equal to the instrument's is taken, with or without QtyType")
    void aContractMultiplierEqualToTheInstrumentsIsTaken(final String fields) {
        assertThat(raw(ESZ6 + "11=M|38=10|40=2|44=5000|" + fields)).as("%s", rejections).isNotNull();
        assertThat(raw(AAPL + "11=N|38=300|40=2|44=150|" + fields.replace("50", "1"))).as("%s", rejections)
                .isNotNull();
        assertThat(accepted).containsExactly("10/0/0", "300/0/0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"100", "5", "50.5", "50.01", "0", "500"})
    @DisplayName("a ContractMultiplier other than the instrument's is refused, with or without QtyType")
    void aContractMultiplierOtherThanTheInstrumentsIsRefused(final String value) {
        assertThat(raw(ESZ6 + "11=MM1|38=10|40=2|44=5000|854=1|231=" + value + "|")).isNull();
        assertThat(raw(ESZ6 + "11=MM2|38=10|40=2|44=5000|231=" + value + "|")).isNull();
        String text = "ORDER:ContractMultiplier (231) " + value + " does not match ESZ6's contract multiplier 50";
        assertThat(rejections).containsExactly(text, text);
        assertThat(codes).containsExactly(11, 11);
        assertThat(accepted).isEmpty();
    }

    @Test
    @DisplayName("on FIX 4.4 a ContractMultiplier that is not a decimal number, or comes twice, is refused")
    void anUnreadableOrRepeatedContractMultiplierIsRefused() {
        List<String> bad = List.of("", "-50", "5e1", ".5", "50.", "1.2.3", "x", "123456789012345678901");
        for (final String value : bad) {
            assertThat(raw(ESZ6 + "11=MB|38=10|40=2|44=5000|231=" + value + "|")).as(value).isNull();
        }
        assertThat(raw(ESZ6 + "11=MR|38=10|40=2|44=5000|231=50|231=50|")).isNull();
        assertThat(rejections).hasSize(bad.size() + 1).containsOnly("ORDER:Invalid ContractMultiplier (231)");
        assertThat(codes).containsOnly(11);
    }

    @Test
    @DisplayName("a 19-digit ContractMultiplier is too large to be any multiplier, and refused")
    void aContractMultiplierTooLargeIsRefused() {
        assertThat(raw(ESZ6 + "11=ML|38=10|40=2|44=5000|231=9999999999999999999|")).isNull();
        assertThat(rejections).containsExactly("ORDER:ContractMultiplier (231) 9999999999999999999 does not "
                + "match ESZ6's contract multiplier 50");
    }

    // ------------------------------------------------------------- replaces

    @Test
    @DisplayName("a replace with a ContractMultiplier other than the instrument's is refused, the order unchanged")
    void aReplaceWithAnotherContractMultiplierIsRefused() {
        assertThat(raw(ESZ6 + "11=O-4|38=10|40=2|44=5000|854=1|231=50|")).isNotNull();
        long id = orderId;
        assertThat(rawReplace("41=O-4|11=O-4R|21=1|55=ESZ6|54=1|38=12|40=2|44=5000|854=1|231=100|")).isNull();
        assertThat(rejections).containsExactly("CANCEL:" + OeCodes.CXL_REJ_OTHER
                + ":ContractMultiplier (231) 100 does not match ESZ6's contract multiplier 50");
        assertThat(Objects.requireNonNull(store.get(id)).clOrdId()).isEqualTo("O-4");
        assertThat(rawReplace("41=O-4|11=O-4S|21=1|55=ESZ6|54=1|38=12|40=2|44=5000|854=1|231=50|"))
                .as("%s", rejections).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"59=0|", "59=1|", "59=6|432=20991231|", "18=G|", "18=6|", "18=E|", "18=F|", "18=d|",
        ""})
    @DisplayName("a replace's units go with every time in force and instruction, and without OrdType")
    void aReplacesUnitsGoWithEveryTimeInForceAndInstruction(final String fields) {
        assertThat(raw(AAPL + "11=Y|38=300|40=2|44=150|854=0|" + fields)).isNotNull();
        String type = fields.isEmpty() ? "" : "40=2|";
        assertThat(rawReplace("41=Y|11=Y2|21=1|55=AAPL|54=1|38=300|" + type + "44=151|854=0|" + fields))
                .as("%s", rejections).isNotNull();
        assertThat(accepted).containsExactly("300/0/0", "300/0/0");
    }

    @Test
    @DisplayName("a replace's QtyType applies to that request only, and one without it has contracts")
    void aReplacesQtyTypeAppliesToItsOwnQuantities() {
        assertThat(raw(ESZ6 + "11=O-1|38=10|40=2|44=5000|854=1|")).isNotNull();
        assertThat(rawReplace("41=O-1|11=O-1R|21=1|55=ESZ6|54=1|38=12|40=2|44=5000|")).as("%s", rejections)
                .isNotNull();
        assertThat(accepted).containsExactly("10/0/0", "12/0/0");
    }

    @Test
    @DisplayName("a refused replace leaves the order as it was")
    void aRefusedReplaceLeavesTheOrderAsItWas() {
        assertThat(raw(ESZ6 + "11=O-2|38=10|40=2|44=5000|854=1|")).isNotNull();
        long id = orderId;
        assertThat(rawReplace("41=O-2|11=O-2R|21=1|55=ESZ6|54=1|38=500|40=2|44=5000|854=0|")).isNull();
        assertThat(rawReplace("41=O-2|11=O-2S|21=1|55=ESZ6|54=1|38=12|40=2|44=5000|854=2|")).isNull();
        assertThat(rejections).containsExactly(
                "CANCEL:" + OeCodes.CXL_REJ_OTHER + ":QtyType (854) 0 does not apply to ESZ6, whose contract "
                        + "multiplier is 50; send 1 and the quantity in contracts",
                "CANCEL:" + OeCodes.CXL_REJ_OTHER + ":Unsupported QtyType (854) value 2");
        MutableOrderContext order = Objects.requireNonNull(store.get(id));
        assertThat(order.leavesQty()).isEqualTo(10L);
        assertThat(order.clOrdId()).isEqualTo("O-2");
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

    /// Notes the quantities of each order it is asked to build: quantity/display/minimum.
    private final class CapturingFactory implements ArtioFixTranslator.MatchingCommandFactory {
        private final MatchingCommand built = mock(MatchingCommand.class);

        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long id,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            accepted.add(qty + "/" + displayQty + "/" + minQty);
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
            accepted.add(qty + "/" + displayQty + "/" + minQty);
            return built;
        }
    }
}
