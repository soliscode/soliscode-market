package com.soliscode.market.marketdata.fixmd;

import java.util.Objects;
import java.util.concurrent.locks.LockSupport;

import org.jctools.queues.SpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.marketdata.PreEncodedRawIncrementalRefreshMessage;
import com.soliscode.market.marketdata.PreEncodedRawSecurityStatusMessage;
import com.soliscode.market.marketdata.PreEncodedRawSnapshotMessage;
import com.soliscode.market.marketdata.PreEncodedRawTradingSessionStatusMessage;

import quickfix.Message;
import quickfix.SessionID;
import quickfix.SessionNotFound;

import io.micrometer.core.instrument.Counter;

/// Per-writer drain thread that consumes [FrameSlot] records from a bounded SPSC
/// queue, assembles the per-subscriber FIX body (splicing in `262=<mdReqId><SOH>`)
/// via the appropriate `PreEncodedRawBody*Message`, hands the message to the
/// [MdFixMessageSink] (production: QFJ `Session.sendToTarget`), releases the slot
/// back to the writer's [FrameSlotPool], and transitions the subscriber's
/// [SessionState] from `PENDING_SNAPSHOT` to `ACTIVE` when the slot carried the
/// initial snapshot.
///
/// **Routing.** [FrameSlot#msgType] selects between
/// [PreEncodedRawIncrementalRefreshMessage] (`'X'`) and
/// [PreEncodedRawSnapshotMessage] (`'W'`). Both are pre-allocated per writer and
/// reused across events.
///
/// **Concurrency.** Single consumer of the SPSC queue; single owner of the two
/// pre-allocated typed messages. The body bytes referenced by the slot are
/// dispatcher-owned (or a per-subscription copy per `substrate-refactor-design.md
/// §5.4`); this writer reads them into its message buffer once per slot.
///
/// **Allocation.** The hot path (`poll → assemble → send → release`) allocates only
/// what the sink chooses to (QFJ allocates a `SessionID` here; writer-thread
/// allocation is accepted per FMP-5).
public final class MdFixWriter implements Runnable, FrameSlotWriter {

    private static final long PARK_NANOS = 100_000L;

    private final Logger log = LoggerFactory.getLogger(MdFixWriter.class);

    private final int writerIndex;
    private final SpscArrayQueue<FrameSlot> frameQueue;
    private final FrameSlotPool slotPool;
    private final MdFixPluginRegistry registry;
    private final MdFixMessageSink messageSink;
    private final Counter missedFramesCounter;
    private final PreEncodedRawIncrementalRefreshMessage incRefreshMsg;
    private final PreEncodedRawSnapshotMessage snapshotMsg;
    private final PreEncodedRawSecurityStatusMessage securityStatusMsg;
    private final PreEncodedRawTradingSessionStatusMessage tradingSessionStatusMsg;

    private volatile boolean running;
    private volatile @Nullable Thread worker;

    public MdFixWriter(
            final int writerIndexArg,
            final int queueCapacity,
            final FrameSlotPool slotPoolArg,
            final MdFixPluginRegistry registryArg,
            final MdFixMessageSink messageSinkArg,
            final Counter missedFramesCounterArg,
            final int bodyBufferCapacity) {
        if (writerIndexArg < 0) {
            throw new IllegalArgumentException("writerIndex must be non-negative");
        }
        this.writerIndex = writerIndexArg;
        this.frameQueue = new SpscArrayQueue<>(queueCapacity);
        this.slotPool = Objects.requireNonNull(slotPoolArg, "slotPool");
        this.registry = Objects.requireNonNull(registryArg, "registry");
        this.messageSink = Objects.requireNonNull(messageSinkArg, "messageSink");
        this.missedFramesCounter = Objects.requireNonNull(missedFramesCounterArg, "missedFramesCounter");
        this.incRefreshMsg = new PreEncodedRawIncrementalRefreshMessage(bodyBufferCapacity);
        this.snapshotMsg = new PreEncodedRawSnapshotMessage(bodyBufferCapacity);
        this.securityStatusMsg = new PreEncodedRawSecurityStatusMessage(bodyBufferCapacity);
        this.tradingSessionStatusMsg =
                new PreEncodedRawTradingSessionStatusMessage(bodyBufferCapacity);
    }

    /// Returns the writer's frame-slot pool. Producers (the matching dispatch
    /// thread) acquire from this pool before populating a slot for offer.
    ///
    /// @return the slot pool
    public FrameSlotPool slotPool() {
        return slotPool;
    }

    /// Offers a populated slot to this writer's SPSC queue. Returns `false` and
    /// increments `md.fix.plugin.missed-frames.total` on overflow.
    ///
    /// @param slot the populated slot
    /// @return `true` if accepted; `false` on overflow
    public boolean offer(final FrameSlot slot) {
        if (frameQueue.offer(slot)) {
            return true;
        }
        missedFramesCounter.increment();
        slotPool.release(slot);
        return false;
    }

    public int writerIndex() {
        return writerIndex;
    }

    public int queueSize() {
        return frameQueue.size();
    }

    /// Starts the drain loop on a new daemon thread named `md-fix-writer-N`.
    public void start() {
        if (running) {
            return;
        }
        running = true;
        final Thread t = new Thread(this, "md-fix-writer-" + writerIndex);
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
            final FrameSlot slot = frameQueue.poll();
            if (slot == null) {
                LockSupport.parkNanos(PARK_NANOS);
                continue;
            }
            try {
                processSlot(slot);
            } catch (RuntimeException ex) {
                log.warn("md-fix-writer-{}: failed processing slot", writerIndex, ex);
            } finally {
                slotPool.release(slot);
            }
        }
    }

    /// Drains every pending slot from the SPSC queue synchronously on the
    /// calling thread. Test-only — production drains via [#run()] on the
    /// daemon thread. Each drained slot is released back to its pool.
    ///
    /// @return the number of slots processed
    public int drainPending() {
        int n = 0;
        FrameSlot slot;
        while ((slot = frameQueue.poll()) != null) {
            try {
                processSlot(slot);
            } catch (RuntimeException ex) {
                log.warn("md-fix-writer-{}: failed processing slot", writerIndex, ex);
            } finally {
                slotPool.release(slot);
            }
            n++;
        }
        return n;
    }

    /// Processes a single slot. Visible for unit tests so the SUB-7 / state
    /// transition contract can be exercised on the caller's thread.
    ///
    /// @param slot the populated slot to drain
    public void processSlot(final FrameSlot slot) {
        final SubscriberSnapshot subscriber = slot.subscriber();
        final byte[] bodyBuf = slot.bodyBuf();
        if (subscriber == null || bodyBuf == null || slot.bodyLength() == 0) {
            return;
        }

        final byte[] mdReqIdBytes = subscriber.mdReqId();
        final Message message;
        switch (slot.msgType()) {
            case FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH:
                incRefreshMsg.buildBody(
                        mdReqIdBytes, 0, mdReqIdBytes.length,
                        bodyBuf, slot.bodyOffset(), slot.bodyLength(),
                        slot.spliceOffset());
                message = incRefreshMsg;
                break;
            case FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH:
                snapshotMsg.buildBody(
                        mdReqIdBytes, 0, mdReqIdBytes.length,
                        bodyBuf, slot.bodyOffset(), slot.bodyLength(),
                        slot.spliceOffset());
                message = snapshotMsg;
                break;
            case FrameSlot.MSG_TYPE_SECURITY_STATUS:
                securityStatusMsg.buildBody(
                        mdReqIdBytes, 0, mdReqIdBytes.length,
                        bodyBuf, slot.bodyOffset(), slot.bodyLength(),
                        slot.spliceOffset());
                message = securityStatusMsg;
                break;
            case FrameSlot.MSG_TYPE_TRADING_SESSION_STATUS:
                tradingSessionStatusMsg.buildBody(
                        mdReqIdBytes, 0, mdReqIdBytes.length,
                        bodyBuf, slot.bodyOffset(), slot.bodyLength(),
                        slot.spliceOffset());
                message = tradingSessionStatusMsg;
                break;
            default:
                log.warn("md-fix-writer-{}: unknown msgType 0x{} — dropping slot",
                        writerIndex, Integer.toHexString(slot.msgType() & 0xFF));
                return;
        }

        final MdFixFormatPlugin plugin = registry.pluginAtIndex(slot.pluginIndex());
        final SessionID sessionId = new SessionID(
                plugin.manifest().beginString(),
                subscriber.session().senderCompId(),
                subscriber.session().targetCompId());

        try {
            messageSink.send(message, sessionId);
        } catch (SessionNotFound ex) {
            log.warn("md-fix-writer-{}: session not found for {}", writerIndex, sessionId);
            // Decrement pending-frames even on send failure so the dispatcher's
            // coalesce gate doesn't get stuck thinking the writer is behind for
            // a now-dead session.
            subscriber.pendingFrames().decrementAndGet();
            return;
        }

        if (slot.initialSnapshot()) {
            subscriber.stateHolder().setState(SessionState.ACTIVE);
        }
        // Pre-overflow coalesce (substrate-refactor-design §5): decrement the
        // subscriber's in-flight counter so the dispatcher can resume DELTA
        // delivery when this subscriber catches up.
        subscriber.pendingFrames().decrementAndGet();
    }
}
