/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.session.OrderEntrySessionsFixture;
import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.RateLimitAction;

import static com.soliscode.market.session.fixp.FixpFixture.CLIENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/// Feature 042 Rules RTX-4 and RTX-6 (the sink), design §3.6: the FIXP session sink numbers and
/// stores every report, live or not, and skips a journal event at or below its shard's stored
/// position, within one shard only (T-0443).
@Tag("unit")
class FixpSessionSinkTest {

    private static final VenueClock CLOCK = VenueClock.of(Clock.fixed(Instant.ofEpochMilli(1L), ZoneOffset.UTC));

    @TempDir
    Path dir;

    private final OeExecReportView report = mock(OeExecReportView.class);
    private final OeCancelRejectView cancelReject = mock(OeCancelRejectView.class);
    private final OeMassCancelReportView massCancelReport = mock(OeMassCancelReportView.class);

    private static FixpSessionSink sink(final FixpSession session) {
        return new FixpSessionSink(session, new TestReportEncoder());
    }

    private static FixpSession session(final FixpStores stores) {
        return FixpSession.open(FixpFixture.info(CLIENT), stores, CLOCK);
    }

    private static FixpStores inMemory() {
        return FixpStores.inMemory(FixpFixture.GEOMETRY, FixpEvictionListener.warning());
    }

    @Test
    @DisplayName("before any Negotiate there is no FIXP session to store in")
    void noSessionYet() {
        try (FixpSession session = session(inMemory())) {
            assertThat(sink(session).report(report, false, 0, 1L)).isEqualTo(FixpSession.NOT_APPENDED);
        }
    }

    @Test
    @DisplayName("RTX-4: with no connection each message is numbered and stored with its shard and position")
    void storesOffline() {
        try (FixpSession session = session(inMemory())) {
            session.negotiate(1, 2);
            FixpSessionSink sink = sink(session);

            assertThat(sink.isLive()).isFalse();
            assertThat(sink.report(report, false, 0, 10L)).isEqualTo(1);
            assertThat(sink.cancelReject(cancelReject, 1, 20L)).isEqualTo(2);
            assertThat(sink.massCancelReport(massCancelReport, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION))
                    .isEqualTo(3);

            FixpMessageStore store = session.store();
            assertThat(store).isNotNull();
            assertThat(store.nextSeqNo()).isEqualTo(4);
            assertThat(store.shardOf(1)).isZero();
            assertThat(store.journalPositionOf(1)).isEqualTo(10L);
            assertThat(store.shardOf(2)).isEqualTo(1);
            assertThat(store.journalPosition(1)).isEqualTo(20L);
            assertThat(sink.participantCompId()).isEqualTo(CLIENT);
            assertThat(sink.toString()).isEqualTo("FIXP " + CLIENT);
            assertThat(sink.session()).isSameAs(session);
        }
    }

    @Test
    @DisplayName("RTX-6: an event at or below its shard's position is skipped; other shards and messages with no "
            + "shard are not")
    void skipsPerShard() {
        try (FixpSession session = session(inMemory())) {
            session.negotiate(1, 2);
            FixpSessionSink sink = sink(session);
            assertThat(sink.report(report, false, 0, 100L)).isEqualTo(1);

            assertThat(sink.report(report, false, 0, 100L)).isEqualTo(FixpSession.ALREADY_HELD);
            assertThat(sink.cancelReject(cancelReject, 0, 99L)).isEqualTo(FixpSession.ALREADY_HELD);
            assertThat(sink.massCancelReport(massCancelReport, 0, 50L)).isEqualTo(FixpSession.ALREADY_HELD);
            assertThat(sink.report(report, false, 1, 50L)).as("shard 1's positions are its own").isEqualTo(2);
            assertThat(sink.report(report, false, 0, 101L)).isEqualTo(3);
            assertThat(sink.report(report, false, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)).isEqualTo(4);
            assertThat(sink.report(report, false, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)).isEqualTo(5);
        }
    }

    @Test
    @DisplayName("design §3.6: a superseding FIXP session keeps skipping what the old one stored")
    void skipsAcrossSupersession() {
        try (FixpSession session = session(inMemory())) {
            session.negotiate(1, 2);
            FixpSessionSink sink = sink(session);
            sink.report(report, false, 0, 100L);
            session.negotiate(3, 4);

            assertThat(sink.report(report, false, 0, 100L)).isEqualTo(FixpSession.ALREADY_HELD);
            assertThat(sink.report(report, false, 0, 101L)).as("after the carried-over one").isEqualTo(2);
        }
    }

    @Test
    @DisplayName("RTX-6: across a restart on mapped stores the catch-up's events are not stored twice")
    void skipsAcrossRestart() {
        FixpStores stores = FixpStores.mapped(dir, FixpFixture.GEOMETRY, FixpEvictionListener.warning());
        try (FixpSession session = session(stores)) {
            session.negotiate(1, 2);
            sink(session).report(report, false, 0, 100L);
            sink(session).report(report, false, 1, 7L);
        }
        try (FixpSession session = session(stores)) {
            FixpSessionSink sink = sink(session);

            assertThat(sink.report(report, false, 0, 100L)).isEqualTo(FixpSession.ALREADY_HELD);
            assertThat(sink.report(report, false, 1, 7L)).isEqualTo(FixpSession.ALREADY_HELD);
            assertThat(sink.report(report, false, 1, 8L)).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("design §9: a shard the store does not keep fails the append, which ends the connection")
    void unknownShard() {
        try (FixpSession session = session(inMemory())) {
            session.negotiate(1, 2);

            assertThat(sink(session).report(report, false, FixpFixture.GEOMETRY.shardCount(), 1L))
                    .isEqualTo(FixpSession.NOT_APPENDED);
            assertThat(session.storeFailed()).isTrue();
        }
    }

    @Test
    @DisplayName("RTX-4: a live connection writes what the sink stores, numbered")
    void writesLive() {
        try (FixpFixture fixture = new FixpFixture(sessions -> new FixpOrderEntry(
                new OrderEntrySessionsFixture(RateLimitAction.QUEUE).sessions(),
                sessions, new UnsupportedMessageReject(), new TestThrottleReplies(), TestReportEncoder::new))) {
            TestClient client = fixture.established();
            OrderEntrySink sink = fixture.orderEntry == null ? null : fixture.orderEntry.sink(CLIENT);
            assertThat(sink).isNotNull();
            assertThat(sink.isLive()).isTrue();

            long seqNo = sink.report(report, false, 0, 1L);
            fixture.poll();

            TestClient.Frame frame = client.application();
            assertThat(frame.templateId()).isEqualTo(10);
            assertThat(frame.seqNum()).isEqualTo(seqNo);
            assertThat(FixpFixture.marker(frame)).isEqualTo(1L);
        }
    }
}
