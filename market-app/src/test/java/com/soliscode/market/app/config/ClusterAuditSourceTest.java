/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.audit.AuditRecord;
import com.soliscode.market.audit.OutputPlace;
import com.soliscode.market.audit.TradeDateFunction;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0524 (ADR 063, section 2; Codex's review) — audit's places of a matching cluster's output: a batch with trades
/// is given with its places; places read with no trade are kept until a write takes them (now and then, alone), so
/// a shard that went quiet still has its last place written; places given are forgotten at the next batch.
@Tag("unit")
class ClusterAuditSourceTest {

    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    private static OutputPlace place(final int shard, final long record) {
        return new OutputPlace(1L, 1L, shard, record, 1, record, record * 10);
    }

    @Test
    @DisplayName("places read with no trade are kept until a write takes them")
    void placesWithNoTradeAreKeptUntilWritten() {
        ClusterAuditSource source = new ClusterAuditSource(() -> {
            throw new AssertionError("not read here");
        }, (shard, incarnation) -> false, TradeDateFunction.UTC);
        List<AuditRecord> batch = new ArrayList<>();
        long now = 10 * SECOND;

        source.beginBatch(batch);
        source.noteRecord(0, place(0, 5L), true);
        source.noteRecord(1, place(1, 7L), false);
        assertThat(source.endBatch(now)).as("one trade").isEqualTo(1);
        assertThat(source.outputPlaces()).containsExactly(place(0, 5L), place(1, 7L));

        source.beginBatch(batch); // the last batch was written: its places are forgotten
        source.noteRecord(1, place(1, 8L), false); // shard 1's last record, and then it goes quiet
        assertThat(source.endBatch(now + SECOND / 2)).as("too soon for the places alone").isZero();
        source.beginBatch(batch);
        assertThat(source.endBatch(now + SECOND / 2 + 1)).isZero();
        assertThat(source.outputPlaces()).as("kept, not dropped").containsExactly(place(1, 8L));

        source.beginBatch(batch);
        assertThat(source.endBatch(now + 2 * SECOND)).as("the places alone, now").isEqualTo(1);
        assertThat(source.outputPlaces()).containsExactly(place(1, 8L));
        source.beginBatch(batch);
        assertThat(source.outputPlaces()).as("written: forgotten").isEmpty();
        assertThat(source.endBatch(now + 4 * SECOND)).as("nothing to give").isZero();
    }
}
