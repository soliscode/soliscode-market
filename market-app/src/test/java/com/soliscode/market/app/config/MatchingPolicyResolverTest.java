package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.UnavailableRefAction;
import com.soliscode.market.app.MarketPropertiesStubs;
import com.soliscode.market.matching.CancelReplacePriority;
import com.soliscode.market.matching.MarketOrderNoLiquidity;
import com.soliscode.market.matching.SelfMatchPrevention;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for the package-private `MatchingPolicyResolver` — the pure
/// config-enum → engine-enum translation util extracted from
/// `MatchingConfiguration` (T-0145). Lives in the same package so it can
/// reach the package-private static methods directly.
@Tag("unit")
class MatchingPolicyResolverTest {

    private static MatchingProperties withCancelReplace(
            final MatchingProperties.CancelReplacePriority p) {
        MatchingProperties base = MarketPropertiesStubs.defaultMatching();
        return new MatchingProperties(
                base.threadCount(), p, base.selfMatchPrevention(),
                base.marketOrderNoLiquidity(), base.marketOrderPriceProtection(),
                base.marketOrderCollar(), base.orderStatePoolSize(),
                base.poolExhaustionPolicy(), base.maxPriceLevelsPerInstrument(),
                base.maxOrdersPerLevel(), base.stopTriggerMode(),
                base.stopTriggerBatchSize(), base.stopCascadeDepthLimit(),
                base.stopTriggerFanOutLimit(), base.stopMaxLevels(), base.stopMaxOrders(),
                base.bookChangedPoolSize(), base.bookChangedMaxDepth(),
                base.engineResultPoolSize(), base.iceberg(), base.peg(), base.auction());
    }

    private static MatchingProperties withSmp(
            final MatchingProperties.SelfMatchPrevention smp) {
        MatchingProperties base = MarketPropertiesStubs.defaultMatching();
        return new MatchingProperties(
                base.threadCount(), base.cancelReplacePriority(), smp,
                base.marketOrderNoLiquidity(), base.marketOrderPriceProtection(),
                base.marketOrderCollar(), base.orderStatePoolSize(),
                base.poolExhaustionPolicy(), base.maxPriceLevelsPerInstrument(),
                base.maxOrdersPerLevel(), base.stopTriggerMode(),
                base.stopTriggerBatchSize(), base.stopCascadeDepthLimit(),
                base.stopTriggerFanOutLimit(), base.stopMaxLevels(), base.stopMaxOrders(),
                base.bookChangedPoolSize(), base.bookChangedMaxDepth(),
                base.engineResultPoolSize(), base.iceberg(), base.peg(), base.auction());
    }

    private static MatchingProperties withNoLiquidity(
            final MatchingProperties.MarketOrderNoLiquidity nl) {
        MatchingProperties base = MarketPropertiesStubs.defaultMatching();
        return new MatchingProperties(
                base.threadCount(), base.cancelReplacePriority(),
                base.selfMatchPrevention(), nl, base.marketOrderPriceProtection(),
                base.marketOrderCollar(), base.orderStatePoolSize(),
                base.poolExhaustionPolicy(), base.maxPriceLevelsPerInstrument(),
                base.maxOrdersPerLevel(), base.stopTriggerMode(),
                base.stopTriggerBatchSize(), base.stopCascadeDepthLimit(),
                base.stopTriggerFanOutLimit(), base.stopMaxLevels(), base.stopMaxOrders(),
                base.bookChangedPoolSize(), base.bookChangedMaxDepth(),
                base.engineResultPoolSize(), base.iceberg(), base.peg(), base.auction());
    }

    // ------------------------------------------------------------------
    // resolveCancelReplacePriority
    // ------------------------------------------------------------------

    @Test
    void resolveCancelReplacePriority_resetMapsToAlwaysReset() {
        assertThat(MatchingPolicyResolver.resolveCancelReplacePriority(
                withCancelReplace(MatchingProperties.CancelReplacePriority.RESET_ON_ANY_CHANGE)))
                .isEqualTo(CancelReplacePriority.ALWAYS_RESET);
    }

    @Test
    void resolveCancelReplacePriority_preserveMapsToPreserveOnDecrease() {
        assertThat(MatchingPolicyResolver.resolveCancelReplacePriority(
                withCancelReplace(MatchingProperties.CancelReplacePriority.PRESERVE_ON_DECREASE_ONLY)))
                .isEqualTo(CancelReplacePriority.PRESERVE_ON_DECREASE);
    }

    // ------------------------------------------------------------------
    // resolveSelfMatchPrevention — all four arms
    // ------------------------------------------------------------------

    @Test
    void resolveSelfMatchPrevention_mapsAllArms() {
        assertThat(MatchingPolicyResolver.resolveSelfMatchPrevention(
                withSmp(MatchingProperties.SelfMatchPrevention.NONE)))
                .isEqualTo(SelfMatchPrevention.NONE);
        assertThat(MatchingPolicyResolver.resolveSelfMatchPrevention(
                withSmp(MatchingProperties.SelfMatchPrevention.CANCEL_AGGRESSIVE)))
                .isEqualTo(SelfMatchPrevention.CANCEL_AGGRESSIVE);
        assertThat(MatchingPolicyResolver.resolveSelfMatchPrevention(
                withSmp(MatchingProperties.SelfMatchPrevention.CANCEL_RESTING)))
                .isEqualTo(SelfMatchPrevention.CANCEL_RESTING);
        assertThat(MatchingPolicyResolver.resolveSelfMatchPrevention(
                withSmp(MatchingProperties.SelfMatchPrevention.CANCEL_BOTH)))
                .isEqualTo(SelfMatchPrevention.CANCEL_BOTH);
    }

    // ------------------------------------------------------------------
    // resolveMarketOrderNoLiquidity — HOLD maps to REJECT
    // ------------------------------------------------------------------

    @Test
    void resolveMarketOrderNoLiquidity_cancelMapsToCancel() {
        assertThat(MatchingPolicyResolver.resolveMarketOrderNoLiquidity(
                withNoLiquidity(MatchingProperties.MarketOrderNoLiquidity.CANCEL)))
                .isEqualTo(MarketOrderNoLiquidity.CANCEL);
    }

    @Test
    void resolveMarketOrderNoLiquidity_holdMapsToReject() {
        assertThat(MatchingPolicyResolver.resolveMarketOrderNoLiquidity(
                withNoLiquidity(MatchingProperties.MarketOrderNoLiquidity.HOLD)))
                .isEqualTo(MarketOrderNoLiquidity.REJECT);
    }

    @Test
    void resolveMarketOrderNoLiquidity_rejectIfEmptyMapsToReject() {
        assertThat(MatchingPolicyResolver.resolveMarketOrderNoLiquidity(
                withNoLiquidity(MatchingProperties.MarketOrderNoLiquidity.REJECT_IF_EMPTY)))
                .isEqualTo(MarketOrderNoLiquidity.REJECT);
    }

    // ------------------------------------------------------------------
    // buildPegConfig — null-fallback handling
    // ------------------------------------------------------------------

    @Test
    void buildPegConfig_nullSubFields_useDefaults() {
        // enabledTypes/offsetMode/refAction/phaseAction null, cascade <= 0.
        MatchingProperties.Peg peg = new MatchingProperties.Peg(
                true, null, null, null, null, 0, 0L);
        PegConfig config = MatchingPolicyResolver.buildPegConfig(peg);

        assertThat(config.enabled()).isTrue();
        assertThat(config.offsetMode()).isEqualTo(OffsetMode.NO_OFFSET);
        assertThat(config.unavailableRefAction()).isEqualTo(UnavailableRefAction.ACCEPT_AND_HOLD);
        assertThat(config.nonContPhaseAction()).isEqualTo(NonContPhaseAction.HOLD_DORMANT);
        assertThat(config.cascadeDepthLimit()).isEqualTo(8);
        // null/empty enabled-types defaults to all four peg types.
        assertThat(config.enabledTypes()).containsExactlyInAnyOrder(
                PegType.BID_PEG.wireValue(), PegType.ASK_PEG.wireValue(),
                PegType.MID_PEG.wireValue(), PegType.MARKET_PEG.wireValue());
    }

    @Test
    void buildPegConfig_explicitSubFields_areMapped() {
        MatchingProperties.Peg peg = new MatchingProperties.Peg(
                false,
                List.of("bid_peg", "MID_PEG", "unknown-ignored"),
                MatchingProperties.Peg.OffsetMode.ANY_OFFSET,
                MatchingProperties.Peg.UnavailableReferenceAction.REJECT,
                MatchingProperties.Peg.NonContinuousPhaseAction.REJECT,
                16, 10_000L);
        PegConfig config = MatchingPolicyResolver.buildPegConfig(peg);

        assertThat(config.enabled()).isFalse();
        assertThat(config.offsetMode()).isEqualTo(OffsetMode.ANY_OFFSET);
        assertThat(config.unavailableRefAction()).isEqualTo(UnavailableRefAction.REJECT);
        assertThat(config.nonContPhaseAction()).isEqualTo(NonContPhaseAction.REJECT);
        assertThat(config.cascadeDepthLimit()).isEqualTo(16);
        // case-insensitive parse, unknown ignored.
        assertThat(config.enabledTypes()).containsExactlyInAnyOrder(
                PegType.BID_PEG.wireValue(), PegType.MID_PEG.wireValue());
    }

    // ------------------------------------------------------------------
    // resolveTickSize — first positive instrument on the shard wins
    // ------------------------------------------------------------------

    private static InstrumentsProperties.InstrumentConfig inst(
            final int id, final int tickSize, final int shard) {
        return new InstrumentsProperties.InstrumentConfig(
                id, "SYM" + id, tickSize, null, null, null, null, null, null, null,
                shard, null, null, null);
    }

    @Test
    void resolveTickSize_firstPositiveOnShardWins() {
        MatchingProperties.Peg peg = new MatchingProperties.Peg(
                true, null, null, null, null, 8, 5L);
        List<InstrumentsProperties.InstrumentConfig> instruments = List.of(
                inst(1, 0, 0),    // shard 0 but tick 0 — skipped
                inst(2, 25, 0),   // shard 0, positive (0.0025) — wins
                inst(3, 50, 0));  // later, ignored

        assertThat(MatchingPolicyResolver.resolveTickSize(instruments, 0, peg)).isEqualTo(2_500_000L);
    }

    @Test
    void resolveTickSize_noMatch_fallsBackToOne_thePegDefaultTickBeingRetired() {
        // T-0290: peg.default-tick-size is retired (the validator refuses it), so it is not read.
        MatchingProperties.Peg peg = new MatchingProperties.Peg(
                true, null, null, null, null, 8, 7L);
        // Only shard-1 instruments configured; resolving shard 0 falls through.
        List<InstrumentsProperties.InstrumentConfig> instruments = List.of(inst(1, 10, 1));

        assertThat(MatchingPolicyResolver.resolveTickSize(instruments, 0, peg)).isEqualTo(1L);
    }

    @Test
    void resolveTickSize_nullInstrumentsAndZeroPegDefault_fallsBackToOne() {
        MatchingProperties.Peg peg = new MatchingProperties.Peg(
                true, null, null, null, null, 8, 0L);
        assertThat(MatchingPolicyResolver.resolveTickSize(null, 0, peg)).isEqualTo(1L);
    }
}
