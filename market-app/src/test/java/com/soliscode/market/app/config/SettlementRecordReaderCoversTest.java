/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0523 (ADR 061, section 6): which dates a cut ends: an RFQ marker every date up to its own; a shard's close
/// each date after the one before it, up to its own; a shard's first close its own date alone. (T-0617: tested on
/// its own, the RFQ journal on disk that exercised it in the venue's tests being gone.)
@Tag("unit")
class SettlementRecordReaderCoversTest {

    @Test
    @DisplayName("an RFQ marker ends every date up to its own")
    void anRfqMarkerEndsEveryDateUpToItsOwn() {
        assertThat(SettlementRecordReader.covers(SettlementRecordReader.ANY_EARLIER, 20_260_105L, 20_250_101L))
                .isTrue();
        assertThat(SettlementRecordReader.covers(SettlementRecordReader.ANY_EARLIER, 20_260_105L, 20_260_105L))
                .isTrue();
        assertThat(SettlementRecordReader.covers(SettlementRecordReader.ANY_EARLIER, 20_260_105L, 20_260_106L))
                .isFalse();
    }

    @Test
    @DisplayName("a shard's first close ends its own date alone")
    void aShardsFirstCloseEndsItsOwnDateAlone() {
        assertThat(SettlementRecordReader.covers(0L, 20_260_105L, 20_260_105L)).isTrue();
        assertThat(SettlementRecordReader.covers(0L, 20_260_105L, 20_260_104L)).isFalse();
    }

    @Test
    @DisplayName("a shard's close ends each date after the one before it, up to its own")
    void aShardsCloseEndsEachDateAfterTheOneBeforeIt() {
        assertThat(SettlementRecordReader.covers(20_260_102L, 20_260_105L, 20_260_102L)).isFalse();
        assertThat(SettlementRecordReader.covers(20_260_102L, 20_260_105L, 20_260_103L)).isTrue();
        assertThat(SettlementRecordReader.covers(20_260_102L, 20_260_105L, 20_260_105L)).isTrue();
        assertThat(SettlementRecordReader.covers(20_260_102L, 20_260_105L, 20_260_106L)).isFalse();
    }
}
