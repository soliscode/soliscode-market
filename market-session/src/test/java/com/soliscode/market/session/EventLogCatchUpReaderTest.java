/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InMemoryInstrumentService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Unit tests for [EventLogCatchUpReader] (T-0164), the start-up rebuild of ADR 045. A fake
/// `EventLogTailerSupplier`/`EventLogTailer` feeds a fixed sequence of `MatchingEvent`s at
/// positions 1, 2, …; the rebuild's replay up to the reported position, the move of
/// rebuild-from, duplicate filter priming, and error wrapping are verified.
@Tag("unit")
class EventLogCatchUpReaderTest {

    @TempDir
    Path tempDir;

    private SessionJournalPosition positions;
    private OrderContextStore orderContextStore;
    private ArtioExecutionReportBuilder execReportBuilder;
    private DuplicateEventFilter duplicateEventFilter;

    @BeforeEach
    void setUp() throws IOException {
        positions = SessionJournalPosition.open(tempDir.resolve("positions"));
        positions.initialise(0L, 1_000L); // every event of the tests was reported
        orderContextStore = new OrderContextStore();
        execReportBuilder = mock(ArtioExecutionReportBuilder.class);
        duplicateEventFilter = mock(DuplicateEventFilter.class);
    }

    private static MatchingEvent event(final long orderId, final long seqNo, final String clOrdId) {
        return event(1, orderId, seqNo, clOrdId);
    }

    private static MatchingEvent event(final int eventType, final long orderId, final long seqNo,
                                       final String clOrdId) {
        return new MatchingEvent() {
            @Override public int eventType() { return eventType; }
            @Override public long orderId() { return orderId; }
            @Override public int execType() { return 2; }
            @Override public long fillPrice() { return 10_000L; }
            @Override public long fillQuantity() { return 5L; }
            @Override public long leavesQuantity() { return 0L; }
            @Override public long cumulativeQuantity() { return 5L; }
            @Override public long eventSeqNo() { return seqNo; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return clOrdId; }
        };
    }

    /// Fake tailer draining a fixed deque, the events at positions 1, 2, …, returning null at the tail.
    private static final class FakeTailer implements EventLogTailer {
        private final Deque<MatchingEvent> events;
        private long position;

        FakeTailer(final Deque<MatchingEvent> eventsArg, final long ignored) {
            this.events = eventsArg;
        }

        @Override public MatchingEvent poll() {
            MatchingEvent next = events.poll();
            if (next != null) {
                position++;
            }
            return next;
        }

        @Override public long currentPosition() {
            return position;
        }
    }

    private MutableOrderContext makeCtx(final long orderId, final String clOrdId) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, 1, 0, 0, 0,
                10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACC1");
    }

    @Test
    @DisplayName("catch up replays all events advances watermark primes filter")
    void catchUpReplaysAllEventsAdvancesWatermarkPrimesFilter() {
        orderContextStore.put(makeCtx(1L, "ORD-1"));
        orderContextStore.put(makeCtx(2L, "ORD-2"));

        Deque<MatchingEvent> events = new ArrayDeque<>(List.of(
                event(1L, 10L, "ORD-1"),
                event(2L, 25L, "ORD-2"),
                event(1L, 30L, "ORD-1")));
        var reader = new EventLogCatchUpReader(
                positions, orderContextStore, execReportBuilder, duplicateEventFilter,
                1, position -> new FakeTailer(events, 4096L));

        EventLogCatchUpReader.CatchUpResult result = reader.catchUp();

        assertThat(result.eventCount()).isEqualTo(3);
        assertThat(result.highWatermark()).isEqualTo(30L);
        assertThat(reader.rebuilt()).as("T-0182: not until it is completed").isFalse();
        reader.complete();
        // Rebuild-from moved up to the reported position.
        assertThat(positions.rebuildFrom()).isEqualTo(1_000L);
        assertThat(reader.rebuilt()).isTrue();
        // Filter primed with the high-water seq for shard 0.
        verify(duplicateEventFilter).primeFromCatchUp(0, 30L);
        // Every event with a known context replayed through the builder.
        verify(execReportBuilder, org.mockito.Mockito.times(3))
                .rebuild(any(MatchingEvent.class), any(MutableOrderContext.class), any());
    }

    @Test
    @DisplayName("catch up skips venue state events even when their id collides with an order")
    void catchUpSkipsVenueStateEventsEvenWhenTheirIdCollidesWithAnOrder() {
        // T-0190: PHASE_CHANGE / KILL_SWITCH_ACK / PRICE_REFERENCE carry an instrument or target id
        // in orderId; order 1 exists, and none of them may be replayed as its execution report.
        orderContextStore.put(makeCtx(1L, "ORD-1"));
        Deque<MatchingEvent> events = new ArrayDeque<>(List.of(
                event(EventType.PHASE_CHANGE.wireValue(), 1L, 0L, ""),
                event(EventType.KILL_SWITCH_ACK.wireValue(), 1L, 0L, ""),
                event(EventType.PRICE_REFERENCE.wireValue(), 1L, 0L, ""),
                event(1L, 10L, "ORD-1")));
        var reader = new EventLogCatchUpReader(
                positions, orderContextStore, execReportBuilder, duplicateEventFilter,
                1, position -> new FakeTailer(events, 4096L));

        EventLogCatchUpReader.CatchUpResult result = reader.catchUp();

        assertThat(result.eventCount()).isEqualTo(1);
        verify(execReportBuilder, org.mockito.Mockito.times(1))
                .rebuild(any(MatchingEvent.class), any(MutableOrderContext.class), any());
    }

    @Test
    @DisplayName("catch up event without context is counted but skips build")
    void catchUpEventWithoutContextIsCountedButSkipsBuild() {
        // Only orderId 1 has a context; orderId 99 does not.
        orderContextStore.put(makeCtx(1L, "ORD-1"));

        Deque<MatchingEvent> events = new ArrayDeque<>(List.of(
                event(1L, 10L, "ORD-1"),
                event(99L, 20L, "ORD-99")));
        var reader = new EventLogCatchUpReader(
                positions, orderContextStore, execReportBuilder, duplicateEventFilter,
                1, position -> new FakeTailer(events, 200L));

        EventLogCatchUpReader.CatchUpResult result = reader.catchUp();

        assertThat(result.eventCount()).isEqualTo(2);
        assertThat(result.highWatermark()).isEqualTo(20L);
        // Build invoked exactly once — only for the event with a known context.
        verify(execReportBuilder, org.mockito.Mockito.times(1))
                .rebuild(any(MatchingEvent.class), any(MutableOrderContext.class), any());
    }

    @Test
    @DisplayName("catch up empty log counts zero still primes filter")
    void catchUpEmptyLogCountsZeroStillPrimesFilter() {
        var reader = new EventLogCatchUpReader(
                positions, orderContextStore, execReportBuilder, duplicateEventFilter,
                1, position -> new FakeTailer(new ArrayDeque<>(), 0L));

        EventLogCatchUpReader.CatchUpResult result = reader.catchUp();

        assertThat(result.eventCount()).isZero();
        assertThat(result.highWatermark()).isZero();
        verify(execReportBuilder, never())
                .rebuild(any(MatchingEvent.class), any(MutableOrderContext.class), any());
        verify(duplicateEventFilter).primeFromCatchUp(0, 0L);
    }

    @Test
    @DisplayName("catch up poll throws wrapped as runtime exception")
    void catchUpPollThrowsWrappedAsRuntimeException() {
        EventLogTailer throwingTailer = new EventLogTailer() {
            @Override public MatchingEvent poll() {
                throw new IllegalStateException("queue corrupt");
            }

            @Override public long currentPosition() {
                return 0L;
            }
        };
        var reader = new EventLogCatchUpReader(
                positions, orderContextStore, execReportBuilder, duplicateEventFilter,
                1, position -> throwingTailer);

        assertThatThrownBy(reader::catchUp)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Event-journal rebuild failed")
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThatThrownBy(reader::complete).as("T-0182: a failed rebuild cannot be completed")
                .isInstanceOf(IllegalStateException.class);
        assertThat(reader.rebuilt()).isFalse();
    }

    /// ADR 045: events after the reported position are left for the poller, which reports them.
    @Test
    @DisplayName("catch up applies only up to the reported position")
    void catchUpAppliesOnlyUpToTheReportedPosition() {
        orderContextStore.put(makeCtx(1L, "ORD-1"));
        positions.initialise(0L, 2L);
        Deque<MatchingEvent> events = new ArrayDeque<>(List.of(
                event(1L, 0L, "ORD-1"), event(1L, 0L, "ORD-1"), event(1L, 0L, "ORD-1")));
        var reader = new EventLogCatchUpReader(
                positions, orderContextStore, execReportBuilder, duplicateEventFilter,
                1, position -> new FakeTailer(events, 0L));

        EventLogCatchUpReader.CatchUpResult result = reader.catchUp();

        reader.complete();

        assertThat(result.eventCount()).isEqualTo(2);
        assertThat(positions.rebuildFrom()).isEqualTo(2L);
        assertThat(positions.reported()).isEqualTo(2L);
    }

    /// ADR 045: the rebuild reads after rebuild-from.
    @Test
    @DisplayName("catch up reads after rebuild from")
    void catchUpReadsAfterRebuildFrom() {
        positions.initialise(7L, 9L);
        long[] openedAt = new long[1];
        var reader = new EventLogCatchUpReader(
                positions, orderContextStore, execReportBuilder, duplicateEventFilter,
                1, position -> {
                    openedAt[0] = position;
                    return new FakeTailer(new ArrayDeque<>(), 0L);
                });

        reader.catchUp();
        reader.complete();

        assertThat(openedAt[0]).isEqualTo(7L);
        assertThat(positions.rebuildFrom()).isEqualTo(9L);
    }

    // --- T-0182: the last-trade updates wait for RFQ's catch-up, and the poller for both ---

    @Test
    @DisplayName("T-0182: the rebuild updates the orders, and keeps the last-trade updates back")
    void theRebuildKeepsTheLastTradeUpdatesBack() {
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(instrument(1), Principal.SYSTEM);
        LastTradePriceCache prices = new LastTradePriceCache(16);
        MutableOrderContext ctx = makeCtx(1L, "ORD-1");
        orderContextStore.put(ctx);
        Deque<MatchingEvent> events = new ArrayDeque<>(List.of(event(1L, 10L, "ORD-1")));
        var reader = new EventLogCatchUpReader(positions, orderContextStore,
                new ArtioExecutionReportBuilder(new ExecIdGenerator(0), new DuplicateEventFilter(2), instruments,
                        prices), duplicateEventFilter, 1, position -> new FakeTailer(events, 0L));

        reader.catchUp();

        assertThat(ctx.cumQty()).isEqualTo(5L);
        assertThat(prices.getLastPrice(1)).as("not applied yet").isZero();
        assertThat(reader.rebuilt()).as("the poller still waits").isFalse();
    }

    @Test
    @DisplayName("T-0182: completing it applies the updates in order, after RFQ's, for instruments known by then")
    void completingItAppliesTheUpdatesInOrderAfterRfqs() {
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        LastTradePriceCache prices = new LastTradePriceCache(16);
        ArtioExecutionReportBuilder builder = spy(new ArtioExecutionReportBuilder(new ExecIdGenerator(0),
                new DuplicateEventFilter(2), instruments, prices));
        orderContextStore.put(makeCtx(1L, "ORD-1"));
        Deque<MatchingEvent> events = new ArrayDeque<>(List.of(fill(10L, 10_100L), fill(11L, 10_000L)));
        var reader = new EventLogCatchUpReader(positions, orderContextStore, builder, duplicateEventFilter, 1,
                position -> new FakeTailer(events, 0L));

        reader.catchUp();
        verify(builder, never()).lastTrade(anyInt(), anyLong());
        prices.updateRfq(1, 20_000L);
        instruments.applyInstrumentCreated(instrument(1), Principal.SYSTEM); // known only since the rebuild
        reader.complete();

        InOrder order = inOrder(builder);
        order.verify(builder).lastTrade(1, 10_100L);
        order.verify(builder).lastTrade(1, 10_000L);
        assertThat(prices.getLastPrice(1)).isEqualTo(10_000L);
        assertThat(prices.get(1).lastUpdateSource()).as("updated last by the order fill").isZero();

        prices.updateRfq(1, 20_000L);
        reader.complete();
        verify(builder, times(2)).lastTrade(anyInt(), anyLong()); // each is applied once
        assertThat(prices.get(1).lastUpdateSource()).isEqualTo(1);

        builder.lastTrade(2, 5_000L);
        assertThat(prices.get(2)).as("an instrument the venue does not have").isNull();
    }

    @Test
    @DisplayName("T-0182: a start stopped after the rebuild loses nothing: the next one has the same fill once, and "
            + "its last-trade update")
    void aStartStoppedAfterTheRebuildLosesNothing() {
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(instrument(1), Principal.SYSTEM);
        try (OrderContextLogWriter log = new OrderContextLogWriter(tempDir.resolve("contexts").toString())) {
            log.appendPut(makeCtx(1L, "ORD-1"));
            for (int start = 1; start <= 3; start++) { // the first two are stopped before they are completed
                LastTradePriceCache prices = new LastTradePriceCache(16);
                OrderContextStore store = new OrderContextStore();
                log.replayInto(store);
                store.setLogWriter(log);
                Deque<MatchingEvent> events = new ArrayDeque<>(List.of(fill(10L, 10_000L)));
                var reader = new EventLogCatchUpReader(positions, store, new ArtioExecutionReportBuilder(
                        new ExecIdGenerator(0), new DuplicateEventFilter(2), instruments, prices),
                        duplicateEventFilter, 1, position -> new FakeTailer(events, 0L));

                assertThat(reader.catchUp().eventCount()).as("start %d", start).isEqualTo(1);
                assertThat(Objects.requireNonNull(store.get(1L)).cumQty()).as("start %d", start).isEqualTo(5L);
                assertThat(positions.rebuildFrom()).as("start %d: not moved", start).isZero();
                if (start == 3) {
                    prices.updateRfq(1, 20_000L);
                    reader.complete();
                    assertThat(prices.getForPriceBand(1)).isEqualTo(10_000L);
                    assertThat(positions.rebuildFrom()).isEqualTo(1_000L);
                }
            }
            OrderContextStore next = new OrderContextStore();
            log.replayInto(next);
            assertThat(Objects.requireNonNull(next.get(1L)).cumQty()).as("recorded").isEqualTo(5L);
            assertThat(Objects.requireNonNull(next.get(1L)).fillStateAsOf()).isEqualTo(1_000L);
        }
    }

    @Test
    @DisplayName("T-0182: partway through the last-trade updates the rebuild is not done, and nothing is recorded")
    void partwayThroughTheLastTradeUpdatesNothingIsDone() {
        InMemoryInstrumentService real = new InMemoryInstrumentService();
        real.applyInstrumentCreated(instrument(1), Principal.SYSTEM);
        InMemoryInstrumentService instruments = spy(real);
        LastTradePriceCache prices = new LastTradePriceCache(16);
        OrderContextStore store = new OrderContextStore();
        store.put(makeCtx(1L, "ORD-1"));
        OrderContextLogWriter log = mock(OrderContextLogWriter.class);
        store.setLogWriter(log);
        Deque<MatchingEvent> events = new ArrayDeque<>(List.of(fill(10L, 10_000L), fill(11L, 11_000L)));
        var reader = new EventLogCatchUpReader(positions, store, new ArtioExecutionReportBuilder(
                new ExecIdGenerator(0), new DuplicateEventFilter(2), instruments, prices),
                duplicateEventFilter, 1, position -> new FakeTailer(events, 0L));
        assertThat(reader.catchUp().eventCount()).isEqualTo(2);
        prices.updateRfq(1, 20_000L);

        List<Long> before = new ArrayList<>(); // the band's price before each update
        when(instruments.findInstrument(1)).thenAnswer(call -> {
            before.add(prices.getForPriceBand(1));
            assertThat(reader.rebuilt()).as("update %d", before.size()).isFalse();
            assertThat(positions.rebuildFrom()).as("update %d", before.size()).isZero();
            verify(log, never()).appendFillState(any(), anyLong());
            return call.callRealMethod();
        });
        reader.complete();

        assertThat(before).containsExactly(20_000L, 10_000L);
        assertThat(prices.getForPriceBand(1)).isEqualTo(11_000L);
        assertThat(reader.rebuilt()).isTrue();
        assertThat(positions.rebuildFrom()).isEqualTo(1_000L);
        verify(log).appendFillState(any(), anyLong());
    }

    private static MatchingEvent fill(final long seqNo, final long price) {
        MatchingEvent event = mock(MatchingEvent.class);
        when(event.eventType()).thenReturn(1);
        when(event.orderId()).thenReturn(1L);
        when(event.execType()).thenReturn(2);
        when(event.fillPrice()).thenReturn(price);
        when(event.fillQuantity()).thenReturn(5L);
        when(event.eventSeqNo()).thenReturn(seqNo);
        when(event.clOrdId()).thenReturn("ORD-1");
        return event;
    }

    private static Instrument instrument(final int id) {
        return new Instrument(id, "SYM" + id, 1, 0, 0, 1, 0, TradingMode.ORDER, 0, 0, false, null, 0, 0, false,
                false, "DEFAULT", 0, 0);
    }

    // --- T-0378: the rebuild leaves requests as the context log left them ---

    private static MatchingEvent execEvent(final long orderId, final long seqNo, final int execType,
                                           final long leaves, final int refusedCommandType) {
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return orderId; }
            @Override public int execType() { return execType; }
            @Override public long fillPrice() { return 0L; }
            @Override public long fillQuantity() { return 0L; }
            @Override public long leavesQuantity() { return leaves; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return seqNo; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return ""; }
            @Override public int refusedCommandType() { return refusedCommandType; }
        };
    }

    private static ArtioExecutionReportBuilder realBuilder() {
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        return new ArtioExecutionReportBuilder(new ExecIdGenerator(0), new DuplicateEventFilter(2), instruments,
                new LastTradePriceCache(16));
    }

    /// The previous run confirmed RPL-1 (its REPLACE event is in the window) and accepted RPL-2,
    /// still pending when it stopped. RPL-1's confirmation must not be taken for RPL-2's.
    @Test
    @DisplayName("an earlier replace's confirmation in the window leaves the later pending replace as replayed")
    void anEarlierReplacesConfirmationInTheWindowLeavesTheLaterPendingReplace() {
        MutableOrderContext ctx = makeCtx(1L, "RPL-1");
        orderContextStore.put(ctx);
        OrderContext rpl2Terms = new OrderContext(1L, "RPL-2", 1, 1, 0, 0, 0,
                20000L, 5L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        ctx.restoreRequest(PendingRequestCodec.recovered(true, "RPL-2", "RPL-1", "ORD-1", false, (byte) 0, 0,
                0L, false, 0, rpl2Terms));
        Deque<MatchingEvent> events = new ArrayDeque<>(List.of(
                execEvent(1L, 10L, ExecType.REPLACE.wireValue(), 10L, 0)));
        var reader = new EventLogCatchUpReader(positions, orderContextStore, realBuilder(), duplicateEventFilter,
                1, position -> new FakeTailer(events, 0L));

        reader.catchUp();

        MutableOrderContext.PendingRequest pending = ctx.pendingRequest();
        assertThat(pending).as("RPL-2 still pending").isNotNull();
        assertThat(Objects.requireNonNull(pending).requestClOrdId()).isEqualTo("RPL-2");
        assertThat(ctx.isPendingReplace()).isTrue();
        assertThat(ctx.price()).as("RPL-2's terms not taken").isEqualTo(10000L);
        assertThat(ctx.leavesQty()).as("the event's leaves still applied").isEqualTo(10L);
    }

    /// A refusal of a cancel in the window (ADR 038) is not the order's rejection: the order stays
    /// open, and the refusal still counts towards the watermark the duplicate filter is primed with.
    @Test
    @DisplayName("a refusal in the window leaves the order open and still raises the watermark")
    void aRefusalInTheWindowLeavesTheOrderOpenAndRaisesTheWatermark() {
        MutableOrderContext ctx = makeCtx(1L, "ORD-1");
        orderContextStore.put(ctx);
        Deque<MatchingEvent> events = new ArrayDeque<>(List.of(execEvent(1L, 40L,
                ExecType.REJECTED.wireValue(), 100L,
                CommandType.CANCEL.wireValue())));
        var reader = new EventLogCatchUpReader(positions, orderContextStore, realBuilder(), duplicateEventFilter,
                1, position -> new FakeTailer(events, 0L));

        EventLogCatchUpReader.CatchUpResult result = reader.catchUp();

        assertThat(ctx.closedStatus()).as("still open").isEqualTo((char) 0);
        assertThat(result.highWatermark()).isEqualTo(40L);
        assertThat(result.eventCount()).isEqualTo(1);
    }
}
