/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0307 (ADR 049): the recorder writes each source's batch with its position, writes a failed
/// batch again (its position never passing it), and keeps no position for the pollers' feed.
@Tag("unit")
class AuditTradeRecorderTest {

    /// A durable source over a list; positions are 1-based indexes.
    private static class ListSource implements AuditSource {
        final List<TradeRecord> records = new CopyOnWriteArrayList<>();
        volatile int read;
        volatile int begins;
        volatile int closes;

        @Override public void begin(final AuditStore store) { begins++; }
        @Override public void close() { closes++; }

        @Override public int id() { return 15; }
        @Override public boolean durable() { return true; }
        @Override public long position() { return read; }

        @Override
        public int poll(final List<AuditRecord> into, final int max) {
            int n = 0;
            while (n < max && read < records.size()) {
                into.add(records.get(read++));
                n++;
            }
            return n;
        }
    }

    private static final class Store implements AuditStore {
        final List<AuditRecord> written = Collections.synchronizedList(new ArrayList<>());
        final List<String> positions = Collections.synchronizedList(new ArrayList<>());
        int failures;

        @Override public long position(final int source) { return -1L; }
        @Override public void close() { }

        @Override
        public void write(final List<? extends AuditRecord> records, final int source, final long position) {
            if (failures > 0) {
                failures--;
                throw new AuditWriteException("disk full", new java.io.IOException("disk full"));
            }
            written.addAll(records);
            positions.add(source + "@" + position);
        }
    }

    private static TradeRecord leg(final long position) {
        return TradeRecords.ofRfq(AuditFixtures.leg(position, 1L, 0, 0, 1L, 1L), 15, position, TradeDateFunction.UTC);
    }

    @Test
    @DisplayName("a batch is written with its position")
    void aBatchIsWrittenWithItsPosition() {
        ListSource source = new ListSource();
        source.records.add(leg(1));
        source.records.add(leg(2));
        Store store = new Store();
        AuditTradeRecorder recorder = new AuditTradeRecorder(List.of(source), store, new AuditMetrics(), 64, 0L);

        recorder.pollOnce();

        assertThat(store.written).hasSize(2);
        assertThat(store.positions).containsExactly("15@2");
    }

    @Test
    @DisplayName("a failed write is written again and the position never passes it")
    void aFailedWriteIsWrittenAgainAndThePositionNeverPassesIt() {
        ListSource source = new ListSource();
        source.records.add(leg(1));
        Store store = new Store();
        store.failures = 2;
        AuditMetrics metrics = new AuditMetrics();
        AuditTradeRecorder recorder = new AuditTradeRecorder(List.of(source), store, metrics, 64, 0L);

        recorder.pollOnce();
        source.records.add(leg(2));
        recorder.pollOnce();
        assertThat(store.positions).isEmpty();
        recorder.pollOnce();

        assertThat(AuditFixtures.trades(store.written)).extracting(TradeRecord::position).containsExactly(1L);
        assertThat(store.positions).containsExactly("15@1");
        assertThat(metrics.writeFailures()).isEqualTo(2L);
        recorder.pollOnce();
        assertThat(store.positions).containsExactly("15@1", "15@2");
    }

    @Test
    @DisplayName("the feed keeps no position")
    void theFeedKeepsNoPosition() {
        AuditFeed feed = new AuditFeed(1024, TradeDateFunction.UTC);
        feed.offerRfq(AuditFixtures.leg(5L, 1L, 0, 0, 1L, 1L));
        Store store = new Store();
        AuditTradeRecorder recorder = new AuditTradeRecorder(List.of(feed), store, new AuditMetrics(), 64, 0L);

        recorder.pollOnce();

        assertThat(store.written).hasSize(1);
        assertThat(store.positions).containsExactly("-1@0");
    }

    /// A source that throws (its queue gone, a corrupt entry) does not stop the recorder: it is read
    /// again after the back-off, and the others go on.
    @Test
    @DisplayName("a source that throws does not stop the recorder")
    void aSourceThatThrowsDoesNotStopTheRecorder() {
        AuditSource broken = new AuditSource() {
            int calls;
            @Override public int id() { return 0; }
            @Override public boolean durable() { return true; }
            @Override public long position() { return 0L; }

            @Override
            public int poll(final List<AuditRecord> into, final int max) {
                if (calls++ == 0) {
                    throw new IllegalStateException("not this thread's");
                }
                return 0;
            }
        };
        ListSource rfq = new ListSource();
        rfq.records.add(leg(1));
        Store store = new Store();
        AuditMetrics metrics = new AuditMetrics();
        AuditTradeRecorder recorder = new AuditTradeRecorder(List.of(broken, rfq), store, metrics, 64, 0L);

        recorder.pollOnce();
        recorder.pollOnce();

        assertThat(store.positions).containsExactly("15@1");
        assertThat(metrics.writeFailures()).isEqualTo(1L);
    }

    /// A source that cannot begin is not tried again until its back-off has passed; the others go on.
    @Test
    @DisplayName("a source that cannot begin waits for its back-off and the others go on")
    void aSourceThatCannotBeginWaitsForItsBackOff() {
        ListSource unready = new ListSource() {
            @Override public void begin(final AuditStore store) {
                begins++;
                throw new IllegalStateException("queue missing");
            }
        };
        unready.records.add(leg(1));
        ListSource rfq = new ListSource();
        rfq.records.add(leg(1));
        Store store = new Store();
        AuditMetrics metrics = new AuditMetrics();
        AuditTradeRecorder recorder = new AuditTradeRecorder(List.of(unready, rfq), store, metrics, 64,
                3_600_000_000_000L);

        recorder.pollOnce();
        rfq.records.add(leg(2));
        recorder.pollOnce();

        assertThat(unready.begins).as("not tried again within the back-off").isEqualTo(1);
        assertThat(unready.read).isZero();
        assertThat(metrics.writeFailures()).isEqualTo(1L);
        assertThat(store.positions).containsExactly("15@1", "15@2");
    }

    /// What a batch read before a read failure is written on the next pass, with the position it reached.
    @Test
    @DisplayName("what a batch read before a read failure is written with the position it reached")
    void whatABatchReadBeforeAReadFailureIsWritten() {
        ListSource halfRead = new ListSource() {
            @Override
            public int poll(final List<AuditRecord> into, final int max) {
                int n = super.poll(into, max);
                if (n > 0) {
                    throw new IllegalStateException("corrupt entry after " + n);
                }
                return n;
            }
        };
        halfRead.records.add(leg(1));
        Store store = new Store();
        AuditMetrics metrics = new AuditMetrics();
        AuditTradeRecorder recorder = new AuditTradeRecorder(List.of(halfRead), store, metrics, 64, 0L);

        recorder.pollOnce();
        assertThat(store.written).as("not in the failed pass").isEmpty();
        recorder.pollOnce();

        assertThat(AuditFixtures.trades(store.written)).extracting(TradeRecord::position).containsExactly(1L);
        assertThat(store.positions).containsExactly("15@1");
        assertThat(metrics.writeFailures()).isEqualTo(1L);
    }

    /// A stopped recorder runs again when resumed (a context stopped and started again): it begins its
    /// sources again on the new thread and writes what they read after the restart.
    @Test
    @DisplayName("a stopped recorder runs again when resumed")
    void aStoppedRecorderRunsAgainWhenResumed() throws InterruptedException {
        ListSource rfq = new ListSource();
        rfq.records.add(leg(1));
        Store store = new Store();
        AuditTradeRecorder recorder = new AuditTradeRecorder(List.of(rfq), store, new AuditMetrics(), 64, 0L);
        Thread first = new Thread(recorder);
        first.start();
        awaitWritten(store, 1);
        recorder.stop();
        first.join(TimeUnit.SECONDS.toMillis(5));

        recorder.resume();
        Thread second = new Thread(recorder);
        second.start();
        rfq.records.add(leg(2));
        awaitWritten(store, 2);
        recorder.stop();
        second.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(store.written).hasSize(2);
        assertThat(rfq.begins).isEqualTo(2);
        assertThat(rfq.closes).isEqualTo(2);
    }

    private static void awaitWritten(final Store store, final int count) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (store.written.size() < count && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }
}
