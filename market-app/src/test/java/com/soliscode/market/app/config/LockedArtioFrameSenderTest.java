/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.marketdata.fixmd.ArtioFrameSender;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0259 — the market-data modules' sends take the session's next sequence number, frame and
/// send under the lock of the session's publication (`SessionOutboundWriter`), the lock every other
/// send on it and the library's poll take.
@Tag("unit")
class LockedArtioFrameSenderTest {

    private static final long MESSAGE_TYPE = 'W';

    @Test
    @DisplayName("the frame is framed with the next sequence number and sent with it")
    void theFrameIsFramedWithTheNextSequenceNumberAndSentWithIt() {
        Session session = mock(Session.class);
        when(session.lastSentMsgSeqNum()).thenReturn(41);
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong())).thenReturn(7L);
        RecordingFrame frame = new RecordingFrame(() -> { });

        long position = LockedArtioFrameSender.INSTANCE.sendNextInSequence(session, frame, MESSAGE_TYPE);

        assertThat(position).isEqualTo(7L);
        assertThat(frame.framedWith.get()).isEqualTo(42);
        verify(session).trySend(eq(frame.buffer()), eq(0), eq(16), eq(42), eq(MESSAGE_TYPE));
    }

    @Test
    @DisplayName("while one send is framing another send on the session waits")
    void whileOneSendIsFramingAnotherSendOnTheSessionWaits() throws Exception {
        Session session = mock(Session.class);
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong())).thenReturn(1L);
        CompletableFuture<Long> other = new CompletableFuture<>();
        AtomicInteger otherDoneWhileFraming = new AtomicInteger(-1);
        RecordingFrame frame = new RecordingFrame(() -> {
            Thread t = new Thread(() -> other.complete(LockedArtioFrameSender.INSTANCE.sendNextInSequence(session,
                    new RecordingFrame(() -> { }), MESSAGE_TYPE)));
            t.start();
            try {
                other.get(200, TimeUnit.MILLISECONDS);
                otherDoneWhileFraming.set(1);
            } catch (final TimeoutException e) {
                otherDoneWhileFraming.set(0);
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        });

        LockedArtioFrameSender.INSTANCE.sendNextInSequence(session, frame, MESSAGE_TYPE);

        assertThat(otherDoneWhileFraming.get()).as("the other send waited for this one").isZero();
        assertThat(other.get(5, TimeUnit.SECONDS)).as("and went ahead after it").isEqualTo(1L);
    }

    /// A 16-byte frame that records the sequence number it was framed with.
    private static final class RecordingFrame implements ArtioFrameSender.SequencedFrame {
        private final AtomicInteger framedWith = new AtomicInteger();
        private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[16]);
        private final Runnable whileFraming;

        RecordingFrame(final Runnable whileFramingArg) {
            this.whileFraming = whileFramingArg;
        }

        @Override
        public void frame(final int seqNum) {
            framedWith.set(seqNum);
            whileFraming.run();
        }

        @Override
        public DirectBuffer buffer() {
            return buffer;
        }

        @Override
        public int offset() {
            return 0;
        }

        @Override
        public int length() {
            return 16;
        }
    }
}
