package com.soliscode.market.marketdata.fixmd;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0169 — unit tests for [MarketDataProfile]: the REPLAY ring-size default and
/// the version-keyed [MarketDataProfile.ReplayRequestCarrier] resolution.
final class MarketDataProfileTest {

    @Test
    void defaultsReproducePreSimulatorBehaviour() {
        final MarketDataProfile p = MarketDataProfile.defaults();
        assertThat(p.recoveryMode()).isEqualTo(MarketDataProfile.RecoveryMode.RESUBSCRIBE);
        assertThat(p.replayRequestCarrier()).isEqualTo(MarketDataProfile.ReplayRequestCarrier.AUTO);
        assertThat(p.replayRingSlots()).isZero();
        // Non-positive configured slots fall back to the default ring size.
        assertThat(p.effectiveReplayRingSlots())
                .isEqualTo(MarketDataProfile.DEFAULT_REPLAY_RING_SLOTS);
    }

    @Test
    void effectiveReplayRingSlotsUsesConfiguredValueWhenPositive() {
        final MarketDataProfile p = new MarketDataProfile(
                MarketDataProfile.DeliveryModel.EVENTUALLY_CONSISTENT,
                500L, 0L, 0L, 0,
                MarketDataProfile.SubscribeConsistency.CONSISTENT_CAPTURE,
                MarketDataProfile.RecoveryMode.REPLAY,
                /*replayRingSlots=*/ 256,
                MarketDataProfile.ReplayRequestCarrier.AUTO);
        assertThat(p.effectiveReplayRingSlots()).isEqualTo(256);
    }

    @Test
    void autoCarrierResolvesByFixVersion() {
        final MarketDataProfile.ReplayRequestCarrier auto =
                MarketDataProfile.ReplayRequestCarrier.AUTO;
        // FIX 4.x → 35=V carrier; FIXT.1.1 / FIX 5.0 → 35=BW carrier.
        assertThat(auto.resolve("FIX.4.4"))
                .isEqualTo(MarketDataProfile.ReplayRequestCarrier.MARKET_DATA_REQUEST);
        assertThat(auto.resolve("FIX.4.2"))
                .isEqualTo(MarketDataProfile.ReplayRequestCarrier.MARKET_DATA_REQUEST);
        assertThat(auto.resolve("FIXT.1.1"))
                .isEqualTo(MarketDataProfile.ReplayRequestCarrier.APPLICATION_MESSAGE_REQUEST);
        assertThat(auto.resolve(null))
                .isEqualTo(MarketDataProfile.ReplayRequestCarrier.MARKET_DATA_REQUEST);
    }

    @Test
    void explicitCarrierOverridesVersionDefault() {
        // A concrete carrier is returned regardless of the session's version.
        assertThat(MarketDataProfile.ReplayRequestCarrier.MARKET_DATA_REQUEST.resolve("FIXT.1.1"))
                .isEqualTo(MarketDataProfile.ReplayRequestCarrier.MARKET_DATA_REQUEST);
        assertThat(MarketDataProfile.ReplayRequestCarrier.APPLICATION_MESSAGE_REQUEST.resolve("FIX.4.4"))
                .isEqualTo(MarketDataProfile.ReplayRequestCarrier.APPLICATION_MESSAGE_REQUEST);
    }
}
