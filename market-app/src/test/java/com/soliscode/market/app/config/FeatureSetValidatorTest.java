package com.soliscode.market.app.config;

import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class FeatureSetValidatorTest {

    private final FeatureSetValidator validator = new FeatureSetValidator();

    @Test
    void emptySetPassesEveryRule() {
        assertThat(validator.validate(MarketFeatureSet.empty())).isEmpty();
    }

    @Test
    void d01_stopLimitWithoutStopFails() {
        MarketFeatureSet set = setBuilder().orderTypes(OrderTypeFeature.STOP_LIMIT).build();
        assertThat(violationsOf(set)).anySatisfy(s ->
                assertThat(s).startsWith("D-01:").contains("STOP_LIMIT requires STOP"));
    }

    @Test
    void d01_stopLimitWithStopPasses() {
        MarketFeatureSet set = setBuilder()
                .orderTypes(OrderTypeFeature.STOP, OrderTypeFeature.STOP_LIMIT).build();
        assertThat(violationIds(set)).doesNotContain("D-01");
    }

    @Test
    void d02_gtdWithoutLimitFails() {
        MarketFeatureSet set = setBuilder().timeInForce(TifFeature.GTD).build();
        assertThat(violationIds(set)).contains("D-02");
    }

    @Test
    void d02_gtdWithLimitPasses() {
        MarketFeatureSet set = setBuilder()
                .orderTypes(OrderTypeFeature.LIMIT)
                .timeInForce(TifFeature.GTD).build();
        assertThat(violationIds(set)).doesNotContain("D-02");
    }

    @Test
    void d03_gtcWithoutLimitFails() {
        MarketFeatureSet set = setBuilder().timeInForce(TifFeature.GTC).build();
        assertThat(violationIds(set)).contains("D-03");
    }

    @Test
    void d04_opgWithoutLimitFails() {
        MarketFeatureSet set = setBuilder().timeInForce(TifFeature.OPG).build();
        assertThat(violationIds(set)).contains("D-04");
    }

    @Test
    void d05_cloRequiresLimitOrMarket() {
        MarketFeatureSet onlyClo = setBuilder().timeInForce(TifFeature.CLO).build();
        assertThat(violationIds(onlyClo)).contains("D-05");

        MarketFeatureSet cloWithLimit = setBuilder()
                .orderTypes(OrderTypeFeature.LIMIT).timeInForce(TifFeature.CLO).build();
        assertThat(violationIds(cloWithLimit)).doesNotContain("D-05");

        MarketFeatureSet cloWithMarket = setBuilder()
                .orderTypes(OrderTypeFeature.MARKET).timeInForce(TifFeature.CLO).build();
        assertThat(violationIds(cloWithMarket)).doesNotContain("D-05");
    }

    @Test
    void d06_massCancelRequiresCancellableOrderType() {
        MarketFeatureSet noCancellable = setBuilder()
                .massOperations(MassOpFeature.MASS_CANCEL).build();
        assertThat(violationIds(noCancellable)).contains("D-06");

        MarketFeatureSet withLimit = setBuilder()
                .orderTypes(OrderTypeFeature.LIMIT)
                .massOperations(MassOpFeature.MASS_CANCEL).build();
        assertThat(violationIds(withLimit)).doesNotContain("D-06");
    }

    @Test
    void d08_bracketWithoutOcoFails() {
        MarketFeatureSet set = setBuilder().orderTypes(OrderTypeFeature.BRACKET).build();
        assertThat(violationIds(set)).contains("D-08");
    }

    @Test
    void d09_massQuoteWithoutRfqFails() {
        MarketFeatureSet set = setBuilder().quoteManagement(QuoteFeature.MASS_QUOTE).build();
        List<String> v = violationsOf(set);
        assertThat(v).anySatisfy(s -> assertThat(s).startsWith("D-09:").contains("MASS_QUOTE"));
    }

    @Test
    void d10_quoteStatusRequestWithoutRfqFails() {
        MarketFeatureSet set = setBuilder()
                .quoteManagement(QuoteFeature.QUOTE_STATUS_REQUEST).build();
        assertThat(violationIds(set)).contains("D-10");
    }

    @Test
    void d11_rfsWithoutRfqFails() {
        MarketFeatureSet set = setBuilder().quoteManagement(QuoteFeature.RFS).build();
        assertThat(violationIds(set)).contains("D-11");
    }

    @Test
    void d12_multilegRequiresSecurityDefinitionRequest() {
        MarketFeatureSet set = setBuilder()
                .crossAndMultileg(CrossMultilegFeature.MULTILEG).build();
        assertThat(violationIds(set)).contains("D-12");
    }

    @Test
    void d13_multilegTradeCaptureRequiresMultileg() {
        MarketFeatureSet set = setBuilder()
                .postTrade(PostTradeFeature.MULTI_LEG_TRADE_CAPTURE).build();
        assertThat(violationIds(set)).contains("D-13");
    }

    @Test
    void d14_incrementalRequiresSnapshot() {
        MarketFeatureSet set = setBuilder().marketData(MarketDataFeature.INCREMENTAL).build();
        assertThat(violationIds(set)).contains("D-14");
    }

    @Test
    void d15_luldRequiresSecurityStatus() {
        MarketFeatureSet set = setBuilder().marketData(MarketDataFeature.LULD_STATUS).build();
        assertThat(violationIds(set)).contains("D-15");
    }

    @Test
    void d16_shortSalePriceTestRequiresSellShort() {
        MarketFeatureSet set = setBuilder()
                .preTrade(PreTradeFeature.SHORT_SALE_PRICE_TEST).build();
        assertThat(violationIds(set)).contains("D-16");
    }

    @Test
    void d17_sellShortExemptRequiresSellShort() {
        MarketFeatureSet set = setBuilder().sides(SideFeature.SELL_SHORT_EXEMPT).build();
        assertThat(violationIds(set)).contains("D-17");
    }

    @Test
    void d18_washTradePreventionRequiresSelfMatchPrevention() {
        MarketFeatureSet set = setBuilder()
                .preTrade(PreTradeFeature.WASH_TRADE_PREVENTION).build();
        assertThat(violationIds(set)).contains("D-18");
    }

    @Test
    void d20_looRequiresLimitAndOpg() {
        MarketFeatureSet set = setBuilder().orderTypes(OrderTypeFeature.LOO).build();
        List<String> ids = violationIds(set);
        assertThat(ids).contains("D-20");
    }

    @Test
    void d23_mooRequiresMarketAndOpg_neither() {
        MarketFeatureSet set = setBuilder().orderTypes(OrderTypeFeature.MOO).build();
        assertThat(violationsOf(set)).anySatisfy(s ->
                assertThat(s).startsWith("D-23:")
                        .contains("MARKET")
                        .contains("OPG"));
    }

    @Test
    void d23_mooRequiresMarketAndOpg_onlyOpgPresent() {
        MarketFeatureSet set = setBuilder()
                .orderTypes(OrderTypeFeature.MOO)
                .timeInForce(TifFeature.OPG).build();
        // OPG without LIMIT triggers D-04; that's separate. We expect D-23
        // to be raised for the missing MARKET, not for OPG.
        List<String> v = violationsOf(set);
        assertThat(v).anySatisfy(s -> assertThat(s).startsWith("D-23:").contains("MARKET"));
    }

    @Test
    void d25_peggedRequiresPegType() {
        MarketFeatureSet set = setBuilder().orderTypes(OrderTypeFeature.PEGGED).build();
        assertThat(violationIds(set)).contains("D-25");
    }

    @Test
    void d25_peggedWithPegTypePasses() {
        MarketFeatureSet set = setBuilder()
                .orderTypes(OrderTypeFeature.PEGGED)
                .pegTypes(PegTypeFeature.PRIMARY).build();
        assertThat(violationIds(set)).doesNotContain("D-25");
    }

    @Test
    void multipleViolationsAreReportedTogether() {
        MarketFeatureSet set = setBuilder()
                .orderTypes(OrderTypeFeature.STOP_LIMIT)        // D-01
                .marketData(MarketDataFeature.INCREMENTAL)      // D-14
                .quoteManagement(QuoteFeature.MASS_QUOTE)       // D-09
                .build();
        List<String> ids = violationIds(set);
        assertThat(ids).contains("D-01", "D-09", "D-14");
    }

    // -------------------------------------------------------------------------

    private List<String> violationsOf(final MarketFeatureSet set) {
        return validator.validate(set);
    }

    private List<String> violationIds(final MarketFeatureSet set) {
        return validator.validate(set).stream()
                .map(s -> s.split(":", 2)[0])
                .toList();
    }

    private static SetBuilder setBuilder() {
        return new SetBuilder();
    }

    /// Tiny mutable builder for assembling test [MarketFeatureSet] instances
    /// without listing all 13 EnumSet args in every test.
    private static final class SetBuilder {
        EnumSet<OrderTypeFeature> orderTypes = EnumSet.noneOf(OrderTypeFeature.class);
        EnumSet<TifFeature> timeInForce = EnumSet.noneOf(TifFeature.class);
        EnumSet<SideFeature> sides = EnumSet.noneOf(SideFeature.class);
        EnumSet<PegTypeFeature> pegTypes = EnumSet.noneOf(PegTypeFeature.class);
        EnumSet<ExecInstFeature> execInst = EnumSet.noneOf(ExecInstFeature.class);
        EnumSet<MassOpFeature> massOperations = EnumSet.noneOf(MassOpFeature.class);
        EnumSet<QuoteFeature> quoteManagement = EnumSet.noneOf(QuoteFeature.class);
        EnumSet<CrossMultilegFeature> crossAndMultileg = EnumSet.noneOf(CrossMultilegFeature.class);
        EnumSet<PostTradeFeature> postTrade = EnumSet.noneOf(PostTradeFeature.class);
        EnumSet<MarketDataFeature> marketData = EnumSet.noneOf(MarketDataFeature.class);
        EnumSet<PreTradeFeature> preTrade = EnumSet.noneOf(PreTradeFeature.class);
        EnumSet<SessionLayerFeature> sessionLayer = EnumSet.noneOf(SessionLayerFeature.class);
        EnumSet<AuxChannelFeature> auxChannels = EnumSet.noneOf(AuxChannelFeature.class);

        SetBuilder orderTypes(final OrderTypeFeature... v) {
            orderTypes.addAll(java.util.Arrays.asList(v));
            return this;
        }

        SetBuilder timeInForce(final TifFeature... v) {
            timeInForce.addAll(java.util.Arrays.asList(v));
            return this;
        }

        SetBuilder sides(final SideFeature... v) {
            sides.addAll(java.util.Arrays.asList(v));
            return this;
        }

        SetBuilder pegTypes(final PegTypeFeature... v) {
            pegTypes.addAll(java.util.Arrays.asList(v));
            return this;
        }

        SetBuilder massOperations(final MassOpFeature... v) {
            massOperations.addAll(java.util.Arrays.asList(v));
            return this;
        }

        SetBuilder quoteManagement(final QuoteFeature... v) {
            quoteManagement.addAll(java.util.Arrays.asList(v));
            return this;
        }

        SetBuilder crossAndMultileg(final CrossMultilegFeature... v) {
            crossAndMultileg.addAll(java.util.Arrays.asList(v));
            return this;
        }

        SetBuilder postTrade(final PostTradeFeature... v) {
            postTrade.addAll(java.util.Arrays.asList(v));
            return this;
        }

        SetBuilder marketData(final MarketDataFeature... v) {
            marketData.addAll(java.util.Arrays.asList(v));
            return this;
        }

        SetBuilder preTrade(final PreTradeFeature... v) {
            preTrade.addAll(java.util.Arrays.asList(v));
            return this;
        }

        MarketFeatureSet build() {
            return new MarketFeatureSet(
                    orderTypes, timeInForce, sides, pegTypes, execInst,
                    massOperations, quoteManagement, crossAndMultileg, postTrade,
                    marketData, preTrade, sessionLayer, auxChannels);
        }
    }
}
