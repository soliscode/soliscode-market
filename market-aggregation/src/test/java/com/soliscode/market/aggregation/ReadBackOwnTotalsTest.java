/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.Side;

import static com.soliscode.market.aggregation.RecordFeed.CANCEL;
import static com.soliscode.market.aggregation.RecordFeed.command;
import static com.soliscode.market.aggregation.RecordFeed.exec;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0584 (ADR 058, section 4): a producer's state answer carries its own rows of the positions and
/// the daily volumes, which seed the gateway's own stores, and no other producer's.
@Tag("unit")
class ReadBackOwnTotalsTest {

    @Test
    @DisplayName("the producer's own positions and daily volumes round-trip through the state answer, and only "
            + "that producer's rows are in it")
    void ownPositionsAndVolumes() {
        RecordFeed feed = new RecordFeed(new OrderRecords(2, 1_000, 100));
        feed.order(0, 5, 2, 10, RecordFeed.counted(ClientBlock.TYPE_ORDER, (5L << 32) | 40, "S1", "A", 100,
                Side.BUY.wireValue(), 7, 100L, true, NotionalBasis.DEFAULT));
        feed.order(1, 5, 2, 11, RecordFeed.counted(ClientBlock.TYPE_ORDER, (5L << 32) | 41, "S1", "B", 100,
                Side.SELL.wireValue(), 8, 100L, true, NotionalBasis.DEFAULT));
        feed.order(0, 6, 2, 12, RecordFeed.counted(ClientBlock.TYPE_ORDER, (6L << 32) | 42, "S2", "C", 100,
                Side.BUY.wireValue(), 7, 100L, true, NotionalBasis.DEFAULT));
        feed.event(0, command(6, 2, 13, CANCEL, null), exec((5L << 32) | 40, ExecType.PARTIAL_FILL, 10, 1_000L, 90,
                ""));
        feed.event(1, command(6, 2, 14, CANCEL, null), exec((5L << 32) | 41, ExecType.PARTIAL_FILL, 4, 2_000L, 96,
                ""));
        feed.event(0, command(5, 2, 15, CANCEL, null), exec((6L << 32) | 42, ExecType.PARTIAL_FILL, 6, 1_000L, 94,
                ""));

        ReadBackProtocol.State five = ReadBackProtocol.readState(ReadBackProtocol.state(feed.records(), true, 5));

        assertThat(five.orders()).hasSize(2);
        assertThat(five.positions()).containsExactly(new ReadBackProtocol.OwnPosition(7, 4, 10L, 0L),
                new ReadBackProtocol.OwnPosition(8, 4, 0L, 4L));
        assertThat(five.volumes()).containsExactly(
                new ReadBackProtocol.OwnVolume(7, 4, 0, 10L, NotionalBasis.DEFAULT.notional(10, 1_000L)),
                new ReadBackProtocol.OwnVolume(8, 4, 1, 4L, NotionalBasis.DEFAULT.notional(4, 2_000L)));

        ReadBackProtocol.State six = ReadBackProtocol.readState(ReadBackProtocol.state(feed.records(), true, 6));
        assertThat(six.positions()).containsExactly(new ReadBackProtocol.OwnPosition(7, 4, 6L, 0L));
        assertThat(six.volumes()).containsExactly(
                new ReadBackProtocol.OwnVolume(7, 4, 0, 6L, NotionalBasis.DEFAULT.notional(6, 1_000L)));

        ReadBackProtocol.State none = ReadBackProtocol.readState(ReadBackProtocol.state(feed.records(), true, 9));
        assertThat(none.positions()).isEmpty();
        assertThat(none.volumes()).isEmpty();
    }
}
