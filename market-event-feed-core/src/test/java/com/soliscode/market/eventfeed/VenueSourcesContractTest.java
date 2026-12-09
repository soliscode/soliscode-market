/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.eventfeed.source.ChronicleFeedSource;
import com.soliscode.market.eventfeed.source.CommandLogRecord;
import com.soliscode.market.eventfeed.source.FeedSource;
import com.soliscode.market.eventfeed.source.OpenResult;
import com.soliscode.market.eventfeed.source.VenueSources;
import com.soliscode.market.matching.BookChangedLogWriter;
import com.soliscode.market.matching.EventLogWriter;
import com.soliscode.market.sequencer.SequencerLogWriter;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;
import com.soliscode.market.transport.chronicle.BookChangedLogRecord;
import com.soliscode.market.transport.inprocess.MutableBookChanged;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// Layout contract: each [VenueSources] decoder reads exactly what the real
/// venue writer (`market-matching`, `market-sequencer`, `market-transport`)
/// writes. A layout change on the write side fails here.
class VenueSourcesContractTest {

    @TempDir
    Path tmp;

    @Test
    @DisplayName("event log decodes event log writer entries including phase change")
    void eventLogDecodesEventLogWriterEntriesIncludingPhaseChange() {
        Path eventLog = tmp.resolve("events");
        try (EventLogWriter writer = new EventLogWriter(eventLog.toString())) {
            writer.append(new MutableMatchingEvent()
                    .eventType(EventType.EXEC_REPORT.wireValue()).orderId(42L).execType(2)
                    .fillPrice(10_050L).fillQuantity(300L).leavesQuantity(700L).cumulativeQuantity(300L)
                    .eventSeqNo(9L).receiptTimestampNs(111L).executionTimestampNs(222L).clOrdId("C1")
                    .fillId(5L << 20 | 1L));
            writer.append(new MutableMatchingEvent()
                    .eventType(EventType.PHASE_CHANGE.wireValue()).orderId(7L).execType(3)
                    .fillPrice(1L).fillQuantity(5_000L).clOrdId(""));
        }

        List<String> seen = new ArrayList<>();
        try (ChronicleFeedSource<MatchingEvent> source = VenueSources.eventLog(eventLog)) {
            assertThat(source.name()).isEqualTo(VenueSources.EVENT_LOG);
            assertThat(source.tryOpen(FeedSource.NO_POSITION)).isEqualTo(OpenResult.COLD_START);
            while (source.poll((e, i) -> seen.add(e.eventType() + ":" + e.orderId() + ":" + e.execType() + ":"
                    + e.fillPrice() + ":" + e.fillQuantity() + ":" + e.leavesQuantity() + ":"
                    + e.cumulativeQuantity() + ":" + e.eventSeqNo() + ":" + e.receiptTimestampNs() + ":"
                    + e.executionTimestampNs() + ":" + e.fillId()))) {
                // drain
            }
        }
        assertThat(seen).containsExactly(
                EventType.EXEC_REPORT.wireValue() + ":42:2:10050:300:700:300:9:111:222:" + (5L << 20 | 1L),
                EventType.PHASE_CHANGE.wireValue() + ":7:3:1:5000:0:0:0:0:0:0");
    }

    @Test
    @DisplayName("book changed decodes book changed log writer entries under the event log subdirectory")
    void bookChangedDecodesBookChangedLogWriterEntriesUnderTheEventLogSubdirectory() {
        Path eventLog = tmp.resolve("events");
        MutableBookChanged book = new MutableBookChanged(5);
        book.instrumentId(17);
        book.bidLevelCount(2);
        book.askLevelCount(1);
        book.setBidLevel(0, 1_000L, 10L);
        book.setBidLevel(1, 990L, 20L);
        book.setAskLevel(0, 1_010L, 5L);
        try (BookChangedLogWriter writer = new BookChangedLogWriter(
                eventLog.resolve(VenueSources.BOOK_CHANGED_SUBDIR).toString())) {
            assertThat(writer.append(book)).isNotNegative();
        }

        List<String> seen = new ArrayList<>();
        try (ChronicleFeedSource<BookChangedLogRecord> source = VenueSources.bookChanged(eventLog)) {
            assertThat(source.tryOpen(FeedSource.NO_POSITION)).isEqualTo(OpenResult.COLD_START);
            source.poll((r, i) -> seen.add(r.instrumentId() + " b" + r.bidLevelCount() + "a" + r.askLevelCount()
                    + " " + r.bidPrice(0) + "x" + r.bidQuantity(0) + " " + r.bidPrice(1) + "x" + r.bidQuantity(1)
                    + " " + r.askPrice(0) + "x" + r.askQuantity(0)));
        }
        assertThat(seen).containsExactly("17 b2a1 1000x10 990x20 1010x5");
    }

    @Test
    @DisplayName("command log decodes sequencer log writer frames")
    void commandLogDecodesSequencerLogWriterFrames() {
        Path commandLog = tmp.resolve("commands");
        byte[] payload = "sbe-command-bytes".getBytes(StandardCharsets.US_ASCII);
        try (SequencerLogWriter writer = new SequencerLogWriter(commandLog.toString())) {
            writer.append(77L, new UnsafeBuffer(payload), payload.length);
        }

        List<String> seen = new ArrayList<>();
        try (ChronicleFeedSource<CommandLogRecord> source = VenueSources.commandLog(commandLog)) {
            assertThat(source.tryOpen(FeedSource.NO_POSITION)).isEqualTo(OpenResult.COLD_START);
            source.poll((r, i) -> {
                byte[] view = new byte[r.payloadLength()];
                r.payload().getBytes(0, view);
                seen.add(r.sequenceNumber() + ":" + new String(view, StandardCharsets.US_ASCII) + ":"
                        + new String(r.payloadCopy(), StandardCharsets.US_ASCII));
            });
        }
        assertThat(seen).containsExactly("77:sbe-command-bytes:sbe-command-bytes");
    }

    @Test
    @DisplayName("admin broadcast decodes admin broadcast channel records")
    void adminBroadcastDecodesAdminBroadcastChannelRecords() {
        Path broadcast = tmp.resolve("admin-broadcast");
        byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int length = AdminBroadcastFrame.encode(scratch, (byte) AdminCommandType.UPDATE_CONFIG_TYPED.wireValue(),
                5L, 1_000_000L, "ops", List.of("VENUE_OPERATOR"), "raise cap",
                List.of(new AdminBroadcastFrame.Entry("market.rate.cap", AdminBroadcastFrame.TypeTag.LONG,
                        AdminBroadcastFrame.encodeLong(250L))));
        try (AdminBroadcastChannel channel = new AdminBroadcastChannel(broadcast.toString(), true)) {
            channel.publish(scratch, 0, length);
        }

        List<AdminBroadcastFrame.Decoded> seen = new ArrayList<>();
        try (ChronicleFeedSource<AdminBroadcastFrame.Decoded> source = VenueSources.adminBroadcast(broadcast)) {
            assertThat(source.tryOpen(FeedSource.NO_POSITION)).isEqualTo(OpenResult.COLD_START);
            source.poll((r, i) -> seen.add(r));
        }
        assertThat(seen).singleElement().satisfies(d -> {
            assertThat(d.commandType()).isEqualTo((byte) AdminCommandType.UPDATE_CONFIG_TYPED.wireValue());
            assertThat(d.correlationId()).isEqualTo(5L);
            assertThat(d.principalName()).isEqualTo("ops");
            assertThat(d.reason()).isEqualTo("raise cap");
            assertThat(d.entries()).hasSize(1);
        });
    }
}
