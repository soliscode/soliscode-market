/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FeedRowTest {

    @Test
    @DisplayName("builder puts envelope first then fields in order")
    void builderPutsEnvelopeFirstThenFieldsInOrder() {
        FeedRow row = FeedRow.builder(2, 99L, 1_700L)
                .string("symbol", "AAPL").int64("qty", 10L).float64("vwap", 1.5).bool("halted", true)
                .string("omitted", null)
                .build();

        assertThat(List.copyOf(row.fields().keySet()))
                .containsExactly("v", "srcSeq", "ts", "symbol", "qty", "vwap", "halted");
        assertThat(row.version()).isEqualTo(2);
        assertThat(row.srcSeq()).isEqualTo(99L);
        assertThat(row.timestampMillis()).isEqualTo(1_700L);
        assertThat(row.fields()).containsEntry("qty", 10L).containsEntry("halted", true);
    }

    @Test
    void rowsAreValueObjects() {
        FeedRow a = FeedRow.builder(1, 1L, 2L).string("k", "x").build();
        FeedRow b = FeedRow.builder(1, 1L, 2L).string("k", "x").build();
        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
        assertThat(a).isNotEqualTo(FeedRow.builder(1, 1L, 2L).string("k", "y").build());
        assertThat(a.toString()).contains("k=x");
    }

    @Test
    @DisplayName("invalid rows are rejected")
    void invalidRowsAreRejected() {
        assertThatThrownBy(() -> FeedRow.builder(0, 1L, 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FeedRow.builder(1, 1L, 1L).int64("srcSeq", 3L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FeedRow.builder(1, 1L, 1L).int64("a", 1L).int64("a", 2L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FeedRow.builder(1, 1L, 1L).int64("bad-name", 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FeedRow.builder(1, 1L, 1L).float64("nan", Double.NaN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FeedRow.builder(1, 1L, 1L).string("1bad", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FeedRow.builder(1, 1L, 1L).build().fields().put("x", 1L))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("feed status renders flat per source columns")
    void feedStatusRendersFlatPerSourceColumns() {
        FeedStatus status = new FeedStatus(
                List.of(new SourceStatus("event-log", true, 12L, 3L, false),
                        new SourceStatus("admin-broadcast", false, -1L, -1L, true)),
                true, 500L, 2L, 7L, 900L);

        FeedRow row = status.toRow();
        assertThat(row.srcSeq()).isEqualTo(7L);
        assertThat(row.fields())
                .containsEntry("sinkAccepting", true).containsEntry("lastCommitTs", 500L)
                .containsEntry("projectionErrors", 2L)
                .containsEntry("eventLogOpen", true).containsEntry("eventLogPos", 12L)
                .containsEntry("eventLogLag", 3L).containsEntry("eventLogGap", false)
                .containsEntry("adminBroadcastOpen", false).containsEntry("adminBroadcastGap", true);
        assertThat(status.source("event-log")).map(SourceStatus::lag).contains(3L);
        assertThat(status.source("missing")).isEmpty();
        assertThat(FeedStatus.camelCase("book-changed")).isEqualTo("bookChanged");
    }
}
