/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.RealTime;
import com.soliscode.market.refdata.InMemoryInstrumentService;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0389 — An order's fill state survives restarts in a row. The context log records no fill
/// state as it changes, and each start-up rebuild (ADR 045) moves rebuild-from up to reported, so
/// the rebuild records each changed order's fill state in the context log first. Each run here
/// is a new store replayed from the same context log, a new report builder and the same positions
/// file; matching's journal is a list read from a position, the events at positions 1, 2, ….
///
/// T-0402: a closed order that comes back from a restart is released after the retention.
@Tag("unit")
class FillStateAcrossRestartsTest {

    private static final long PRICE = 10_000L;

    @TempDir
    Path tempDir;

    private final List<MatchingEvent> journal = new ArrayList<>();

    /// One run of the session layer: its store, replayed from the context log, and its builder.
    private final class Run implements AutoCloseable {
        private final OrderContextLogWriter log;
        private final SessionJournalPosition positions;
        private final OrderContextStore store = new OrderContextStore();
        private final DuplicateEventFilter filter = new DuplicateEventFilter(1);
        private final ArtioExecutionReportBuilder builder = new ArtioExecutionReportBuilder(
                new ExecIdGenerator(0), filter, new InMemoryInstrumentService(), new LastTradePriceCache(16));

        Run() {
            log = new OrderContextLogWriter(tempDir.resolve("ocl").toString());
            positions = SessionJournalPosition.open(tempDir.resolve("positions"));
            if (positions.fresh()) {
                positions.initialise(0L, journal.size());
            }
            log.replayInto(store);
            store.setLogWriter(log);
            EventLogCatchUpReader rebuild =
                    new EventLogCatchUpReader(positions, store, builder, filter, 1, JournalTailer::new);
            rebuild.catchUp();
            rebuild.complete();
        }

        /// Matching reports an event for the order, and this run routes it, as the poller does.
        void routes(final MatchingEvent event) {
            journal.add(event);
            MutableOrderContext ctx = store.get(event.orderId());
            if (ctx != null) {
                builder.rebuild(event, ctx, builder::lastTrade);
            }
            positions.reported(journal.size());
        }

        MutableOrderContext order(final long orderId) {
            MutableOrderContext ctx = store.get(orderId);
            assertThat(ctx).as("order %d held", orderId).isNotNull();
            return Objects.requireNonNull(ctx);
        }

        @Override
        public void close() {
            positions.close();
            log.close();
        }
    }

    /// Reads [#journal] after a position.
    private final class JournalTailer implements EventLogTailer {
        private long position;

        JournalTailer(final long after) {
            this.position = after;
        }

        @Override public @Nullable MatchingEvent poll() {
            if (position >= journal.size()) {
                return null;
            }
            return journal.get((int) position++);
        }

        @Override public long currentPosition() {
            return position;
        }
    }

    private static MutableOrderContext order(final long orderId, final long quantity) {
        OrderContext immutable = new OrderContext(orderId, "ORD-" + orderId, 1, 1, 0, 0, 0,
                PRICE, quantity, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACC1");
    }

    private MatchingEvent event(final long orderId, final ExecType execType, final long fillQty,
                                final long leaves) {
        long seqNo = journal.size() + 1L;
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return orderId; }
            @Override public int execType() { return execType.wireValue(); }
            @Override public long fillPrice() { return PRICE; }
            @Override public long fillQuantity() { return fillQty; }
            @Override public long leavesQuantity() { return leaves; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return seqNo; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return "ORD-" + orderId; }
        };
    }

    @Test
    @DisplayName("fills, a full fill and a cancel from the first run survive two restarts in a row")
    void fillStateFromTheFirstRunSurvivesTwoRestarts() {
        try (Run first = new Run()) {
            first.store.put(order(1L, 100L));
            first.store.put(order(2L, 50L));
            first.store.put(order(3L, 40L));
            first.routes(event(1L, ExecType.PARTIAL_FILL, 30L, 70L));
            first.routes(event(2L, ExecType.FILL, 50L, 0L));
            first.routes(event(3L, ExecType.PARTIAL_FILL, 10L, 30L));
            first.routes(event(3L, ExecType.CANCELLED, 0L, 0L));
        }
        try (Run second = new Run()) {
            assertThat(second.order(1L).cumQty()).as("after one restart").isEqualTo(30L);
            second.routes(event(1L, ExecType.PARTIAL_FILL, 20L, 50L));
        }
        try (Run third = new Run()) {
            MutableOrderContext one = third.order(1L);
            assertThat(one.cumQty()).as("both runs' fills").isEqualTo(50L);
            assertThat(one.leavesQty()).isEqualTo(50L);
            assertThat(one.averagePrice()).isEqualTo(PRICE);
            MutableOrderContext two = third.order(2L);
            assertThat(two.cumQty()).as("the full fill").isEqualTo(50L);
            assertThat(two.leavesQty()).as("still closed").isZero();
            MutableOrderContext three = third.order(3L);
            assertThat(three.cumQty()).isEqualTo(10L);
            assertThat(three.closedStatus()).as("still cancelled").isEqualTo(MutableOrderContext.CLOSED_CANCELLED);
        }
        try (Run fourth = new Run()) {
            assertThat(fourth.order(1L).cumQty()).as("a restart with nothing new").isEqualTo(50L);
            assertThat(fourth.order(2L).leavesQty()).isZero();
        }
    }

    /// A replace confirmed after the fill state was recorded: replay takes its terms after the
    /// record (leaves restated from them), and the rebuild then applies the later fill and the
    /// replace's own leaves.
    @Test
    @DisplayName("a replace after the recorded fill state keeps the fills and takes the replace's leaves")
    void aReplaceAfterTheRecordedFillStateKeepsTheFillsAndTakesItsLeaves() {
        try (Run first = new Run()) {
            first.store.put(order(1L, 100L));
            first.routes(event(1L, ExecType.PARTIAL_FILL, 30L, 70L));
        }
        try (Run second = new Run()) {
            second.routes(event(1L, ExecType.PARTIAL_FILL, 20L, 50L));
            MutableOrderContext one = second.order(1L);
            one.applyTerms(new OrderContext(1L, "ORD-1", 1, 1, 0, 0, 0,
                    PRICE, 200L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0));
            second.routes(event(1L, ExecType.REPLACE, 0L, 150L));
            second.store.replaced(one);
        }
        try (Run third = new Run()) {
            MutableOrderContext one = third.order(1L);
            assertThat(one.quantity()).as("the replace's terms").isEqualTo(200L);
            assertThat(one.cumQty()).as("both runs' fills").isEqualTo(50L);
            assertThat(one.leavesQty()).as("the replace's leaves").isEqualTo(150L);
        }
    }

    /// T-0402: orders closed in the previous run, which its live route registered in memory only,
    /// are rebuilt closed and released after the retention, as a live-closed order is; an open
    /// order is kept.
    @Test
    @DisplayName("orders closed just before the stop are rebuilt closed and released after the retention")
    void ordersClosedJustBeforeTheStopAreReleasedAfterTheRetention() {
        try (Run first = new Run()) {
            first.store.put(order(1L, 100L));
            first.store.put(order(2L, 50L));
            first.store.put(order(3L, 40L));
            first.store.put(order(4L, 30L));
            first.routes(event(1L, ExecType.PARTIAL_FILL, 30L, 70L));
            first.routes(event(2L, ExecType.FILL, 50L, 0L));
            first.routes(event(3L, ExecType.CANCELLED, 0L, 0L));
            first.routes(event(4L, ExecType.EXPIRED, 0L, 0L));
        }
        try (Run second = new Run()) {
            assertThat(second.store.closedContexts()).as("the filled, cancelled and expired orders").isEqualTo(3);
            assertThat(second.store.expire(RealTime.millis() + OrderContextStore.DEFAULT_CONTEXT_RETENTION_MILLIS))
                    .as("released after the retention").isEqualTo(3);
            assertThat(second.store.get(2L)).isNull();
            assertThat(second.store.get(3L)).isNull();
            assertThat(second.store.get(4L)).isNull();
            assertThat(second.order(1L).leavesQty()).as("the open order kept").isEqualTo(70L);
        }
        try (Run third = new Run()) {
            assertThat(third.store.get(2L)).as("the release is in the context log").isNull();
            assertThat(third.store.size()).isEqualTo(1);
            assertThat(third.store.closedContexts()).isZero();
        }
    }

    /// T-0402: an order closed before an earlier restart, whose closed state comes back from the
    /// context log's fill-state record and not from the rebuild, is released after the retention.
    @Test
    @DisplayName("an order replayed closed from its recorded fill state is released after the retention")
    void anOrderReplayedClosedFromItsRecordedFillStateIsReleasedAfterTheRetention() {
        try (Run first = new Run()) {
            first.store.put(order(1L, 50L));
            first.store.put(order(2L, 40L));
            first.routes(event(1L, ExecType.FILL, 50L, 0L));
            first.routes(event(2L, ExecType.CANCELLED, 0L, 0L));
        }
        try (Run second = new Run()) {
            assertThat(second.store.closedContexts()).isEqualTo(2); // stopped within the retention
        }
        try (Run third = new Run()) {
            assertThat(third.order(1L).fillStateAsOf()).as("nothing for it to rebuild").isPositive();
            assertThat(third.store.closedContexts()).isEqualTo(2);
            assertThat(third.store.expire(RealTime.millis() + OrderContextStore.DEFAULT_CONTEXT_RETENTION_MILLIS))
                    .isEqualTo(2);
            assertThat(third.store.size()).isZero();
        }
    }

    /// A restart after the rebuild recorded the fill state but before rebuild-from moved: the
    /// next rebuild reads those events again and must not apply them on top of the record.
    @Test
    @DisplayName("a restart before rebuild-from moved does not apply the recorded fills twice")
    void aRestartBeforeRebuildFromMovedDoesNotApplyTheRecordedFillsTwice() {
        try (Run first = new Run()) {
            first.store.put(order(1L, 100L));
            first.routes(event(1L, ExecType.PARTIAL_FILL, 30L, 70L));
        }
        try (Run second = new Run()) {
            second.positions.rebuildFrom(0L); // as if it stopped before rebuild-from moved
            second.routes(event(1L, ExecType.PARTIAL_FILL, 20L, 50L));
        }
        try (Run third = new Run()) {
            MutableOrderContext one = third.order(1L);
            assertThat(one.cumQty()).as("each fill once").isEqualTo(50L);
            assertThat(one.leavesQty()).isEqualTo(50L);
        }
    }
}
