/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.agrona.DirectBuffer;
import org.jctools.queues.SpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;

import io.aeron.Publication;
import io.micrometer.core.instrument.Counter;
import uk.co.real_logic.artio.session.Session;

/// T-0121 — per-writer drain thread that pulls [FrameSlot] records from a
/// bounded SPSC queue, frames the wire bytes via [MdArtioFixFramer], and
/// hands them to the subscriber's Artio [Session] through an [ArtioFrameSender].
///
/// **Replaces** the legacy `MdFixWriter` which wrapped a `QuickFIX/J Message`
/// for QFJ's `Session.sendToTarget` path. Production wiring swaps in the
/// new writer in Step 4 of the T-0121 migration. Until then both classes
/// coexist on this branch.
///
/// **Routing.** [FrameSlot#msgType] selects the standard FIX 4.4 wire
/// type — `'W'` snapshot, `'X'` incremental refresh, `'f'` security
/// status, `'h'` trading session status — and is also packed into the
/// `messageType` long passed to `trySend`.
///
/// **SeqNum and the send** (T-0259). The session's next sequence number is taken, the frame
/// built and the message sent by the [ArtioFrameSender], under the lock of the session's library
/// publication. The library's poller sends on that publication too (heartbeats, logon, logout,
/// rejects), and a send from this thread at the same time corrupted it: every market-data
/// message after it was lost.
///
/// **Allocation profile.** The hot path
/// (`poll → resolve → frame → trySend → release`) allocates only what
/// `Session.trySend` chooses to. The framer's internal buffer is reused
/// across slots.
public final class MdArtioFixWriter implements Runnable, FrameSlotWriter {

    /// T-0125 throughput-measurement counters. **Not for production telemetry**
    /// — Micrometer counters are the production observability surface. These
    /// `AtomicLong`s are read by `MdThroughputBenchmark` after each JMH
    /// iteration to compute server-side delivered-events / back-pressure
    /// rates. Volatile reads on a long are cheap; writes are uncontended in
    /// single-writer (single-thread-per-pool) operation, so the cost is in
    /// the noise of `Session.trySend`. The benchmark resets the counters
    /// between trials via `resetThroughputCounters()`.
    public static final AtomicLong THROUGHPUT_SEND_OK = new AtomicLong();
    /// Increments on every `Session.trySend` returning a negative `position`
    /// (`BACK_PRESSURED`, `ADMIN_ACTION`, `NOT_CONNECTED`). Used by the
    /// throughput benchmark to surface the back-pressure rate alongside the
    /// successful-send rate. Independent of the Micrometer
    /// `missedFramesCounter` so the benchmark doesn't have to depend on a
    /// `MeterRegistry`.
    public static final AtomicLong THROUGHPUT_SEND_BACKPRESSURED = new AtomicLong();

    private static final long PARK_NANOS = 100_000L;

    /// Default-charset epoch-millis sending time. FIX 4.4 spec requires
    /// `YYYYMMDD-HH:MM:SS.sss`; the framer's [MdArtioFixFramer]
    /// renders epoch millis to that form.
    private final Logger log = LoggerFactory.getLogger(MdArtioFixWriter.class);

    private final int writerIndex;
    private final SpscArrayQueue<FrameSlot> frameQueue;
    private final FrameSlotPool slotPool;
    private final ArtioSessionResolver sessionResolver;
    private final Counter missedFramesCounter;
    private final MdArtioFixFramer framer;
    /// T-0259: sends through the lock of the session's library publication.
    private final ArtioFrameSender sender;
    /// The slot being sent, framed once its sequence number is known. Writer thread only.
    private final SlotFrame sequencedFrame = new SlotFrame();

    private volatile boolean running;
    private volatile @Nullable Thread worker;

    /// Creates a writer.
    ///
    /// @param writerIndexArg        non-negative ordinal; appears in the
    ///                              drain-thread name
    /// @param queueCapacity         SPSC queue capacity
    /// @param slotPoolArg           pool the drained slots are released to
    /// @param sessionResolverArg    `SubscriberSnapshot → Artio Session` lookup
    /// @param missedFramesCounterArg Micrometer counter incremented on
    ///                              overflow / send failure
    /// @param frameBufferCapacity   framer output-buffer size in bytes
    /// @param senderArg             sends a framed message to a session, serialised with every
    ///                              other send on its publication (T-0259)
    public MdArtioFixWriter(
            final int writerIndexArg,
            final int queueCapacity,
            final FrameSlotPool slotPoolArg,
            final ArtioSessionResolver sessionResolverArg,
            final Counter missedFramesCounterArg,
            final int frameBufferCapacity,
            final ArtioFrameSender senderArg) {
        if (writerIndexArg < 0) {
            throw new IllegalArgumentException("writerIndex must be non-negative");
        }
        this.writerIndex = writerIndexArg;
        this.frameQueue = new SpscArrayQueue<>(queueCapacity);
        this.slotPool = Objects.requireNonNull(slotPoolArg, "slotPool");
        this.sessionResolver = Objects.requireNonNull(sessionResolverArg, "sessionResolver");
        this.missedFramesCounter = Objects.requireNonNull(missedFramesCounterArg, "missedFramesCounter");
        this.framer = new MdArtioFixFramer(frameBufferCapacity);
        this.sender = Objects.requireNonNull(senderArg, "sender");
    }

    /// Returns this writer's frame-slot pool.
    ///
    /// @return the slot pool
    @Override
    public FrameSlotPool slotPool() { return slotPool; }

    /// Offers a populated slot to this writer's SPSC queue. Returns
    /// `false` and increments the missed-frames counter on overflow.
    /// On success, unparks the worker thread so a newly-offered slot
    /// is processed within a thread-wakeup round-trip rather than
    /// waiting up to `PARK_NANOS` for the next poll iteration.
    ///
    /// @param slot the populated slot
    /// @return `true` if accepted; `false` on overflow
    @Override
    public boolean offer(final FrameSlot slot) {
        if (frameQueue.offer(slot)) {
            final Thread t = worker;
            if (t != null) {
                LockSupport.unpark(t);
            }
            return true;
        }
        missedFramesCounter.increment();
        slotPool.release(slot);
        return false;
    }

    /// Returns the writer ordinal.
    ///
    /// @return the writer ordinal
    public int writerIndex() { return writerIndex; }

    /// Returns the current SPSC-queue size.
    ///
    /// @return the queue size
    public int queueSize() { return frameQueue.size(); }

    /// Starts the drain loop on a new daemon thread named
    /// `md-artio-fix-writer-N`.
    public void start() {
        if (running) {
            return;
        }
        running = true;
        final Thread t = new Thread(this, "md-artio-fix-writer-" + writerIndex);
        t.setDaemon(true);
        this.worker = t;
        t.start();
    }

    /// Signals shutdown and unparks the worker. Idempotent.
    public void stop() {
        running = false;
        final Thread t = worker;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    @Override
    public void run() {
        while (running) {
            // T-0168 head-of-line hold: peek the head and honour its
            // not-before deadline before polling. A uniform per-venue latency
            // keeps frames FIFO, so holding the head also holds its
            // successors — the correct, order-preserving behaviour (never
            // reorder around a held frame).
            final FrameSlot head = frameQueue.peek();
            if (head == null) {
                LockSupport.parkNanos(PARK_NANOS);
                continue;
            }
            final long notBefore = head.notBeforeNanos();
            if (notBefore != 0L) {
                final long remaining = notBefore - System.nanoTime();
                if (remaining > 0L) {
                    // Bound the park by the head's not-before so a delayed frame
                    // flushes promptly when due; stop()/offer() unpark earlier.
                    LockSupport.parkNanos(remaining);
                    continue;
                }
            }
            final FrameSlot slot = frameQueue.poll();
            if (slot == null) {
                continue;
            }
            try {
                processSlot(slot);
            } catch (final RuntimeException ex) {
                log.warn("md-artio-fix-writer-{}: failed processing slot", writerIndex, ex);
            } finally {
                slotPool.release(slot);
            }
        }
    }

    /// Drains every pending slot from the SPSC queue synchronously on
    /// the calling thread. Test-only — production drains via [#run()]
    /// on the daemon thread.
    ///
    /// @return the number of slots processed
    public int drainPending() {
        int n = 0;
        FrameSlot head;
        while ((head = frameQueue.peek()) != null) {
            // T-0168 head-of-line hold: stop draining once the head is not yet
            // due, preserving FIFO order (a held head blocks its successors).
            final long notBefore = head.notBeforeNanos();
            if (notBefore != 0L && System.nanoTime() < notBefore) {
                break;
            }
            final FrameSlot slot = frameQueue.poll();
            if (slot == null) {
                break;
            }
            try {
                processSlot(slot);
            } catch (final RuntimeException ex) {
                log.warn("md-artio-fix-writer-{}: failed processing slot", writerIndex, ex);
            } finally {
                slotPool.release(slot);
            }
            n++;
        }
        return n;
    }

    /// Processes a single slot. Public so unit tests can exercise the
    /// SUB-7 / state-transition contract on the caller's thread.
    ///
    /// @param slot the populated slot to drain
    public void processSlot(final FrameSlot slot) {
        final SubscriberSnapshot subscriber = slot.subscriber();
        final byte[] bodyBuf = slot.bodyBuf();
        if (subscriber == null || bodyBuf == null || slot.bodyLength() == 0) {
            return;
        }

        final Session session = sessionResolver.resolve(subscriber);
        if (session == null || !session.isActive()) {
            log.debug("md-artio-fix-writer-{}: no active session for subscriber", writerIndex);
            subscriber.pendingFrames().decrementAndGet();
            return;
        }

        final byte msgType = slot.msgType();
        final int spliceOffset;
        final byte[] mdReqId;
        // Artio's `messageType` long is the MsgType ASCII packed little-endian;
        // single-char types are the byte itself, the two-char `35=BY` is packed.
        final long artioMessageType;
        switch (msgType) {
            case FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH,
                 FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH -> {
                spliceOffset = slot.spliceOffset();
                mdReqId = subscriber.mdReqId();
                artioMessageType = msgType;
            }
            case FrameSlot.MSG_TYPE_SECURITY_STATUS,
                 FrameSlot.MSG_TYPE_TRADING_SESSION_STATUS -> {
                // No MDReqID on 35=f / 35=h.
                spliceOffset = -1;
                mdReqId = MdArtioFramerConstants.EMPTY;
                artioMessageType = msgType;
            }
            case FrameSlot.MSG_TYPE_APPL_MSG_REPORT -> {
                // T-0177: 35=BY ApplicationMessageReport (REPLAY complete) — no
                // MDReqID, and the wire MsgType is the two chars "BY" (packed
                // little-endian 'B' | ('Y' << 8)); the body already carries
                // "35=BY", so this only fixes the Artio messageType metadata.
                spliceOffset = -1;
                mdReqId = MdArtioFramerConstants.EMPTY;
                artioMessageType = 'B' | ('Y' << 8);
            }
            default -> {
                log.warn("md-artio-fix-writer-{}: unknown msgType 0x{} — dropping slot",
                        writerIndex, Integer.toHexString(msgType & 0xFF));
                subscriber.pendingFrames().decrementAndGet();
                return;
            }
        }

        // T-0259: the sequence number is taken, the frame built and the message sent under the
        // lock of the session's publication, which the library's poller sends under too.
        sequencedFrame.prepare(slot, subscriber, bodyBuf, mdReqId, spliceOffset);
        final long position = sender.sendNextInSequence(session, sequencedFrame, artioMessageType);

        if (position < 0L) {
            onSendFailed(subscriber, session, position, msgType);
            return;
        }
        THROUGHPUT_SEND_OK.incrementAndGet();

        if (slot.initialSnapshot()) {
            subscriber.stateHolder().setState(SessionState.ACTIVE);
        }
        subscriber.pendingFrames().decrementAndGet();
    }

    /// Accounts for a frame Artio refused (`position < 0`): the frame is lost for this
    /// subscriber.
    private void onSendFailed(final SubscriberSnapshot subscriber, final Session session, final long position,
                              final byte msgType) {
        // BACK_PRESSURED / ADMIN_ACTION / NOT_CONNECTED — telemetry hook
        // for the missed-frames counter.
        if (position == Publication.BACK_PRESSURED
                || position == Publication.ADMIN_ACTION) {
            missedFramesCounter.increment();
        }
        THROUGHPUT_SEND_BACKPRESSURED.incrementAndGet();
        log.debug("md-artio-fix-writer-{}: trySend failed position={} session={}",
                writerIndex, position, session.id());
        subscriber.pendingFrames().decrementAndGet();
        // T-0216: the frame is lost for this subscriber; the dispatcher's slow-consumer
        // policy acts on the marker (resync snapshot, disconnect, or nothing).
        subscriber.recordDroppedFrame(msgType);
    }

    /// T-0125 — resets both throughput counters to zero. Called by
    /// `MdThroughputBenchmark.@Setup(Level.Iteration)` between iterations
    /// so each iteration's measurement is independent.
    public static void resetThroughputCounters() {
        THROUGHPUT_SEND_OK.set(0L);
        THROUGHPUT_SEND_BACKPRESSURED.set(0L);
    }

    /// The slot being sent, as a [ArtioFrameSender.SequencedFrame]: framed by [#frame] once the
    /// sender has taken the session's next sequence number. Reused for every slot; writer thread
    /// only.
    private final class SlotFrame implements ArtioFrameSender.SequencedFrame {
        private @Nullable FrameSlot slot;
        private @Nullable SubscriberSnapshot subscriber;
        private byte[] body = MdArtioFramerConstants.EMPTY;
        private byte[] mdReqId = MdArtioFramerConstants.EMPTY;
        private int spliceOffset;

        void prepare(final FrameSlot slotArg, final SubscriberSnapshot subscriberArg, final byte[] bodyArg,
                final byte[] mdReqIdArg, final int spliceOffsetArg) {
            this.slot = slotArg;
            this.subscriber = subscriberArg;
            this.body = bodyArg;
            this.mdReqId = mdReqIdArg;
            this.spliceOffset = spliceOffsetArg;
        }

        @Override
        public void frame(final int seqNum) {
            final FrameSlot s = Objects.requireNonNull(slot, "slot");
            final SubscriberSnapshot sub = Objects.requireNonNull(subscriber, "subscriber");
            // T-0126 tuning tip 2: CompIDs are pre-encoded as ASCII bytes on the
            // SubscriberSnapshot at subscribe time; framer does a single bulk
            // putBytes per CompID instead of a per-char copy on every message.
            final byte[] senderCompIdBytes = sub.senderCompIdAscii();
            final byte[] targetCompIdBytes = sub.targetCompIdAscii();
            // T-0034 / ADR-034: frame the subscriber's bound dialect — BeginString
            // (8) and, for FIXT.1.1 plugins, the ApplVerID (1128). FIX 4.4
            // subscribers carry "8=FIX.4.4" with an empty ApplVerID, so the wire
            // shape is unchanged.
            final byte[] beginStringPrefix = sub.beginStringPrefixAscii();
            final byte[] applVerIdBytes = sub.applVerIdAscii();
            framer.frame(
                    body, s.bodyOffset(), s.bodyLength(),
                    mdReqId, 0, mdReqId.length, spliceOffset,
                    senderCompIdBytes, 0, senderCompIdBytes.length,
                    targetCompIdBytes, 0, targetCompIdBytes.length,
                    beginStringPrefix, applVerIdBytes, 0, applVerIdBytes.length,
                    seqNum, RealTime.millis());
        }

        @Override
        public DirectBuffer buffer() {
            return framer.buffer();
        }

        @Override
        public int offset() {
            return framer.frameOffset();
        }

        @Override
        public int length() {
            return framer.frameLength();
        }
    }
}
