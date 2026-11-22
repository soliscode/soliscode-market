/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.concurrent.atomic.AtomicBoolean;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

import com.soliscode.market.marketdata.AeronRelayChannel;
import com.soliscode.market.marketdata.RelayMatchingEventConsumer;

import io.aeron.Aeron;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.logbuffer.Header;

/// Relay-side Aeron Archive replay for Topology C late-joiner catch-up.
///
/// Startup sequence (gap-free):
/// 1. Subscribe to the live stream immediately so frames published during
///    replay are buffered in the live subscription.
/// 2. Connect to the primary's `AeronArchive` and locate the last recording.
/// 3. Query the current recording position (or stop position if inactive) to
///    bound the replay length — avoids indefinitely tailing an ongoing recording.
/// 4. Start a bounded replay to `(replayChannel, replayStreamId)` and poll
///    until the image closes (archive has delivered exactly `length` bytes).
/// 5. Set `archiveReplayComplete` to `true`.
/// 6. Continue polling the live subscription (already subscribed, no gap).
///
/// If no recording exists, the replay phase is skipped and
/// `archiveReplayComplete` is set immediately.
///
/// All frames (replay and live) are dispatched through
/// `RelayMatchingEventConsumer.onFrame` so the relay's depth cache and
/// subscriber fan-out receive the complete history.
public final class AeronArchiveReplay implements DisposableBean {

    private static final Logger LOG = LoggerFactory.getLogger(AeronArchiveReplay.class);

    private static final int FRAGMENT_LIMIT = 10;

    private final Aeron aeron;
    private final String archiveControlChannel;
    private final int archiveControlStreamId;
    private final String liveChannel;
    private final int liveStreamId;
    private final String replayChannel;
    private final int replayStreamId;
    private final RelayMatchingEventConsumer dispatcher;
    private final AtomicBoolean archiveReplayComplete;
    private final AtomicBoolean relayReady;
    private final byte[] readBuffer;

    private volatile boolean running = true;
    @Nullable private Thread thread;

    AeronArchiveReplay(
            final Aeron aeronArg,
            final String archiveControlChannelArg,
            final int archiveControlStreamIdArg,
            final String liveChannelArg,
            final int liveStreamIdArg,
            final String replayChannelArg,
            final int replayStreamIdArg,
            final RelayMatchingEventConsumer dispatcherArg,
            final AtomicBoolean archiveReplayCompleteArg,
            final AtomicBoolean relayReadyArg,
            final int maxBodyBytes) {
        this.aeron = aeronArg;
        this.archiveControlChannel = archiveControlChannelArg;
        this.archiveControlStreamId = archiveControlStreamIdArg;
        this.liveChannel = liveChannelArg;
        this.liveStreamId = liveStreamIdArg;
        this.replayChannel = replayChannelArg;
        this.replayStreamId = replayStreamIdArg;
        this.dispatcher = dispatcherArg;
        this.archiveReplayComplete = archiveReplayCompleteArg;
        this.relayReady = relayReadyArg;
        this.readBuffer = new byte[maxBodyBytes];
    }

    void start() {
        Thread t = new Thread(this::run, "md-relay-archive-c");
        t.setDaemon(true);
        t.start();
        thread = t;
    }

    /// Signals the replay/poll thread to exit and waits for it to terminate.
    /// Joining is required: this thread holds an Aeron `Subscription` and an
    /// `AeronArchive` whose log buffers it actively reads via mmap. If
    /// downstream cleanup unmaps those buffers (e.g. `Aeron.close()`) while
    /// the thread is mid-`Image.poll`, it SIGSEGVs.
    ///
    /// **T-0053**: same hardening as `RelayFramePollLoop.stop()` —
    /// 30s timeout (was 5s, which could expire under parallel-fork CPU
    /// contention) and ERROR-level log on expiry (the next bean
    /// destruction is essentially guaranteed to SIGSEGV at that point).
    @Override
    public void destroy() {
        running = false;
        Thread t = thread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(30_000);
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (t.isAlive()) {
                LOG.error("AeronArchiveReplay did not exit within 30s; "
                        + "downstream Subscription.close() / Aeron.close() will "
                        + "likely SIGSEGV due to mmap-after-unmap on the still-active poll thread");
            }
        }
    }

    private void run() {
        LOG.info("AeronArchiveReplay starting: liveChannel={} liveStreamId={}",
                liveChannel, liveStreamId);

        // Subscribe to the live stream first so frames published during replay
        // are buffered in the subscription and not lost.
        Subscription liveSub = aeron.addSubscription(liveChannel, liveStreamId);

        AeronArchive archive = AeronArchive.connect(
                new AeronArchive.Context()
                        .aeron(aeron)
                        .controlRequestChannel(archiveControlChannel)
                        .controlRequestStreamId(archiveControlStreamId)
                        .controlResponseChannel("aeron:udp?endpoint=localhost:0"));

        try {
            if (replayHistory(archive)) {
                archiveReplayComplete.set(true);
                relayReady.set(true);
                pollLive(liveSub);
            }
        } catch (final Exception e) {
            if (running) {
                LOG.error("AeronArchiveReplay failed", e);
            }
        } finally {
            liveSub.close();
            archive.close();
        }
    }

    /// Replays the last recording up to where it was written when the replay began.
    ///
    /// @return whether to go on to the live stream: `false` if stopped during the replay
    private boolean replayHistory(final AeronArchive archive) {
        long recordingId = findLastRecordingId(archive);
        if (recordingId == Aeron.NULL_VALUE) {
            LOG.info("AeronArchiveReplay: no recording found — skipping to live");
            return true;
        }

        // Bound the replay to the current write head so we do not tail
        // an ongoing recording indefinitely.
        long replayLength = resolveReplayLength(archive, recordingId);
        if (replayLength <= 0) {
            LOG.info("AeronArchiveReplay: empty recording — skipping to live");
            return true;
        }

        LOG.info("AeronArchiveReplay: replaying recordingId={} length={}",
                recordingId, replayLength);

        long replaySessionId = archive.startReplay(
                recordingId, 0, replayLength, replayChannel, replayStreamId);
        Subscription replaySub = aeron.addSubscription(replayChannel, replayStreamId);
        try {
            pollReplay(replaySub);
            if (!running) {
                return false;
            }
            LOG.info("AeronArchiveReplay: replay complete — switching to live");
            return true;
        } finally {
            replaySub.close();
            archive.stopReplay(replaySessionId);
        }
    }

    /// Polls the bounded replay until its image closes.
    private void pollReplay(final Subscription replaySub) {
        // Wait for the replay image to appear.
        while (running && replaySub.imageCount() == 0) {
            Thread.onSpinWait();
        }

        // Poll until the bounded replay image closes.
        boolean imageActive = replaySub.imageCount() > 0;
        while (running && imageActive) {
            int count = replaySub.poll(this::handleFragment, FRAGMENT_LIMIT);
            if (count == 0) {
                imageActive = replaySub.imageCount() > 0;
                if (imageActive) {
                    Thread.onSpinWait();
                }
            }
        }
    }

    private void pollLive(final Subscription liveSub) {
        while (running) {
            int count = liveSub.poll(this::handleFragment, FRAGMENT_LIMIT);
            if (count == 0) {
                Thread.onSpinWait();
            }
        }
    }

    private long resolveReplayLength(final AeronArchive archive, final long recordingId) {
        // For an active recording use the current write position; for a stopped
        // recording use its stop position.
        long pos = archive.getRecordingPosition(recordingId);
        if (pos != AeronArchive.NULL_POSITION) {
            return pos;
        }
        pos = archive.getStopPosition(recordingId);
        return pos == AeronArchive.NULL_POSITION ? 0 : pos;
    }

    private long findLastRecordingId(final AeronArchive archive) {
        long[] latest = {Aeron.NULL_VALUE};
        archive.listRecordingsForUri(0, Integer.MAX_VALUE, liveChannel, liveStreamId,
                (controlSessionId, correlationId, recordingId, startTimestamp,
                 stopTimestamp, startPosition, stopPosition, initialTermId,
                 segmentFileLength, termBufferLength, mtuLength, sessionId,
                 streamId, strippedChannel, originalChannel, sourceIdentity)
                -> latest[0] = recordingId);
        return latest[0];
    }

    /// Dispatches one relay frame: its header, then its body.
    ///
    /// @param buffer the frame
    /// @param offset where it starts
    /// @param length its length
    /// @param header the fragment's header
    void handleFragment(final DirectBuffer buffer, final int offset,
                        final int length, final Header header) {
        if (length < AeronRelayChannel.FRAME_HEADER_BYTES) {
            return;
        }
        byte frameType    = buffer.getByte(offset);
        int  instrumentId = buffer.getInt(offset + 1);
        long seq          = buffer.getLong(offset + 5);
        int  bodyLength   = buffer.getInt(offset + 13);
        if (bodyLength < 0 || bodyLength > readBuffer.length) {
            LOG.warn("AeronArchiveReplay: invalid body length {}", bodyLength);
            return;
        }
        if (bodyLength > 0) {
            buffer.getBytes(offset + AeronRelayChannel.FRAME_HEADER_BYTES,
                    readBuffer, 0, bodyLength);
        }
        dispatcher.onFrame(frameType, instrumentId, seq, readBuffer, 0, bodyLength);
    }
}
