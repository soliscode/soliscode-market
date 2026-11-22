/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("d01 stop limit without stop fails")
    void d01StopLimitWithoutStopFails() {
        MarketFeatureSet set = setBuilder().orderTypes(OrderTypeFeature.STOP_LIMIT).build();
        assertThat(violationsOf(set)).anySatisfy(s ->
                assertThat(s).startsWith("D-01:").contains("STOP_LIMIT requires STOP"));
    }

    @Test
    @DisplayName("d01 stop limit with stop passes")
    void d01StopLimitWithStopPasses() {
        MarketFeatureSet set = setBuilder()
                .orderTypes(OrderTypeFeature.STOP, OrderTypeFeature.STOP_LIMIT).build();
        assertThat(violationIds(set)).doesNotContain("D-01");
    }

    @Test
    @DisplayName("d02 gtd without limit fails")
    void d02GtdWithoutLimitFails() {
        MarketFeatureSet set = setBuilder().timeInForce(TifFeature.GTD).build();
        assertThat(violationIds(set)).contains("D-02");
    }

    @Test
    @DisplayName("d02 gtd with limit passes")
    void d02GtdWithLimitPasses() {
        MarketFeatureSet set = setBuilder()
                .orderTypes(OrderTypeFeature.LIMIT)
                .timeInForce(TifFeature.GTD).build();
        assertThat(violationIds(set)).doesNotContain("D-02");
    }

    @Test
    @DisplayName("d03 gtc without limit fails")
    void d03GtcWithoutLimitFails() {
        MarketFeatureSet set = setBuilder().timeInForce(TifFeature.GTC).build();
        assertThat(violationIds(set)).contains("D-03");
    }

    @Test
    @DisplayName("d04 opg without limit fails")
    void d04OpgWithoutLimitFails() {
        MarketFeatureSet set = setBuilder().timeInForce(TifFeature.OPG).build();
        assertThat(violationIds(set)).contains("D-04");
    }

    @Test
    @DisplayName("d05 clo requires limit or market")
    void d05CloRequiresLimitOrMarket() {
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
    @DisplayName("d06 mass cancel requires cancellable order type")
    void d06MassCancelRequiresCancellableOrderType() {
        MarketFeatureSet noCancellable = setBuilder()
                .massOperations(MassOpFeature.MASS_CANCEL).build();
        assertThat(violationIds(noCancellable)).contains("D-06");

        MarketFeatureSet withLimit = setBuilder()
                .orderTypes(OrderTypeFeature.LIMIT)
                .massOperations(MassOpFeature.MASS_CANCEL).build();
        assertThat(violationIds(withLimit)).doesNotContain("D-06");
    }

    @Test
    @DisplayName("d08 bracket without oco fails")
    void d08BracketWithoutOcoFails() {
        MarketFeatureSet set = setBuilder().orderTypes(OrderTypeFeature.BRACKET).build();
        assertThat(violationIds(set)).contains("D-08");
    }

    @Test
    @DisplayName("d09 mass quote without rfq fails")
    void d09MassQuoteWithoutRfqFails() {
        MarketFeatureSet set = setBuilder().quoteManagement(QuoteFeature.MASS_QUOTE).build();
        List<String> v = violationsOf(set);
        assertThat(v).anySatisfy(s -> assertThat(s).startsWith("D-09:").contains("MASS_QUOTE"));
    }

    @Test
    @DisplayName("d10 quote status request without rfq fails")
    void d10QuoteStatusRequestWithoutRfqFails() {
        MarketFeatureSet set = setBuilder()
                .quoteManagement(QuoteFeature.QUOTE_STATUS_REQUEST).build();
        assertThat(violationIds(set)).contains("D-10");
    }

    @Test
    @DisplayName("d11 rfs without rfq fails")
    void d11RfsWithoutRfqFails() {
        MarketFeatureSet set = setBuilder().quoteManagement(QuoteFeature.RFS).build();
        assertThat(violationIds(set)).contains("D-11");
    }

    @Test
    @DisplayName("d12 multileg requires security definition request")
    void d12MultilegRequiresSecurityDefinitionRequest() {
        MarketFeatureSet set = setBuilder()
                .crossAndMultileg(CrossMultilegFeature.MULTILEG).build();
        assertThat(violationIds(set)).contains("D-12");
    }

    @Test
    @DisplayName("d13 multileg trade capture requires multileg")
    void d13MultilegTradeCaptureRequiresMultileg() {
        MarketFeatureSet set = setBuilder()
                .postTrade(PostTradeFeature.MULTI_LEG_TRADE_CAPTURE).build();
        assertThat(violationIds(set)).contains("D-13");
    }

    @Test
    @DisplayName("d14 incremental requires snapshot")
    void d14IncrementalRequiresSnapshot() {
        MarketFeatureSet set = setBuilder().marketData(MarketDataFeature.INCREMENTAL).build();
        assertThat(violationIds(set)).contains("D-14");
    }

    @Test
    @DisplayName("d15 luld requires security status")
    void d15LuldRequiresSecurityStatus() {
        MarketFeatureSet set = setBuilder().marketData(MarketDataFeature.LULD_STATUS).build();
        assertThat(violationIds(set)).contains("D-15");
    }

    @Test
    @DisplayName("d16 short sale price test requires sell short")
    void d16ShortSalePriceTestRequiresSellShort() {
        MarketFeatureSet set = setBuilder()
                .preTrade(PreTradeFeature.SHORT_SALE_PRICE_TEST).build();
        assertThat(violationIds(set)).contains("D-16");
    }

    @Test
    @DisplayName("d17 sell short exempt requires sell short")
    void d17SellShortExemptRequiresSellShort() {
        MarketFeatureSet set = setBuilder().sides(SideFeature.SELL_SHORT_EXEMPT).build();
        assertThat(violationIds(set)).contains("D-17");
    }

    @Test
    @DisplayName("d18 wash trade prevention requires self match prevention")
    void d18WashTradePreventionRequiresSelfMatchPrevention() {
        MarketFeatureSet set = setBuilder()
                .preTrade(PreTradeFeature.WASH_TRADE_PREVENTION).build();
        assertThat(violationIds(set)).contains("D-18");
    }

    @Test
    @DisplayName("d20 loo requires limit and opg")
    void d20LooRequiresLimitAndOpg() {
        MarketFeatureSet set = setBuilder().orderTypes(OrderTypeFeature.LOO).build();
        List<String> ids = violationIds(set);
        assertThat(ids).contains("D-20");
    }

    @Test
    @DisplayName("d23 moo requires market and opg neither")
    void d23MooRequiresMarketAndOpgNeither() {
        MarketFeatureSet set = setBuilder().orderTypes(OrderTypeFeature.MOO).build();
        assertThat(violationsOf(set)).anySatisfy(s ->
                assertThat(s).startsWith("D-23:")
                        .contains("MARKET")
                        .contains("OPG"));
    }

    @Test
    @DisplayName("d23 moo requires market and opg only opg present")
    void d23MooRequiresMarketAndOpgOnlyOpgPresent() {
        MarketFeatureSet set = setBuilder()
                .orderTypes(OrderTypeFeature.MOO)
                .timeInForce(TifFeature.OPG).build();
        // OPG without LIMIT triggers D-04; that's separate. We expect D-23
        // to be raised for the missing MARKET, not for OPG.
        List<String> v = violationsOf(set);
        assertThat(v).anySatisfy(s -> assertThat(s).startsWith("D-23:").contains("MARKET"));
    }

    @Test
    @DisplayName("d25 pegged requires peg type")
    void d25PeggedRequiresPegType() {
        MarketFeatureSet set = setBuilder().orderTypes(OrderTypeFeature.PEGGED).build();
        assertThat(violationIds(set)).contains("D-25");
    }

    @Test
    @DisplayName("d25 pegged with peg type passes")
    void d25PeggedWithPegTypePasses() {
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
