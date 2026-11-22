/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.matching.BookDeltaBufferPool;
import com.soliscode.market.matching.MutableBookDelta;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0423: the `BookDelta` pool Topologies A, B and C make from the market-data settings.
@Tag("unit")
class BookDeltaPoolsTest {

    private static MarketDataProperties md(final int poolSize, final @Nullable List<FieldGroup> fields,
                                           final MarketDataProperties.@Nullable Incremental incremental) {
        return new MarketDataProperties(0, 5, 1, poolSize, 4096, fields, 256, null, incremental, null, null, null);
    }

    private static int buffers(final BookDeltaBufferPool pool) {
        int count = 0;
        while (pool.claim() != null) {
            count++;
        }
        return count;
    }

    @Test
    @DisplayName("the pool has pool-size buffers of max-delta-entries, with order counts when ORDER_COUNT is on")
    void fromTheSettings() {
        BookDeltaBufferPool pool = BookDeltaPools.fromSettings(md(12, List.of(FieldGroup.ORDER_COUNT),
                new MarketDataProperties.Incremental(true, 7, 0, 1024)));
        MutableBookDelta first = pool.claim();
        assertThat(first.maxEntries()).isEqualTo(7);
        assertThat(first.orderCountEnabled()).isTrue();
        assertThat(1 + buffers(pool)).isEqualTo(12);
    }

    @Test
    @DisplayName("unset, the pool has 256 buffers of the default entries, without order counts")
    void defaults() {
        BookDeltaBufferPool pool = BookDeltaPools.fromSettings(md(0, null, null));
        MutableBookDelta first = pool.claim();
        assertThat(first.maxEntries())
                .isEqualTo(MarketDataProperties.Incremental.disabled().maxDeltaEntries());
        assertThat(first.orderCountEnabled()).isFalse();
        assertThat(1 + buffers(pool)).isEqualTo(BookDeltaPools.DEFAULT_POOL_SIZE);

        assertThat(BookDeltaPools.fromSettings(md(3, List.of(FieldGroup.ORDER_COUNT), null)).claim()
                .orderCountEnabled()).isTrue();
        assertThat(BookDeltaPools.fromSettings(md(3, List.of(), null)).claim().orderCountEnabled()).isFalse();
        assertThat(buffers(BookDeltaPools.fromSettings(null))).isEqualTo(BookDeltaPools.DEFAULT_POOL_SIZE);
    }
}
