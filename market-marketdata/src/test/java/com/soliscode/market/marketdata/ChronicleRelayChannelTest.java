/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for `ChronicleRelayChannel` — frame roundtrip across the
/// 17-byte header for each surviving `RelayFrameType`, empty-poll
/// semantics, sequence and instrumentId preservation, and
/// independent-tailer replay.
class ChronicleRelayChannelTest {

    private static final int MAX_BODY = 4096;

    private ChronicleRelayChannel channel;
    private Path queueDir;

    @BeforeEach
    void setUp(final @TempDir Path queueDirArg) {
        queueDir = queueDirArg;
        // tailFromStart=true so frames written in the test surface on poll;
        // the default constructor positions the tailer at the end.
        channel = new ChronicleRelayChannel(queueDir, LegacyRollCycles.HOURLY,
                /*sourceId=*/1, MAX_BODY, /*tailFromStart=*/true);
    }

    @AfterEach
    void tearDown() {
        if (channel != null) {
            channel.close();
        }
    }

    @Test
    @DisplayName("poll frame returns false when channel is empty")
    void pollFrameReturnsFalseWhenChannelIsEmpty() {
        CapturingHandler handler = new CapturingHandler();
        assertThat(channel.pollFrame(handler)).isFalse();
        assertThat(handler.frames).isEmpty();
    }

    @Test
    @DisplayName("publish and poll matching event frame roundtrips header and body")
    void publishAndPollMatchingEventFrameRoundtripsHeaderAndBody() {
        byte[] body = new byte[]{1, 2, 3, 4, 5};
        assertThat(channel.publishFrame(RelayFrameType.MATCHING_EVENT.value(),
                /*instrumentId=*/42, /*seq=*/100L,
                body, 0, body.length)).isTrue();

        CapturingHandler handler = new CapturingHandler();
        assertThat(channel.pollFrame(handler)).isTrue();

        assertThat(handler.frames).hasSize(1);
        CapturedFrame f = handler.frames.get(0);
        assertThat(f.frameType).isEqualTo(RelayFrameType.MATCHING_EVENT.value());
        assertThat(f.instrumentId).isEqualTo(42);
        assertThat(f.seq).isEqualTo(100L);
        assertThat(f.body).containsExactly(1, 2, 3, 4, 5);
    }

    @Test
    @DisplayName("publish and poll dump frames roundtrip in order")
    void publishAndPollDumpFramesRoundtripInOrder() {
        channel.publishFrame(RelayFrameType.DUMP_BEGIN.value(),
                /*instrumentId=*/-1, /*seq=*/0L, new byte[0], 0, 0);
        channel.publishFrame(RelayFrameType.DUMP_ENTRY.value(),
                /*instrumentId=*/1, /*seq=*/0L,
                new byte[]{0x11, 0x22}, 0, 2);
        channel.publishFrame(RelayFrameType.DUMP_ENTRY.value(),
                /*instrumentId=*/2, /*seq=*/0L,
                new byte[]{0x33, 0x44}, 0, 2);
        channel.publishFrame(RelayFrameType.DUMP_END.value(),
                /*instrumentId=*/-1, /*seq=*/0L, new byte[0], 0, 0);

        CapturingHandler handler = new CapturingHandler();
        for (int i = 0; i < 4; i++) {
            assertThat(channel.pollFrame(handler)).as("poll %d", i).isTrue();
        }
        assertThat(channel.pollFrame(handler)).isFalse();

        assertThat(handler.frames).hasSize(4);
        assertThat(handler.frames.get(0).frameType)
                .isEqualTo(RelayFrameType.DUMP_BEGIN.value());
        assertThat(handler.frames.get(1).frameType)
                .isEqualTo(RelayFrameType.DUMP_ENTRY.value());
        assertThat(handler.frames.get(1).instrumentId).isEqualTo(1);
        assertThat(handler.frames.get(1).body).containsExactly(0x11, 0x22);
        assertThat(handler.frames.get(2).frameType)
                .isEqualTo(RelayFrameType.DUMP_ENTRY.value());
        assertThat(handler.frames.get(2).instrumentId).isEqualTo(2);
        assertThat(handler.frames.get(2).body).containsExactly(0x33, 0x44);
        assertThat(handler.frames.get(3).frameType)
                .isEqualTo(RelayFrameType.DUMP_END.value());
    }

    @Test
    @DisplayName("publish and poll interleaved matching events preserves frame boundaries")
    void publishAndPollInterleavedMatchingEventsPreservesFrameBoundaries() {
        channel.publishFrame(RelayFrameType.MATCHING_EVENT.value(), 1, 10L,
                new byte[]{1}, 0, 1);
        channel.publishFrame(RelayFrameType.MATCHING_EVENT.value(), 1, 11L,
                new byte[]{2, 3}, 0, 2);
        channel.publishFrame(RelayFrameType.MATCHING_EVENT.value(), 1, 12L,
                new byte[]{4, 5, 6}, 0, 3);

        CapturingHandler handler = new CapturingHandler();
        while (channel.pollFrame(handler)) {
            // drain
        }

        assertThat(handler.frames).hasSize(3);
        assertThat(handler.frames.get(0).frameType)
                .isEqualTo(RelayFrameType.MATCHING_EVENT.value());
        assertThat(handler.frames.get(0).seq).isEqualTo(10L);
        assertThat(handler.frames.get(1).seq).isEqualTo(11L);
        assertThat(handler.frames.get(1).body).containsExactly(2, 3);
        assertThat(handler.frames.get(2).seq).isEqualTo(12L);
        assertThat(handler.frames.get(2).body).containsExactly(4, 5, 6);
    }

    @Test
    @DisplayName("publish frame oversized body throws on poll")
    void publishFrameOversizedBodyThrowsOnPoll() {
        int oversize = MAX_BODY + 16;
        byte[] big = new byte[oversize];
        Arrays.fill(big, (byte) 0x77);
        channel.publishFrame(RelayFrameType.MATCHING_EVENT.value(), 1, 1L,
                big, 0, oversize);

        CapturingHandler handler = new CapturingHandler();
        assertThatThrownBy(() -> channel.pollFrame(handler))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exceeds scratch buffer capacity");
    }

    /// Back-compat `poll(RelayMessageHandler)` surfaces frame bodies — kept
    /// because Feature 006 callers predate `pollFrame` and still expect the
    /// flatter `(instrumentId, body, offset, length)` callback.
    @Test
    @DisplayName("poll back compat surfaces frame bodies")
    void pollBackCompatSurfacesFrameBodies() {
        channel.publish(/*instrumentId=*/99, new byte[]{9, 8, 7}, 0, 3);

        List<byte[]> captured = new ArrayList<>();
        int[] instrumentIds = new int[1];
        boolean consumed = channel.poll((instrumentId, body, offset, length) -> {
            instrumentIds[0] = instrumentId;
            captured.add(Arrays.copyOfRange(body, offset, offset + length));
        });

        assertThat(consumed).isTrue();
        assertThat(instrumentIds[0]).isEqualTo(99);
        assertThat(captured).hasSize(1);
        assertThat(captured.get(0)).containsExactly(9, 8, 7);
    }

    @Test
    @DisplayName("a document shorter than the frame header is skipped")
    void aDocumentShorterThanTheFrameHeaderIsSkipped() {
        writeRaw(bytes -> bytes.writeByte((byte) 0x02).writeInt(7));
        channel.publishFrame(RelayFrameType.MATCHING_EVENT.value(), 5, 6L, new byte[]{1}, 0, 1);

        CapturingHandler handler = new CapturingHandler();
        assertThat(channel.pollFrame(handler)).as("the short document is consumed, not delivered").isFalse();
        assertThat(handler.frames).isEmpty();
        assertThat(channel.pollFrame(handler)).isTrue();
        assertThat(handler.frames).hasSize(1);
        assertThat(handler.frames.get(0).instrumentId).isEqualTo(5);
    }

    @Test
    @DisplayName("a body longer than the reader's buffer is refused")
    void aBodyLongerThanTheReadersBufferIsRefused() {
        channel.publishFrame(RelayFrameType.MATCHING_EVENT.value(), 5, 6L, new byte[16], 0, 16);
        ChronicleRelayChannel smallReader = new ChronicleRelayChannel(queueDir, LegacyRollCycles.HOURLY,
                /*sourceId=*/1, /*maxBodyBytes=*/ 8, /*tailFromStart=*/true);
        try {
            assertThatThrownBy(() -> smallReader.pollFrame(new CapturingHandler()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("exceeds scratch buffer capacity 8");
        } finally {
            smallReader.close();
        }
    }

    @Test
    @DisplayName("a negative body length is refused")
    void aNegativeBodyLengthIsRefused() {
        writeRaw(bytes -> bytes.writeByte((byte) 0x02).writeInt(7).writeLong(1L).writeInt(-1));

        assertThatThrownBy(() -> channel.pollFrame(new CapturingHandler()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("frame body length -1");
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /// Appends one document of raw bytes to the channel's queue, bypassing the frame encoder.
    private void writeRaw(final Consumer<Bytes<?>> writer) {
        try (ChronicleQueue raw = ChronicleQueue.singleBuilder(queueDir).rollCycle(LegacyRollCycles.HOURLY)
                .sourceId(1).build();
             ExcerptAppender appender = raw.createAppender();
             DocumentContext dc = appender.writingDocument()) {
            writer.accept(dc.wire().bytes());
        }
    }

    private static final class CapturedFrame {
        final byte frameType;
        final int instrumentId;
        final long seq;
        final byte[] body;

        CapturedFrame(final byte frameTypeArg, final int instrumentIdArg, final long seqArg, final byte[] bodyArg) {
            this.frameType = frameTypeArg;
            this.instrumentId = instrumentIdArg;
            this.seq = seqArg;
            this.body = bodyArg;
        }
    }

    private static final class CapturingHandler implements RelayFrameHandler {
        final List<CapturedFrame> frames = new ArrayList<>();

        @Override
        public void onFrame(final byte frameType, final int instrumentId, final long seq,
                            final byte[] body, final int offset, final int length) {
            // Deep-copy: the scratch buffer is reused across polls.
            byte[] copy = Arrays.copyOfRange(body, offset, offset + length);
            frames.add(new CapturedFrame(frameType, instrumentId, seq, copy));
        }
    }
}
