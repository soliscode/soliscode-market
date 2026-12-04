/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.VenueIds;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0513 (ADR 056, section 5) — a report that is sent again is the report as it was: the view is
/// filled from the event and from the order right after it, with the `ExecID` of the event's
/// record, and nothing is applied to the order, however often it is filled.
@Tag("unit")
class ArtioExecutionReportBuilderFillAgainTest {

    private static final long ORDER_ID = (1L << 48) | 1L;
    private static final long INCARNATION = 0x5A5A_0000_1111_2222L;
    private static final long PX = 101L * PriceScale.UNIT;

    private final ExecIdGenerator counter = new ExecIdGenerator(1_000L);
    private ArtioExecutionReportBuilder builder;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(new Instrument(1, "AAPL", PriceScale.parse("0.01"), 0, 0, 1, 0,
                TradingMode.ORDER, 0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        builder = new ArtioExecutionReportBuilder(counter, new DuplicateEventFilter(2), instruments,
                new LastTradePriceCache(16));
    }

    @Test
    @DisplayName("the view has the event's fill, the order's quantities after it and the record's ExecID; the "
            + "order is left as it is, also when the report is filled twice")
    void theReportIsFilledFromTheOrderAfterTheEvent() {
        MutableOrderContext after = after("CL-2", "CL-1", 60L, 40L, 40L * PX);
        MatchingEvent fill = event(ExecType.PARTIAL_FILL.wireValue(), PX, 40L, 60L, (1L << 48) | 77L);
        MutableOeExecReportView view = new MutableOeExecReportView();

        builder.fillAgain(fill, after, view);
        builder.fillAgain(fill, after, view);

        assertThat(view.execId().toString()).isEqualTo(VenueIds.execId(INCARNATION, 0, 77L));
        assertThat(view.orderId()).isEqualTo(ORDER_ID);
        assertThat(view.clOrdId().toString()).isEqualTo("CL-2");
        assertThat(view.hasFill()).isTrue();
        assertThat(view.lastQty()).isEqualTo(40L);
        assertThat(view.lastPx()).isEqualTo(PX);
        assertThat(view.cumQty()).isEqualTo(40L);
        assertThat(view.leavesQty()).isEqualTo(60L);
        assertThat(view.avgPx()).isEqualTo(PX);
        assertThat(view.symbol().toString()).isEqualTo("AAPL");
        assertThat(view.account().toString()).isEqualTo("ACC-1");

        assertThat(after.cumQty()).as("nothing is applied to the order").isEqualTo(40L);
        assertThat(after.leavesQty()).isEqualTo(60L);
        assertThat(after.averagePrice()).isEqualTo(PX);
        assertThat(after.clOrdId()).isEqualTo("CL-2");
        assertThat(after.prevClOrdId()).isEqualTo("CL-1");
        assertThat(counter.current()).as("the gateway's own count issued no ExecID").isEqualTo(1_000L);
    }

    @Test
    @DisplayName("a replace's report names the ClOrdID before it, and a cancel's leaves nothing open")
    void aReplaceAndACancelAreReportedAsTheyWere() {
        MutableOrderContext after = after("CL-2", "CL-1", 100L, 0L, 0L);
        MutableOeExecReportView view = new MutableOeExecReportView();

        builder.fillAgain(event(ExecType.REPLACE.wireValue(), 0L, 0L, 100L, (2L << 48) | 5L), after, view);
        assertThat(view.execId().toString()).as("shard 1, record 5").isEqualTo(VenueIds.execId(INCARNATION, 1, 5L));
        assertThat(view.clOrdId().toString()).isEqualTo("CL-2");
        assertThat(view.hasOrigClOrdId()).isTrue();
        assertThat(view.origClOrdId().toString()).isEqualTo("CL-1");
        assertThat(view.hasFill()).isFalse();
        assertThat(view.leavesQty()).isEqualTo(100L);

        builder.fillAgain(event(ExecType.CANCELLED.wireValue(), 0L, 0L, 0L, (2L << 48) | 6L), after, view);
        assertThat(view.execId().toString()).isEqualTo(VenueIds.execId(INCARNATION, 1, 6L));
        assertThat(view.leavesQty()).isZero();
        assertThat(after.leavesQty()).as("the order is not closed by the report").isEqualTo(100L);
        assertThat(after.closedStatus()).isEqualTo((char) 0);
    }

    private static MatchingEvent event(final int execType, final long fillPx, final long fillQty, final long leavesQty,
            final long streamEventId) {
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return ORDER_ID; }
            @Override public int execType() { return execType; }
            @Override public long fillPrice() { return fillPx; }
            @Override public long fillQuantity() { return fillQty; }
            @Override public long leavesQuantity() { return leavesQty; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return 9L; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return "CL-2"; }
            @Override public long streamEventId() { return streamEventId; }
            @Override public long logIncarnation() { return INCARNATION; }
        };
    }

    /// The order right after an event, as a replica's record has it.
    private static MutableOrderContext after(final String clOrdId, final String previous, final long open,
            final long done, final long fillValue) {
        ClientBlock block = new ClientBlock();
        assertThat(block.encode(ClientBlock.TYPE_ORDER, new OrderContext(ORDER_ID, "CL-1", 1, 1, 1, 2, 0,
                100L * PriceScale.UNIT, 100L, 0L, 0L, 1, 7, 0L, 5L, null, 0L, (byte) 0, 0, 0L, 0), "ACC-1", "SENDER",
                null)).isTrue();
        return ReadBackInstaller.contextOf(ClientBlock.decode(block.bytes(), 0, block.length()), "AAPL", open, done,
                fillValue, clOrdId, previous);
    }
}
