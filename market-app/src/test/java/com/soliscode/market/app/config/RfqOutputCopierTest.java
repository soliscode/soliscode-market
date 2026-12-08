/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventReader;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.rfq.RfqTradeReporter;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;
import com.soliscode.market.transport.inprocess.InMemoryRfqEventJournal;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0614 (ADR 066, section 5): the copy of RFQ's output into a gateway's journal: each event once, numbered as
/// the log numbers it; no other kind of record; and nothing from a log other than the journal's.
@Tag("unit")
class RfqOutputCopierTest {

    private static final long ROOT = 0x51L;
    private static final OutputFollower.Settings SETTINGS = new OutputFollower.Settings(
            List.of(new ShardSource(List.of("localhost"), 20_000, RfqProtocol.SHAPE)), "unused",
            "localhost:0", "localhost:0", "localhost:0");

    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[RfqProtocol.MAX_RECORD_LENGTH]);
    private final RfqEventCodec codec = new RfqEventCodec();

    @Test
    @DisplayName("events are copied once each, numbered as the log numbers them; other records are not")
    void eventsAreCopiedOnce() {
        InMemoryRfqEventJournal journal = new InMemoryRfqEventJournal(16);
        try (RfqOutputCopier copier = new RfqOutputCopier(SETTINGS, journal, RfqTradeReporter.none())) {
            copier.copy(place(ROOT, 1L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.RFQ_ENDED, 0L));
            copier.copy(place(ROOT, 2L), buffer, 0, record(ClusterProtocol.OUT_MD, RfqEvent.RFQ_ENDED, 0L));
            copier.copy(place(ROOT, 1L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.RFQ_ENDED, 0L));
            copier.copy(place(ROOT, 3L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.TRADE_EXECUTED, 4L));
            copier.copy(place(ROOT, 4L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.TRADE_EXECUTED, 4L));

            assertThat(copier.copied()).isEqualTo(3L);
            assertThat(copier.failure()).isNull();
            assertThat(copier.caughtUp()).isFalse();
        }
        try (RfqEventReader reader = journal.readerAfter(0L)) {
            RfqEvent first = reader.poll();
            assertThat(first).isNotNull();
            assertThat(first.recordNumber()).isEqualTo(1L);
            assertThat(first.logIncarnation()).isEqualTo(ROOT);
        }
    }

    @Test
    @DisplayName("a journal of another RFQ log stops the copy, and nothing more is copied")
    void aJournalOfAnotherLogStopsTheCopy() {
        InMemoryRfqEventJournal journal = new InMemoryRfqEventJournal(16);
        try (RfqOutputCopier first = new RfqOutputCopier(SETTINGS, journal, RfqTradeReporter.none())) {
            first.copy(place(ROOT, 1L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.RFQ_ENDED, 0L));
        }
        try (RfqOutputCopier copier = new RfqOutputCopier(SETTINGS, journal, RfqTradeReporter.none())) {
            copier.copy(place(0x99L, 2L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.RFQ_ENDED, 0L));
            copier.copy(place(ROOT, 2L), buffer, 0, record(ClusterProtocol.OUT_EVENT, RfqEvent.RFQ_ENDED, 0L));

            assertThat(copier.failure()).contains("move the gateway's RFQ journal away");
            assertThat(copier.copied()).isZero();
        }
    }

    private static Place place(final long root, final long recordNumber) {
        return new Place(root, root, RfqProtocol.SHARD, recordNumber, 1, recordNumber, recordNumber * 64L);
    }

    private int record(final int kind, final int eventType, final long tradeId) {
        buffer.putInt(ClusterProtocol.OUT_KIND_OFFSET, kind);
        RfqEventCodec.Journaled event = new RfqEventCodec.Journaled(eventType, 5, 6, 1L, 0L, 3, 0, 100L, 10L,
                0L, 0L, 0L, 0L, -1, 0L, 0, tradeId, "", 0, 0L);
        return ClusterProtocol.OUT_BODY_OFFSET + codec.encode(event, buffer, ClusterProtocol.OUT_BODY_OFFSET);
    }
}
