package com.soliscode.market.session;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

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
        // Rebuild-from moved up to the reported position.
        assertThat(positions.rebuildFrom()).isEqualTo(1_000L);
        assertThat(reader.rebuilt()).isTrue();
        // Filter primed with the high-water seq for shard 0.
        verify(duplicateEventFilter).primeFromCatchUp(0, 30L);
        // Every event with a known context replayed through the builder.
        verify(execReportBuilder, org.mockito.Mockito.times(3))
                .build(any(MatchingEvent.class), any(MutableOrderContext.class), eq(0));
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
                .build(any(MatchingEvent.class), any(MutableOrderContext.class), eq(0));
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
                .build(any(MatchingEvent.class), any(MutableOrderContext.class), anyInt());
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
                .build(any(MatchingEvent.class), any(MutableOrderContext.class), anyInt());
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

        assertThat(openedAt[0]).isEqualTo(7L);
        assertThat(positions.rebuildFrom()).isEqualTo(9L);
    }
}
