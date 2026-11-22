/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import org.junit.jupiter.api.DisplayName;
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

    // ---------------------------------------------------------------- T-0216

    @Test
    @DisplayName("defaults follow request based venues")
    void defaultsFollowRequestBasedVenues() {
        final MarketDataProfile p = MarketDataProfile.defaults();
        assertThat(p.updateTypeMismatch()).isEqualTo(MarketDataProfile.UpdateTypeMismatch.REJECT);
        assertThat(p.entryTypePolicy()).isEqualTo(MarketDataProfile.EntryTypePolicy.HONOUR_REQUEST);
        assertThat(p.slowConsumerPolicy()).isEqualTo(MarketDataProfile.SlowConsumerPolicy.RESYNC_AFTER_DROP);
        assertThat(p.offers(true)).isTrue();
        assertThat(p.offers(false)).isTrue();
    }

    @Test
    @DisplayName("snapshot models and conflation do not offer incremental")
    void snapshotModelsAndConflationDoNotOfferIncremental() {
        assertThat(t0216Profile(MarketDataProfile.DeliveryModel.SNAPSHOT_ONLY, 0L).offersIncremental()).isFalse();
        assertThat(t0216Profile(MarketDataProfile.DeliveryModel.PERIODIC_FULL, 0L).offersIncremental()).isFalse();
        assertThat(t0216Profile(MarketDataProfile.DeliveryModel.EVENTUALLY_CONSISTENT, 1_000_000L)
                .offersIncremental()).isFalse();
        assertThat(t0216Profile(MarketDataProfile.DeliveryModel.SNAPSHOT_ONLY, 0L).offersFullRefresh()).isTrue();
    }

    @Test
    @DisplayName("incremental only does not offer full refresh and serves everyone incrementally")
    void incrementalOnlyDoesNotOfferFullRefreshAndServesEveryoneIncrementally() {
        final MarketDataProfile p = t0216Profile(MarketDataProfile.DeliveryModel.INCREMENTAL_ONLY, 0L);
        assertThat(p.offers(false)).isFalse();
        assertThat(p.effectiveIncremental(false)).isTrue();
        assertThat(p.effectiveIncremental(true)).isTrue();
    }

    @Test
    @DisplayName("effective mode is the request when offered otherwise the venues")
    void effectiveModeIsTheRequestWhenOfferedOtherwiseTheVenues() {
        assertThat(MarketDataProfile.defaults().effectiveIncremental(true)).isTrue();
        assertThat(MarketDataProfile.defaults().effectiveIncremental(false)).isFalse();
        assertThat(t0216Profile(MarketDataProfile.DeliveryModel.SNAPSHOT_ONLY, 0L).effectiveIncremental(true))
                .isFalse();
    }

    @Test
    @DisplayName("withers change one policy each")
    void withersChangeOnePolicyEach() {
        final MarketDataProfile p = MarketDataProfile.defaults()
                .withUpdateTypeMismatch(MarketDataProfile.UpdateTypeMismatch.VENUE_MODEL_WINS)
                .withEntryTypePolicy(MarketDataProfile.EntryTypePolicy.IGNORE_REQUEST)
                .withSlowConsumerPolicy(MarketDataProfile.SlowConsumerPolicy.DISCONNECT);
        assertThat(p.updateTypeMismatch()).isEqualTo(MarketDataProfile.UpdateTypeMismatch.VENUE_MODEL_WINS);
        assertThat(p.entryTypePolicy()).isEqualTo(MarketDataProfile.EntryTypePolicy.IGNORE_REQUEST);
        assertThat(p.slowConsumerPolicy()).isEqualTo(MarketDataProfile.SlowConsumerPolicy.DISCONNECT);
        assertThat(p.deliveryModel()).isEqualTo(MarketDataProfile.defaults().deliveryModel());
    }

    /// T-0259 — a session's own conflation decides what it is offered: a conflated session is
    /// not offered incrementals, whatever the venue's setting, and an unconflated one is.
    @Test
    @DisplayName("what a session is offered follows its own conflation")
    void whatASessionIsOfferedFollowsItsOwnConflation() {
        final MarketDataProfile conflating = t0216Profile(MarketDataProfile.DeliveryModel.EVENTUALLY_CONSISTENT,
                250_000_000L);
        final MarketDataProfile notConflating = t0216Profile(MarketDataProfile.DeliveryModel.EVENTUALLY_CONSISTENT,
                0L);

        assertThat(conflating.offers(true)).as("the venue's own setting").isFalse();
        assertThat(conflating.offers(true, false)).as("an unconflated session on a conflating venue").isTrue();
        assertThat(notConflating.offers(true, true)).as("a conflated session on a venue that does not").isFalse();
        assertThat(notConflating.offers(false, true)).as("full refresh is offered either way").isTrue();
        assertThat(notConflating.effectiveIncremental(true, true)).isFalse();
        assertThat(conflating.effectiveIncremental(true, false)).isTrue();
    }

    private static MarketDataProfile t0216Profile(final MarketDataProfile.DeliveryModel model,
                                                  final long conflationNanos) {
        final MarketDataProfile d = MarketDataProfile.defaults();
        return new MarketDataProfile(model, d.refreshIntervalNanos(), conflationNanos, 0L, 0,
                d.subscribeConsistency(), d.recoveryMode(), 0, d.replayRequestCarrier());
    }
}
