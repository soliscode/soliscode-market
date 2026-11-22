/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [SequencerLogReplayer].
///
/// Writes command frames via [SequencerLogWriter], then replays them
/// through the replayer and verifies callback invocations, ordering,
/// and skip behaviour.
@Tag("unit")
class SequencerLogReplayerTest {

    private String logPath;
    private Codec<MatchingCommand, MatchingEvent> codec;
    private SequencerLogWriter writer;
    private SequencerLogReplayer replayer;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp(final @TempDir Path tempDir) {
        logPath = tempDir.resolve("commands").toString();
        codec = new StubCodec();
        writer = new SequencerLogWriter(logPath);
    }

    @AfterEach
    void tearDown() {
        if (replayer != null) {
            replayer.close();
        }
        if (writer != null) {
            writer.close();
        }
    }

    @Test
    @DisplayName("should return zero when empty log")
    void shouldReturnZeroWhenEmptyLog() {
        openReplayer();
        long count = replayer.replay(1L, (seqNo, cmd) -> { });
        assertThat(count).isEqualTo(0L);
    }

    @Test
    @DisplayName("should call callback once when single entry")
    void shouldCallCallbackOnceWhenSingleEntry() {
        writeCommand(1L, 42, 100L);
        openReplayer();

        List<Long> seqNos = new ArrayList<>();
        replayer.replay(1L,
                (seqNo, cmd) -> seqNos.add(seqNo));

        assertThat(seqNos).containsExactly(1L);
    }

    @Test
    @DisplayName("should replay in order when multiple entries")
    void shouldReplayInOrderWhenMultipleEntries() {
        writeCommand(1L, 42, 100L);
        writeCommand(2L, 42, 101L);
        writeCommand(3L, 42, 102L);
        openReplayer();

        List<Long> seqNos = new ArrayList<>();
        replayer.replay(1L,
                (seqNo, cmd) -> seqNos.add(seqNo));

        assertThat(seqNos).containsExactly(1L, 2L, 3L);
    }

    @Test
    @DisplayName("should skip earlier entries when start from middle")
    void shouldSkipEarlierEntriesWhenStartFromMiddle() {
        writeCommand(1L, 42, 100L);
        writeCommand(2L, 42, 101L);
        writeCommand(3L, 42, 102L);
        writeCommand(4L, 42, 103L);
        writeCommand(5L, 42, 104L);
        openReplayer();

        List<Long> seqNos = new ArrayList<>();
        replayer.replay(3L,
                (seqNo, cmd) -> seqNos.add(seqNo));

        assertThat(seqNos).containsExactly(3L, 4L, 5L);
    }

    @Test
    @DisplayName("should decode payload fields when command replayed")
    void shouldDecodePayloadFieldsWhenCommandReplayed() {
        writeCommand(1L, 42, 12345L);
        openReplayer();

        List<Integer> instrumentIds = new ArrayList<>();
        List<Long> orderIds = new ArrayList<>();
        replayer.replay(1L, (seqNo, cmd) -> {
            instrumentIds.add(cmd.instrumentId());
            orderIds.add(cmd.orderId());
        });

        assertThat(instrumentIds).containsExactly(42);
        assertThat(orderIds).containsExactly(12345L);
    }

    @Test
    @DisplayName("should pass over a payload larger than the replay buffer")
    void shouldPassOverAPayloadLargerThanTheReplayBuffer() {
        writeCommand(1L, 42, 100L);
        byte[] oversized = new byte[4097];
        writer.append(2L, new UnsafeBuffer(oversized), oversized.length);
        writeCommand(3L, 42, 102L);
        openReplayer();

        List<Long> orderIds = new ArrayList<>();
        long count = replayer.replay(1L, (seqNo, cmd) -> orderIds.add(cmd.orderId()));

        assertThat(count).isEqualTo(2L);
        assertThat(orderIds).containsExactly(100L, 102L);
    }

    @Test
    @DisplayName("should replay raw frames from the start sequence number, passing over oversized ones")
    void shouldReplayRawFramesFromTheStartSequenceNumber() {
        writeCommand(1L, 42, 100L);
        writeCommand(2L, 42, 101L);
        byte[] oversized = new byte[4097];
        writer.append(3L, new UnsafeBuffer(oversized), oversized.length);
        writeCommand(4L, 42, 103L);
        openReplayer();

        List<String> frames = new ArrayList<>();
        long count = replayer.replayRaw(2L, frame -> frames.add(frame.seqNo() + ":"
                + frame.payload().getStringWithoutLengthAscii(0, frame.payloadLength())));

        assertThat(count).isEqualTo(2L);
        assertThat(frames).containsExactly("2:42|101", "4:42|103");
        assertThat(replayer.replayRaw(5L, frame -> frames.add("unexpected"))).isZero();
        assertThat(frames).hasSize(2);
    }

    // -----------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------

    @SuppressWarnings("NullAway")
    private void openReplayer() {
        writer.close();
        writer = null;
        replayer = new SequencerLogReplayer(logPath, codec);
    }

    private void writeCommand(final long seqNo, final int instrumentId,
                              final long orderId) {
        // Encode as simple pipe-delimited text
        String payload = instrumentId + "|" + orderId;
        byte[] bytes =
                payload.getBytes(StandardCharsets.UTF_8);
        UnsafeBuffer buf = new UnsafeBuffer(bytes);
        writer.append(seqNo, buf, bytes.length);
    }

    // -----------------------------------------------------------------
    // Minimal test codec — avoids market-transport dependency
    // -----------------------------------------------------------------

    /// Simple pipe-delimited codec for test use only.
    /// Encodes/decodes instrumentId and orderId.
    static final class StubCodec
            implements Codec<MatchingCommand, MatchingEvent> {

        @Override
        public int encode(final MatchingCommand command,
                          final ByteBuffer buffer, final int offset) {
            String s = command.instrumentId()
                    + "|" + command.orderId();
            byte[] bytes =
                    s.getBytes(StandardCharsets.UTF_8);
            buffer.position(offset);
            buffer.put(bytes);
            return bytes.length;
        }

        @Override
        public MatchingEvent decode(final ByteBuffer buffer,
                                    final int offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int encodeEvent(final MatchingEvent event,
                               final ByteBuffer buffer, final int offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MatchingCommand decodeCommand(final ByteBuffer buffer,
                                             final int offset) {
            int length = buffer.limit() - offset;
            byte[] bytes = new byte[length];
            buffer.position(offset);
            buffer.get(bytes);
            String text =
                    new String(bytes, StandardCharsets.UTF_8);
            String[] parts = text.split("\\|");
            int instrumentId = Integer.parseInt(parts[0]);
            long orderId = Long.parseLong(parts[1]);
            return new StubMatchingCommand(
                    instrumentId, orderId);
        }
    }

    /// Minimal [MatchingCommand] for test round-trips.
    record StubMatchingCommand(
            int instrumentId,
            long orderId) implements MatchingCommand {

        @Override public int commandType()        { return 1; }
        @Override public int sessionId()          { return 1; }
        @Override public int side()               { return 0; }
        @Override public int orderType()          { return 0; }
        @Override public int accountId()          { return 0; }
        @Override public int firmId()             { return 0; }
        @Override public long price()             { return 0; }
        @Override public long stopPrice()         { return 0; }
        @Override public long quantity()          { return 0; }
        @Override public long displayQuantity()   { return 0; }
        @Override public long minQuantity()       { return 0; }
        @Override public long receiptTimestampNs(){ return 0; }
        @Override public String clOrdId()         { return ""; }
    }
}
