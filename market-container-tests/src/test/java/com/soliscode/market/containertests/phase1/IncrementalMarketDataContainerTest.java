/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.containertests.phase1;

import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.soliscode.market.containertests.ContainerTestBase;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase 1 container test: incremental market data delivery (Feature 026).
///
/// A subscriber using MDUpdateType=1 (incremental refresh) receives a full-refresh
/// baseline (35=W) on subscribe, then a 35=X incremental with monotonically
/// increasing RptSeq when the book changes. Covers AC-CT-07.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IncrementalMarketDataContainerTest extends ContainerTestBase {

    /// FIX tag 265 — `MDUpdateType` (top-level; not in [FixTags] yet).
    private static final int MD_UPDATE_TYPE = 265;

    private static final String SYMBOL = "GOOG";

    @BeforeAll
    static void startContainers() throws Exception {
        startPhase1Containers();
    }

    @BeforeEach
    void resetCaptured() {
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }

    @Test
    void incrementalSubscriptionReceivesBaselineThenDelta() throws Exception {
        // Subscribe with MDUpdateType=1 (incremental)
        marketDataClient.subscribeIncremental(SYMBOL);

        // Initial 35=W baseline arrives with empty book
        FixView baseline = marketDataClient.awaitSnapshot(SYMBOL, TEST_TIMEOUT);
        assertThat(baseline.msgType()).isEqualTo("W");
        long baselineRptSeq = baseline.isSetField(FixTags.RPT_SEQ)
                ? baseline.getLong(FixTags.RPT_SEQ) : 0L;

        // Submit a resting order so the book changes
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        NewOrderSingleEncoder buy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol(SYMBOL)
                .side('1')
                .orderType('2')
                .quantity("25")
                .price("200")
                .build();
        orderEntryClient.send(buy);
        orderEntryClient.awaitExecReportWithType(buyId, '0', TEST_TIMEOUT);

        // 35=X incremental arrives with a higher RptSeq
        FixView incremental = marketDataClient.awaitIncremental(SYMBOL, TEST_TIMEOUT);
        assertThat(incremental.msgType()).isEqualTo("X");

        long incrementalRptSeq = incremental.isSetField(FixTags.RPT_SEQ)
                ? incremental.getLong(FixTags.RPT_SEQ) : 0L;
        assertThat(incrementalRptSeq).isGreaterThan(baselineRptSeq);

        // MDUpdateType in the 35=X must be INCREMENTAL_REFRESH (1)
        if (incremental.isSetField(MD_UPDATE_TYPE)) {
            assertThat(incremental.getInt(MD_UPDATE_TYPE)).isEqualTo(1);
        }
    }
}
