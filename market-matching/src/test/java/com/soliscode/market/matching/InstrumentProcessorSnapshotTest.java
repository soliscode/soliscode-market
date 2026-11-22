/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0210: an `InstrumentProcessor`'s snapshot section restores only into an empty processor,
/// carries a transition deferred behind an uncross, and is refused when misaligned.
@Tag("unit")
class InstrumentProcessorSnapshotTest {

    private static final long PX = 100_0000L;

    @Test
    @DisplayName("a snapshot is refused by a processor that already holds an order")
    void aSnapshotIsRefusedByAProcessorThatAlreadyHoldsAnOrder() {
        byte[] bytes = snapshot(new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE));
        TestVenue target = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        target.apply(MatchingCommandFixtures.limitSell(1L, PX, 10));

        assertThatThrownBy(() -> target.processor().restoreSnapshot(SnapshotBuffer.forReading(bytes, 0, bytes.length)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("non-empty processor");
        assertThat(target.engine().asks().orderCount()).as("the order is still there").isEqualTo(1);
    }

    @Test
    @DisplayName("a transition deferred behind an uncross comes back with the snapshot")
    void aTransitionDeferredBehindAnUncrossComesBackWithTheSnapshot() {
        TestVenue source = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        source.apply(MatchingCommandFixtures.limitBuy(1L, PX, 10));
        source.processor().stateStore().transition(TradingState.CLOSING_AUCTION, AuctionSubPhase.UNCROSSING);
        source.apply(transition(TradingState.CLOSED)); // deferred until the uncross completes
        assertThat(source.state()).isEqualTo(TradingState.CLOSING_AUCTION);
        byte[] bytes = snapshot(source);
        TestVenue restored = new TestVenue(TradingState.CLOSED, MaxVolumeAuctionStrategy.INSTANCE);
        restored.processor().restoreSnapshot(SnapshotBuffer.forReading(bytes, 0, bytes.length));

        assertThat(snapshot(restored)).as("the restored processor writes the same section").isEqualTo(bytes);
        assertThat(restored.engine().bids().orderCount()).isEqualTo(1);
        assertThat(restored.state()).isEqualTo(TradingState.CLOSING_AUCTION);
    }

    @Test
    @DisplayName("a snapshot section that does not end with its marker is refused")
    void aSnapshotSectionThatDoesNotEndWithItsMarkerIsRefused() {
        byte[] bytes = snapshot(new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE));
        bytes[bytes.length - 1] ^= 0x5A;
        TestVenue target = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);

        assertThatThrownBy(() -> target.processor().restoreSnapshot(SnapshotBuffer.forReading(bytes, 0, bytes.length)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("misaligned");
    }

    private static byte[] snapshot(final TestVenue venue) {
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(true);
        venue.processor().writeSnapshot(out);
        return out.toByteArray();
    }

    private static MutableMatchingCommand transition(final TradingState target) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(TestVenue.INSTRUMENT).quantity(target.wireValue())
                .displayQuantity(AuctionSubPhase.NONE.wireValue() + 1L);
    }
}
