/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.BustEvent;
import com.soliscode.market.api.CorrectionEvent;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.eod.TradeDates;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.matching.EventLogWriter;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0246 — the settlement event source: the venue's fills, busts and corrections, each with the
/// account, instrument and side of its order, read from the matching event stream kept in
/// memory or from the matching event log.
class SettlementEventSourceTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);
    private static final long BUY_ORDER = 101L;
    private static final long SELL_ORDER = 202L;
    private static final long UNKNOWN_ORDER = 999L;
    private static final int BUYER = 7;
    private static final int SELLER = 8;
    private static final int MSFT = 2;

    private OrderContextStore contexts;
    private InProcessSettlementCapture capture;
    private TreeMap<LocalDate, Long> cuts;
    private SettlementEventSource source;

    @BeforeEach
    void setUp() {
        contexts = new OrderContextStore();
        contexts.put(context(BUY_ORDER, 0, BUYER));
        contexts.put(context(SELL_ORDER, 1, SELLER));
        capture = new InProcessSettlementCapture(contexts);
        cuts = new TreeMap<>();
        source = new SettlementEventSource(capture, () -> TradeDates.of(cuts, MONDAY.plusDays(1)));
    }

    @Test
    @DisplayName("a trade is one fill for each side with its orders account instrument and side")
    void aTradeIsOneFillForEachSideWithItsOrdersAccountInstrumentAndSide() {
        trade(5L, 10_000L, 30L);

        assertThat(read(0L, Long.MAX_VALUE)).containsExactly(
                new FillEvent(5L, BUY_ORDER, BUYER, MSFT, 0, 10_000L, 30L, 20260106L),
                new FillEvent(5L, SELL_ORDER, SELLER, MSFT, 1, 10_000L, 30L, 20260106L));
        assertThat(source.currentPosition()).isEqualTo(2L);
    }

    @Test
    @DisplayName("events that are not executions and executions with no order context are left out")
    void eventsThatAreNotExecutionsAndExecutionsWithNoOrderContextAreLeftOut() {
        capture.accept(event(BUY_ORDER, ExecType.NEW.wireValue(), 0L, 0L, 0L));
        capture.accept(event(BUY_ORDER, ExecType.CANCELLED.wireValue(), 0L, 0L, 0L));
        capture.accept(event(UNKNOWN_ORDER, ExecType.FILL.wireValue(), 10_000L, 30L, 4L));
        capture.accept(event(BUY_ORDER, ExecType.FILL.wireValue(), 10_000L, 30L, 4L)
                .eventType(EventType.PHASE_CHANGE.wireValue()));
        capture.accept(event(BUY_ORDER, ExecType.FILL.wireValue(), 10_000L, 30L, 4L).refusal(4, 1));
        capture.accept(event(BUY_ORDER, ExecType.PARTIAL_FILL.wireValue(), 10_000L, 12L, 5L));

        assertThat(read(0L, Long.MAX_VALUE)).containsExactly(
                new FillEvent(5L, BUY_ORDER, BUYER, MSFT, 0, 10_000L, 12L, 20260106L));
    }

    @Test
    @DisplayName("a fills trade date is the business date its position falls in")
    void aFillsTradeDateIsTheBusinessDateItsPositionFallsIn() {
        trade(5L, 10_000L, 30L);
        cuts.put(MONDAY, 2L);
        trade(6L, 10_000L, 40L);

        assertThat(read(0L, Long.MAX_VALUE)).extracting(e -> ((FillEvent) e).executionDateYYYYMMDD())
                .containsExactly(20260105L, 20260105L, 20260106L, 20260106L);
    }

    @Test
    @DisplayName("reading starts after a position and stops at one")
    void readingStartsAfterAPositionAndStopsAtOne() {
        trade(5L, 10_000L, 30L);
        trade(6L, 10_000L, 40L);
        trade(7L, 10_000L, 50L);

        assertThat(read(2L, 4L)).extracting(e -> ((FillEvent) e).seqNo()).containsExactly(6L, 6L);
        assertThat(source.currentPosition()).isEqualTo(4L);
        assertThat(read(6L, Long.MAX_VALUE)).isEmpty();
        assertThat(source.currentPosition()).as("nothing read: where the seek left it").isEqualTo(6L);
    }

    @Test
    @DisplayName("a bust names the fill it busts")
    void aBustNamesTheFillItBusts() {
        trade(5L, 10_000L, 30L);
        capture.accept(event(BUY_ORDER, ExecType.BUST_CANCEL.wireValue(), 10_000L, 30L, 5L));
        capture.accept(event(SELL_ORDER, ExecType.BUST_CANCEL.wireValue(), 10_000L, 30L, 5L));

        List<Object> events = read(0L, Long.MAX_VALUE);

        assertThat(events.subList(2, 4)).containsExactly(
                new BustEvent(3L, 5L, BUYER, MSFT, 0, 10_000L, 30L),
                new BustEvent(4L, 5L, SELLER, MSFT, 1, 10_000L, 30L));
    }

    @Test
    @DisplayName("a correction carries what the fill was before and a later bust still names the first fill id")
    void aCorrectionCarriesWhatTheFillWasBeforeAndALaterBustStillNamesTheFirstFillId() {
        trade(5L, 10_000L, 30L);
        capture.accept(event(BUY_ORDER, ExecType.BUST_CORRECT.wireValue(), 10_100L, 25L, 5L));
        capture.accept(event(SELL_ORDER, ExecType.BUST_CORRECT.wireValue(), 10_100L, 25L, 5L));
        long corrected = AdminCommandProcessor.correctedFillId(5L);
        capture.accept(event(BUY_ORDER, ExecType.BUST_CORRECT.wireValue(), 10_100L, 20L, corrected));
        capture.accept(event(BUY_ORDER, ExecType.BUST_CANCEL.wireValue(), 10_100L, 20L,
                AdminCommandProcessor.correctedFillId(corrected)));

        List<Object> events = read(0L, Long.MAX_VALUE);

        assertThat(events.subList(2, 6)).containsExactly(
                new CorrectionEvent(3L, 5L, BUYER, MSFT, 0, 10_000L, 30L, 10_100L, 25L),
                new CorrectionEvent(4L, 5L, SELLER, MSFT, 1, 10_000L, 30L, 10_100L, 25L),
                new CorrectionEvent(5L, 5L, BUYER, MSFT, 0, 10_100L, 25L, 10_100L, 20L),
                new BustEvent(6L, 5L, BUYER, MSFT, 0, 10_100L, 20L));
    }

    @Test
    @DisplayName("a correction of a fill not read since the seek carries nothing before")
    void aCorrectionOfAFillNotReadSinceTheSeekCarriesNothingBefore() {
        trade(5L, 10_000L, 30L);
        capture.accept(event(BUY_ORDER, ExecType.BUST_CORRECT.wireValue(), 10_100L, 25L, 5L));

        assertThat(read(2L, Long.MAX_VALUE)).containsExactly(
                new CorrectionEvent(3L, 5L, BUYER, MSFT, 0, 0L, 0L, 10_100L, 25L));
    }

    @Test
    @DisplayName("the capture grows past its first size and starts again after a reset")
    void theCaptureGrowsPastItsFirstSizeAndStartsAgainAfterAReset() {
        for (int i = 1; i <= 3000; i++) {
            capture.accept(event(BUY_ORDER, ExecType.PARTIAL_FILL.wireValue(), 10_000L, i, i));
        }
        assertThat(capture.lastPosition()).isEqualTo(3000L);
        assertThat(capture.isDurable()).isFalse();
        List<Object> events = read(2998L, Long.MAX_VALUE);
        assertThat(events).extracting(e -> ((FillEvent) e).fillQuantity()).containsExactly(2999L, 3000L);

        capture.reset();

        assertThat(capture.lastPosition()).isZero();
        assertThat(read(0L, Long.MAX_VALUE)).isEmpty();
    }

    @Test
    @DisplayName("the event log gives the same events also to a reader opened after a restart")
    void theEventLogGivesTheSameEventsAlsoToAReaderOpenedAfterARestart(final @TempDir Path dir) {
        try (EventLogWriter writer = new EventLogWriter(dir.toString())) {
            writer.append(event(BUY_ORDER, ExecType.NEW.wireValue(), 0L, 0L, 0L));
            writer.append(event(BUY_ORDER, ExecType.FILL.wireValue(), 10_000L, 30L, 5L));
            writer.append(event(SELL_ORDER, ExecType.FILL.wireValue(), 10_000L, 30L, 5L));
            writer.append(event(UNKNOWN_ORDER, ExecType.FILL.wireValue(), 10_000L, 30L, 6L));
            writer.append(event(BUY_ORDER, ExecType.BUST_CANCEL.wireValue(), 10_000L, 30L, 5L));
            writer.append(event(SELL_ORDER, ExecType.PARTIAL_FILL.wireValue(), 10_000L, 4L, 7L));
            writer.append(event(SELL_ORDER, ExecType.CANCELLED.wireValue(), 0L, 0L, 0L));
        }

        long firstFill;
        long lastFill;
        try (SettlementEventLog eventLog = new SettlementEventLog(dir, contexts)) {
            SettlementEventSource logSource = new SettlementEventSource(eventLog,
                    () -> TradeDates.of(cuts, MONDAY));
            assertThat(eventLog.isDurable()).isTrue();

            logSource.seekTo(0L);
            assertThat(logSource.hasNext(Long.MAX_VALUE)).isTrue();
            logSource.next();
            firstFill = logSource.currentPosition();

            List<Object> all = read(logSource, 0L, Long.MAX_VALUE);
            lastFill = logSource.currentPosition();
            assertThat(all).containsExactly(
                    new FillEvent(5L, BUY_ORDER, BUYER, MSFT, 0, 10_000L, 30L, 20260105L),
                    new FillEvent(5L, SELL_ORDER, SELLER, MSFT, 1, 10_000L, 30L, 20260105L),
                    new BustEvent(lastFill - 1, 5L, BUYER, MSFT, 0, 10_000L, 30L),
                    new FillEvent(7L, SELL_ORDER, SELLER, MSFT, 1, 10_000L, 4L, 20260105L));
            // The log's first entry is not an execution, and its last is a cancel.
            assertThat(firstFill).isEqualTo(lastFill - 4);
            assertThat(eventLog.lastPosition()).isEqualTo(lastFill + 1);

            // After the first fill, and no further than it: nothing. After it, to the end: the rest.
            assertThat(read(logSource, firstFill, firstFill)).isEmpty();
            assertThat(read(logSource, firstFill, Long.MAX_VALUE)).hasSize(3);
            assertThat(read(logSource, firstFill, lastFill - 1)).hasSize(2);
            // After the last event of the log: nothing, and nothing is read twice.
            assertThat(read(logSource, eventLog.lastPosition(), Long.MAX_VALUE)).isEmpty();

            // The reset between system tests: what the log holds now is no longer read.
            eventLog.reset();
            assertThat(read(logSource, 0L, Long.MAX_VALUE)).isEmpty();
        }

        // A restart: the log is opened again, and a day cut at the last fill reads the same.
        try (SettlementEventLog reopened = new SettlementEventLog(dir, contexts)) {
            assertThat(read(new SettlementEventSource(reopened, () -> TradeDates.of(cuts, MONDAY)), 0L, lastFill))
                    .hasSize(4);
        }
    }

    private void trade(final long fillId, final long price, final long quantity) {
        capture.accept(event(BUY_ORDER, ExecType.FILL.wireValue(), price, quantity, fillId));
        capture.accept(event(SELL_ORDER, ExecType.FILL.wireValue(), price, quantity, fillId));
    }

    private List<Object> read(final long after, final long upTo) {
        return read(source, after, upTo);
    }

    private static List<Object> read(final SettlementEventSource from, final long after, final long upTo) {
        List<Object> events = new ArrayList<>();
        from.seekTo(after);
        while (from.hasNext(upTo)) {
            events.add(from.next());
        }
        return events;
    }

    private static MutableMatchingEvent event(final long orderId, final int execType, final long price,
            final long quantity, final long fillId) {
        return new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue()).orderId(orderId)
                .execType(execType).fillPrice(price).fillQuantity(quantity).fillId(fillId).clOrdId("");
    }

    private static MutableOrderContext context(final long orderId, final int side, final int accountId) {
        OrderContext immutable = new OrderContext(
                orderId, "c" + orderId,
                /* instrumentId */ MSFT, /* sessionId */ 1,
                side, /* orderType */ 2, /* tif */ 0,
                /* price */ 10_000L, /* qty */ 100L,
                /* displayQty */ 0L, /* minQty */ 0L,
                accountId, /* firmId */ 0,
                /* gtdExpireAt */ 0L, /* receiptTimestampNs */ 0L,
                /* expireDate */ null, /* stopPx */ 0L,
                /* pegType */ (byte) 0, /* pegOffset */ 0,
                /* pegLimitPrice */ 0L, /* placeholder */ 0);
        return new MutableOrderContext(immutable, "MSFT", null, "FIRM");
    }

    /// T-0271: an execution that carries its order's attribution needs no order context (a late
    /// bust of an order whose context the session layer released), and records the end-of-day
    /// runs will not read again are let go.
    @Test
    @DisplayName("an execution carrying its attribution needs no context and released records are not read")
    void anExecutionCarryingItsAttributionNeedsNoContextAndReleasedRecordsAreNotRead() {
        capture.accept(event(UNKNOWN_ORDER, ExecType.FILL.wireValue(), 10_000L, 30L, 4L).attribution(MSFT, 1, 9));
        trade(5L, 10_000L, 30L);
        assertThat(read(0L, Long.MAX_VALUE)).hasSize(3);
        assertThat(read(0L, 1L)).containsExactly(new FillEvent(4L, UNKNOWN_ORDER, 9, MSFT, 1, 10_000L, 30L,
                20260106L));

        capture.release(1L);
        assertThat(capture.held()).isEqualTo(2);
        assertThat(read(0L, Long.MAX_VALUE)).as("from the first record still held").hasSize(2);
        assertThat(capture.lastPosition()).isEqualTo(3L);
        capture.release(3L);
        assertThat(capture.held()).isZero();
        assertThat(read(0L, Long.MAX_VALUE)).isEmpty();
        trade(6L, 10_000L, 30L);
        assertThat(read(3L, Long.MAX_VALUE)).hasSize(2);
    }
}
