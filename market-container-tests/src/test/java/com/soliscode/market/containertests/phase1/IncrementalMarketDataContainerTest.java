package com.soliscode.market.containertests.phase1;

import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.soliscode.market.containertests.ContainerTestBase;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;
import quickfix.field.MDUpdateType;
import quickfix.field.MsgType;
import quickfix.field.RptSeq;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase 1 container test: incremental market data delivery (Feature 026).
///
/// A subscriber using MDUpdateType=1 (incremental refresh) receives a full-refresh
/// baseline (35=W) on subscribe, then a 35=X incremental with monotonically
/// increasing RptSeq when the book changes. Covers AC-CT-07.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IncrementalMarketDataContainerTest extends ContainerTestBase {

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
        Message baseline = marketDataClient.awaitSnapshot(SYMBOL, TEST_TIMEOUT);
        assertThat(baseline.getHeader().getString(MsgType.FIELD)).isEqualTo("W");
        long baselineRptSeq = baseline.isSetField(RptSeq.FIELD)
                ? baseline.getInt(RptSeq.FIELD) : 0L;

        // Submit a resting order so the book changes
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Message buy = NewOrderSingleBuilder.create()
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
        Message incremental = marketDataClient.awaitIncremental(SYMBOL, TEST_TIMEOUT);
        assertThat(incremental.getHeader().getString(MsgType.FIELD)).isEqualTo("X");

        long incrementalRptSeq = incremental.isSetField(RptSeq.FIELD)
                ? incremental.getInt(RptSeq.FIELD) : 0L;
        assertThat(incrementalRptSeq).isGreaterThan(baselineRptSeq);

        // MDUpdateType in the 35=X must be INCREMENTAL_REFRESH (1)
        if (incremental.isSetField(MDUpdateType.FIELD)) {
            assertThat(incremental.getInt(MDUpdateType.FIELD))
                    .isEqualTo(MDUpdateType.INCREMENTAL_REFRESH);
        }
    }
}
