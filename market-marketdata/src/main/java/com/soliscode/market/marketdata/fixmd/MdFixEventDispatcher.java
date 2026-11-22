/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.agrona.collections.Int2ObjectHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.api.fixmd.spi.events.TradingSessionStatusEvent;

/// Two-stage fan-out dispatcher on the matching dispatch thread.
///
/// **Stage 1** (this class) — for each matching-layer event, encode the message
/// body **once per loaded plugin** into a dedicated per-plugin shared buffer,
/// then for each subscriber bound to that plugin acquire a [FrameSlot] from the
/// target writer's pool, **copy** the body bytes into the slot's owned buffer
/// (per `substrate-refactor-design.md §5.4` — the slot must not alias the
/// shared per-plugin buffer), populate splice metadata, and offer to the
/// per-writer SPSC frame queue. The encode-once optimization is materialised by
/// a per-plugin "encoded this event" boolean array reset at the start of each
/// dispatch call.
///
/// **Stage 2** lives in `MdFixWriter`: drain `FrameSlot`s, assemble the
/// per-subscriber body via `PreEncodedRawBody*Message` (splicing
/// `262=<mdReqId><SOH>` at the recorded offset), send via `MdFixMessageSink`,
/// transition subscriber state from `PENDING_SNAPSHOT` to `ACTIVE` after the
/// initial snapshot.
///
/// **Threading.** All dispatch methods MUST be invoked on the single matching
/// dispatch thread. The per-plugin body buffers and the encode-once tracking
/// arrays are thread-confined to that thread.
///
/// **Allocation.** Per-dispatch allocation cost is one
/// `subscriptionRegistry.snapshot()` volatile read plus zero heap objects on the
/// hot path. Slot-acquire is allocation-free (pre-pooled). Splice / fan-out is
/// allocation-free.
///
/// **PENDING_SNAPSHOT ordering** (design.md §4.4.2): incremental refresh
/// dispatch SKIPS subscribers whose state is `PENDING_SNAPSHOT`; snapshot
/// dispatch delivers to all subscribers and marks the slot
/// `initialSnapshot = true` for any subscriber currently in `PENDING_SNAPSHOT`
/// so the writer transitions it to `ACTIVE` after the send completes.
public final class MdFixEventDispatcher {

    /// T-0169 per-slot body capacity for the REPLAY ring — `35=X` incremental
    /// bodies are small; a body exceeding this is simply not retained.
    private static final int REPLAY_BODY_BYTES = 2048;
    /// T-0216 snapshot-body variants, see `snapVariantBuffer`.
    private static final int SNAPSHOT_VARIANTS = 4;
    private static final int VARIANT_BOOK = 1;
    private static final int VARIANT_TRADE = 2;

    private final Logger log = LoggerFactory.getLogger(MdFixEventDispatcher.class);

    private final MdFixPluginRegistry registry;
    private final MdFixSubscriptionRegistry subscriptionRegistry;
    private final FrameSlotWriterPool writerPool;
    private final Map<String, byte[]> bodyBufferByFormatId;
    private final byte[][] bodyBufferByIndex;
    private final int[] encodedLength;
    private final int[] encodedSplice;
    private final boolean[] encoded;

    // T-0216 snapshot bodies. A `35=W` differs per subscriber by what it asked for (book,
    // last trade), so one dispatch may need up to three bodies per plugin. Indexed
    // [variant][pluginIdx], variant = (book ? 1 : 0) | (trade entry ? 2 : 0); encoded lazily,
    // at most once per variant per plugin per dispatch.
    private final byte[][][] snapVariantBuffer;
    private final int[][] snapVariantLength;
    private final int[][] snapVariantSplice;
    private final boolean[][] snapVariantEncoded;
    private final SnapshotVariantView snapshotVariantView = new SnapshotVariantView();
    // Per-plugin buffer for a status message sent to one subscriber (after its first snapshot,
    // or with a resync), so a body already encoded for the dispatch's other subscribers is
    // left intact.
    private final byte[][] statusBodyBufferByIndex;
    private volatile @Nullable SnapshotEventSource snapshotEventSource;

    // T-0216 slow-consumer handling (set from the config thread, read on the MD dispatch thread).
    private volatile MarketDataProfile.SlowConsumerPolicy slowConsumerPolicy =
            MarketDataProfile.SlowConsumerPolicy.RESYNC_AFTER_DROP;
    private volatile @Nullable Consumer<SubscriberSnapshot> slowConsumerDisconnector;
    private final AtomicLong resyncSnapshots = new AtomicLong();
    private final AtomicLong slowConsumerDisconnects = new AtomicLong();

    /// T-0215 — where the dispatcher learns an instrument's current trading status when a new
    /// subscriber's first snapshot goes out. `null` until wired: no status follows a snapshot.
    private volatile @Nullable InitialStatusSource initialStatusSource;

    // T-0167 delivery-model gating (set from the config thread; read on the MD
    // dispatch thread). Default reproduces pre-T-0167 behaviour (no gating).
    private volatile MarketDataProfile.DeliveryModel deliveryModel =
            MarketDataProfile.DeliveryModel.EVENTUALLY_CONSISTENT;

    // T-0168 latency injection (set from the config thread; read on the MD
    // dispatch thread at offer time). 0 = no added latency (the default).
    private volatile long latencyNanos;

    // T-0169 REPLAY recovery. `replayCaptureEnabled` gates retention (set from
    // the config thread, read on the MD dispatch thread). The ring map and its
    // rings are touched only on the MD dispatch thread (capture + replay drain),
    // so they need no synchronization — the single-dispatch-thread invariant.
    private volatile boolean replayCaptureEnabled;
    private volatile int replayRingSlots = MarketDataProfile.DEFAULT_REPLAY_RING_SLOTS;
    private final Int2ObjectHashMap<MdIncrementalReplayRing> replayRingByInstrument =
            new Int2ObjectHashMap<>();

    /// Creates a dispatcher over the given plugin registry, subscription
    /// registry, and frame-slot writer pool.
    ///
    /// @param registryArg             the FIX format plugin registry
    /// @param subscriptionRegistryArg the per-session subscription registry
    /// @param writerPoolArg           the pool of frame-slot writers
    public MdFixEventDispatcher(
            final MdFixPluginRegistry registryArg,
            final MdFixSubscriptionRegistry subscriptionRegistryArg,
            final FrameSlotWriterPool writerPoolArg) {
        this.registry = Objects.requireNonNull(registryArg, "registry");
        this.subscriptionRegistry = Objects.requireNonNull(subscriptionRegistryArg, "subscriptionRegistry");
        this.writerPool = Objects.requireNonNull(writerPoolArg, "writerPool");

        final Collection<PluginManifest> manifests = registryArg.loadedManifests();
        final int n = manifests.size();
        this.bodyBufferByFormatId = new HashMap<>(n);
        this.bodyBufferByIndex = new byte[n][];
        this.statusBodyBufferByIndex = new byte[n][];
        this.snapVariantBuffer = new byte[SNAPSHOT_VARIANTS][n][];
        for (final PluginManifest mf : manifests) {
            final int size = mf.maxBodyBytes() > 0 ? mf.maxBodyBytes() : defaultBodySizeBytes();
            final byte[] buf = new byte[size];
            this.bodyBufferByFormatId.put(mf.formatId(), buf);
            final int idx = registryArg.pluginIndex(mf.formatId());
            this.bodyBufferByIndex[idx] = buf;
            this.statusBodyBufferByIndex[idx] = new byte[size];
            for (int v = 1; v < SNAPSHOT_VARIANTS; v++) {
                this.snapVariantBuffer[v][idx] = new byte[size];
            }
        }
        this.encodedLength = new int[n];
        this.encodedSplice = new int[n];
        this.encoded = new boolean[n];
        this.snapVariantLength = new int[SNAPSHOT_VARIANTS][n];
        this.snapVariantSplice = new int[SNAPSHOT_VARIANTS][n];
        this.snapVariantEncoded = new boolean[SNAPSHOT_VARIANTS][n];
        log.info("MdFixEventDispatcher initialised with {} plugin body buffers", n);
    }

    /// Wires the [SnapshotEventSource]: the current book of an instrument, read when the
    /// dispatcher has to produce a `35=W` that the triggering event does not carry (T-0216): for
    /// a full-refresh subscriber on a book delta, for a resync after a dropped frame, and for a
    /// trades-only subscriber on a trade. Optional; when unset those snapshots are not sent.
    ///
    /// Idempotent — call once at boot.
    ///
    /// @param sourceArg the snapshot-event source
    public void setSnapshotEventSource(final SnapshotEventSource sourceArg) {
        this.snapshotEventSource = sourceArg;
    }

    /// T-0215 — Supplies an instrument's current trading status for a subscriber that has just
    /// joined. FIX 4.4 has no place for the status in a snapshot, so the dispatcher sends a
    /// `SecurityStatus (35=f)` straight after the subscriber's first `35=W` whenever the
    /// instrument is not in normal continuous trading. Without it, a subscriber joining a halted
    /// instrument would learn of the halt only at the next status change.
    public interface InitialStatusSource {

        /// Returns the status to send after a new subscriber's first snapshot, or `null` when
        /// the instrument is in normal continuous trading (or its state is not known).
        ///
        /// @param instrumentId the instrument
        /// @return the status event, or `null` for none; valid until the next call
        @Nullable SecurityStatusEvent statusAfterInitialSnapshot(int instrumentId);

        /// Returns the instrument's current status whatever it is, continuous trading included,
        /// or `null` when its state is not known. Sent to a subscriber that lost a status
        /// message (T-0216), which may have been the one announcing the return to trading.
        ///
        /// @param instrumentId the instrument
        /// @return the status event, or `null` if unknown; valid until the next call
        default @Nullable SecurityStatusEvent currentStatus(final int instrumentId) {
            return statusAfterInitialSnapshot(instrumentId);
        }
    }

    /// Wires the [InitialStatusSource] (T-0215). Optional; call once at boot.
    ///
    /// @param sourceArg the status source
    public void setInitialStatusSource(final InitialStatusSource sourceArg) {
        this.initialStatusSource = sourceArg;
    }

    /// T-0216: sets what happens to a subscriber for which a frame had to be dropped.
    ///
    /// @param policy the venue's slow-consumer policy
    public void setSlowConsumerPolicy(final MarketDataProfile.SlowConsumerPolicy policy) {
        this.slowConsumerPolicy = Objects.requireNonNull(policy, "slowConsumerPolicy");
    }

    /// T-0216: wires the action that disconnects a subscriber's session, used under
    /// [MarketDataProfile.SlowConsumerPolicy#DISCONNECT]. Invoked on the MD dispatch thread;
    /// the implementation must hand the disconnect to the thread that owns the session.
    ///
    /// @param disconnector the disconnect action
    public void setSlowConsumerDisconnector(final Consumer<SubscriberSnapshot> disconnector) {
        this.slowConsumerDisconnector = disconnector;
    }

    /// Number of resync snapshots sent after a dropped frame (T-0216).
    ///
    /// @return the count since start
    public long resyncSnapshotCount() {
        return resyncSnapshots.get();
    }

    /// Number of sessions disconnected as slow consumers (T-0216).
    ///
    /// @return the count since start
    public long slowConsumerDisconnectCount() {
        return slowConsumerDisconnects.get();
    }

    /// T-0167: sets the venue delivery model that gates which message types each
    /// event-driven dispatch emits:
    /// - PERIODIC_FULL → no event-driven fan-out of book changes at all (the timer delivers).
    /// - SNAPSHOT_ONLY → every subscriber is a full-refresh subscriber (the bridge subscribes
    ///   it so), so a book change reaches it as a `35=W`.
    /// - INCREMENTAL_ONLY → suppress post-initial `35=W` fan-out.
    ///
    /// Conflation is per subscriber (T-0259): a conflated subscriber is skipped by the
    /// event-driven fan-out and served by [#flushConflated].
    /// The initial-snapshot drain and security-status/system events are not
    /// gated. Volatile writes; read on the MD dispatch thread.
    ///
    /// @param model              the venue delivery model
    public void setDeliveryModel(final MarketDataProfile.DeliveryModel model) {
        this.deliveryModel = Objects.requireNonNull(model, "deliveryModel");
    }

    /// T-0168: sets the artificial per-venue delivery latency applied to every
    /// outbound MD frame. When `> 0`, each offered [FrameSlot] is stamped with a
    /// not-before deadline of `System.nanoTime() + latencyNanos`; the writer's
    /// drain loop holds the head of its SPSC queue until that deadline, so a
    /// uniform per-venue latency delays delivery while preserving FIFO order.
    /// `0` (the default) reproduces the pre-T-0168 zero-latency behaviour.
    /// Volatile write; read on the MD dispatch thread at offer time.
    ///
    /// @param latencyNanosArg the added delivery latency in nanoseconds
    ///                        (negative values are clamped to `0`)
    public void setLatencyNanos(final long latencyNanosArg) {
        this.latencyNanos = Math.max(0L, latencyNanosArg);
    }

    /// T-0169: enables/disables REPLAY-recovery capture and sets the per-instrument
    /// ring size. When enabled, every dispatched `35=X` incremental body is
    /// retained (keyed by `RptSeq`) so a later replay request can re-stream a
    /// missed range; when disabled (the default for non-REPLAY venues) capture is
    /// a no-op and no rings are allocated. Volatile write; read on the MD dispatch
    /// thread. Changing the slot count only affects rings created afterwards.
    ///
    /// @param enabled  `true` to retain incrementals for replay
    /// @param ringSlots per-instrument ring size in `RptSeq` slots; values
    ///                  &lt;= 0 use [MarketDataProfile#DEFAULT_REPLAY_RING_SLOTS]
    public void setReplayRecovery(final boolean enabled, final int ringSlots) {
        this.replayRingSlots = ringSlots > 0 ? ringSlots : MarketDataProfile.DEFAULT_REPLAY_RING_SLOTS;
        this.replayCaptureEnabled = enabled;
    }

    /// Fans out one book change that the matching layer published as a delta (T-0216):
    ///
    /// - an **incremental** subscriber receives it as a `35=X`,
    /// - a **full-refresh** subscriber receives the book after the change as a `35=W`, and
    ///   never a book `35=X`.
    ///
    /// Subscribers in `PENDING_SNAPSHOT` and subscribers that did not ask for the book are
    /// skipped. A subscriber with a dropped frame is handled by the slow-consumer policy first
    /// (under the default it gets a resync `35=W` in place of this `35=X`).
    ///
    /// @param instrumentId the affected instrument
    /// @param event        the SPI event passed to the plugin's encoder
    public void dispatchIncrementalRefresh(final int instrumentId, final IncrementalRefreshEvent event) {
        // T-0167: a PERIODIC_FULL venue publishes on its timer only; conflation defers every
        // change to the coalesced periodic flush.
        if (deliveryModel == MarketDataProfile.DeliveryModel.PERIODIC_FULL) {
            return;
        }
        final SubscriberSnapshot[] subs = subscriptionRegistry.subscribersFor(instrumentId);
        if (subs.length == 0) {
            return;
        }
        resetEncoded();
        final SnapshotEventSource source = snapshotEventSource;
        @Nullable SnapshotEvent book = null;
        boolean bookResolved = false;
        for (final SubscriberSnapshot sub : subs) {
            // T-0259: a conflated subscriber gets the latest book at its interval
            // ([#flushConflated]), not each change.
            if (!bookChangeTarget(sub)) {
                continue;
            }
            if (sub.hasDroppedFrames() && handleDroppedFrames(sub, instrumentId, null)) {
                continue;
            }
            if (sub.incremental()) {
                offerIncremental(sub, instrumentId, event);
                continue;
            }
            // Full refresh: the book as it stands after this change.
            if (!bookResolved) {
                book = source != null ? source.snapshotFor(instrumentId) : null;
                bookResolved = true;
            }
            if (book != null && book.rptSeq() > sub.lastSnapshotSeq().get()) {
                offerSnapshot(sub, book, false);
            }
        }
    }

    /// Whether the event-driven fan-out of a book change serves `sub`: an active subscriber that
    /// asked for the book and is not conflated.
    private static boolean bookChangeTarget(final SubscriberSnapshot sub) {
        return sub.stateHolder().state() != SessionState.PENDING_SNAPSHOT && sub.wantsBook() && !sub.conflated();
    }

    /// Offers a book delta to one incremental subscriber as a `35=X`, encoding the body for its
    /// plugin if this dispatch has not yet done so.
    private void offerIncremental(final SubscriberSnapshot sub, final int instrumentId,
                                  final IncrementalRefreshEvent event) {
        final int pluginIdx = sub.pluginIndex();
        if (!encoded[pluginIdx]) {
            if (!encodeIncrementalBody(pluginIdx, event)) {
                return;
            }
            // T-0169: retain the freshly-encoded body for REPLAY recovery
            // (once per plugin per dispatch — guarded by the encode-once
            // flag above). Captured before offer so a frame dropped on
            // overflow is still replayable.
            captureForReplay(instrumentId, pluginIdx, event.rptSeq());
        }
        offerSlot(sub, pluginIdx, false, FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH, event.rptSeq());
    }

    /// Fans out a full-book event as a `MarketDataSnapshotFullRefresh` (`35=W`). The matching
    /// layer publishes one when it does not publish a delta: delta emission is off, the change
    /// touched more levels than a delta may carry, or the book was reset (halt, end of day).
    /// Delivers to every subscriber of the instrument that asked for the book, incremental
    /// ones included: for them it is the new baseline. Subscribers currently in
    /// `PENDING_SNAPSHOT` receive their initial snapshot and are flagged so the
    /// writer transitions them to `ACTIVE` after the send completes.
    ///
    /// @param instrumentId the affected instrument
    /// @param event        the SPI event passed to the plugin's encoder
    public void dispatchSnapshotFullRefresh(final int instrumentId, final SnapshotEvent event) {
        // T-0167: INCREMENTAL_ONLY venues deliver no post-initial snapshot
        // fan-out (only the initial 35=W then 35=X deltas); conflation defers
        // snapshots to the periodic coalesced flush. The initial-snapshot drain
        // (dispatchInitialSnapshotFor) is a separate path and is never gated.
        if (deliveryModel == MarketDataProfile.DeliveryModel.INCREMENTAL_ONLY) {
            return;
        }
        final SubscriberSnapshot[] subs = subscriptionRegistry.subscribersFor(instrumentId);
        if (subs.length == 0) {
            return;
        }
        resetEncoded();
        for (final SubscriberSnapshot sub : subs) {
            // T-0259: a conflated subscriber gets the latest book at its interval; its first
            // snapshot comes from the initial-snapshot drain.
            if (!sub.wantsBook() || sub.conflated()) {
                continue;
            }
            final boolean isInitial = sub.stateHolder().state() == SessionState.PENDING_SNAPSHOT;
            if (sub.hasDroppedFrames()) {
                // This snapshot is itself the resync (T-0216).
                handleDroppedFrames(sub, instrumentId, event);
                continue;
            }
            // T-0140 keep-highest-seq guard: never deliver a snapshot the
            // subscriber has already seen at an equal-or-higher RptSeq. A real
            // book change advances the depth-cache sequence, so legitimate
            // fan-outs always pass; this only drops a redundant same-seq 35=W
            // (e.g. a stale initial racing a fresher fan-out — Race B).
            if (event.rptSeq() <= sub.lastSnapshotSeq().get()) {
                continue;
            }
            offerSnapshot(sub, event, isInitial);
            if (isInitial) {
                offerStatus(sub, instrumentId, false);
            }
        }
    }

    /// Delivers a snapshot to a single subscriber — used by the subscribe-time
    /// initial-snapshot path (design.md §4.4.2 synthetic `InitialSnapshotRequest`
    /// drain). Encodes the body once for the subscriber's plugin, then offers a
    /// frame slot flagged `initialSnapshot=true` so the writer transitions the
    /// subscriber from `PENDING_SNAPSHOT` to `ACTIVE` after the send.
    ///
    /// Unlike [#dispatchSnapshotFullRefresh] this targets exactly one subscriber
    /// and does not iterate the registry, so it is safe to invoke during a
    /// subscribe drain when other active subscribers exist on the instrument
    /// (they would otherwise receive a redundant snapshot).
    ///
    /// **Threading**: matching dispatch thread only (same single-thread
    /// invariant as the fan-out methods).
    ///
    /// @param sub   the subscriber whose initial snapshot to deliver
    /// @param event the SPI event passed to the plugin's encoder
    public void dispatchInitialSnapshotFor(final SubscriberSnapshot sub, final SnapshotEvent event) {
        // T-0140 keep-highest-seq guard (Race B): if an event-driven fan-out
        // already delivered a fresher snapshot to this subscriber (and, for a
        // PENDING subscriber, already flagged it initial → transitioned it to
        // ACTIVE), drop this now-stale initial rather than let it supersede the
        // fresher view the client already holds.
        if (event.rptSeq() <= sub.lastSnapshotSeq().get()) {
            return;
        }
        // Not part of a fan-out: nothing encoded earlier is this snapshot.
        resetEncoded();
        offerSnapshot(sub, event, true);
        offerStatus(sub, event.instrumentId(), false);
    }

    /// Queues a `SecurityStatus (35=f)` for one subscriber: behind its first snapshot when the
    /// instrument is not in normal continuous trading (T-0215), or, with `whateverItIs`, the
    /// current status in any state for a subscriber that lost a status message (T-0216).
    private void offerStatus(final SubscriberSnapshot sub, final int instrumentId, final boolean whateverItIs) {
        final InitialStatusSource source = initialStatusSource;
        if (source == null) {
            return;
        }
        final SecurityStatusEvent status = whateverItIs
                ? source.currentStatus(instrumentId)
                : source.statusAfterInitialSnapshot(instrumentId);
        if (status == null) {
            return;
        }
        final int pluginIdx = sub.pluginIndex();
        final MdFixFormatPlugin plugin = registry.pluginAtIndex(pluginIdx);
        final byte[] buf = statusBodyBufferByIndex[pluginIdx];
        final int len = plugin.encodeSecurityStatusBody(status, buf, 0);
        if (len <= 0) {
            return;
        }
        offerBody(sub, pluginIdx, buf, len, plugin.lastMdReqIdSpliceOffset(), false,
                FrameSlot.MSG_TYPE_SECURITY_STATUS, status.rptSeq());
    }

    /// T-0216 — applies the venue's slow-consumer policy to a subscriber for which a frame was
    /// dropped. Returns `true` when the subscriber needs nothing more from the current event
    /// (it was resynchronised or disconnected), `false` when delivery continues as normal.
    ///
    /// @param current the snapshot being dispatched right now, to use as the resync, or `null`
    ///                to read the current book from the [SnapshotEventSource]
    private boolean handleDroppedFrames(final SubscriberSnapshot sub, final int instrumentId,
                                        final @Nullable SnapshotEvent current) {
        switch (slowConsumerPolicy) {
            case CLIENT_RECOVERS -> {
                sub.clearDroppedFrames();
                return false;
            }
            case DISCONNECT -> {
                sub.clearDroppedFrames();
                final Consumer<SubscriberSnapshot> disconnector = slowConsumerDisconnector;
                if (disconnector != null) {
                    slowConsumerDisconnects.incrementAndGet();
                    disconnector.accept(sub);
                }
                return true;
            }
            default -> {
                // RESYNC_AFTER_DROP
            }
        }
        SnapshotEvent book = current;
        if (book == null) {
            final SnapshotEventSource source = snapshotEventSource;
            book = source != null ? source.snapshotFor(instrumentId) : null;
        }
        if (book == null) {
            // Nothing to resynchronise from; try again on the next pass.
            return false;
        }
        final boolean statusLost = sub.statusFrameDropped();
        final boolean isInitial = sub.stateHolder().state() == SessionState.PENDING_SNAPSHOT;
        // Clear first: a drop recorded from here on (by this offer, or by a writer thread) must
        // survive.
        sub.clearDroppedFrames();
        if (!offerSnapshot(sub, book, isInitial)) {
            if (statusLost) {
                sub.recordDroppedFrame(FrameSlot.MSG_TYPE_SECURITY_STATUS);
            }
            return true;
        }
        resyncSnapshots.incrementAndGet();
        if (isInitial) {
            offerStatus(sub, instrumentId, false);
        } else if (statusLost) {
            offerStatus(sub, instrumentId, true);
        }
        return true;
    }

    /// T-0216 — acts on every subscriber with a dropped frame, so that one whose instrument
    /// has gone quiet is still resynchronised (or disconnected). Cheap when nothing was
    /// dropped. MD dispatch thread only.
    ///
    /// @return the number of subscribers acted on
    public int serviceDroppedFrames() {
        final Int2ObjectHashMap<SubscriberSnapshot[]> snap = subscriptionRegistry.snapshot();
        if (snap.isEmpty()) {
            return 0;
        }
        int handled = 0;
        for (final int instrumentId : snap.keySet()) {
            final SubscriberSnapshot[] subs = snap.get(instrumentId);
            if (subs == null) {
                continue;
            }
            boolean reset = false;
            for (final SubscriberSnapshot sub : subs) {
                if (!sub.hasDroppedFrames()) {
                    continue;
                }
                if (!reset) {
                    resetEncoded();
                    reset = true;
                }
                if (handleDroppedFrames(sub, instrumentId, null)) {
                    handled++;
                }
            }
        }
        return handled;
    }

    /// T-0169 — REPLAY recovery: streams the retained `35=X` incrementals for the
    /// `[fromSeq, toSeq]` range to a single subscriber, in `RptSeq` order. If any
    /// sequence in the range is not retained (never captured, aged out of the
    /// ring, or encoded by a different plugin than this subscriber's dialect), the
    /// whole range falls back to a fresh `35=W` snapshot (RESUBSCRIBE semantics) —
    /// the contiguous-or-snapshot rule keeps the subscriber gap-free.
    ///
    /// **Threading**: MD dispatch thread only (same invariant as the fan-out
    /// methods); invoked from the bridge's pending-replay drain.
    ///
    /// @param sub            the subscriber requesting recovery
    /// @param instrumentId   the instrument
    /// @param fromSeq        first `RptSeq` of the requested range (inclusive)
    /// @param toSeq          last `RptSeq` of the requested range (inclusive)
    /// @param fallbackSource seq-lock-consistent snapshot source for the aged-out fallback
    /// @return the number of incrementals replayed, or `-1` if the range fell back
    ///         to a snapshot
    public int replayRange(final SubscriberSnapshot sub, final int instrumentId,
                           final long fromSeq, final long toSeq,
                           final SnapshotEventSource fallbackSource) {
        final MdIncrementalReplayRing ring = replayRingByInstrument.get(instrumentId);
        final int pluginIdx = sub.pluginIndex();
        boolean contiguous = ring != null
                && fromSeq >= 1L && toSeq >= fromSeq
                && (toSeq - fromSeq + 1L) <= ring.slotCount();
        if (contiguous) {
            for (long s = fromSeq; s <= toSeq; s++) {
                final int idx = ring.indexFor(s);
                if (idx < 0 || ring.pluginAt(idx) != pluginIdx) {
                    contiguous = false;
                    break;
                }
            }
        }
        if (!contiguous) {
            // Aged-out / never-captured / dialect-mismatch → fresh snapshot.
            final SnapshotEvent ev = fallbackSource.snapshotFor(instrumentId);
            if (ev != null) {
                dispatchSnapshotTo(sub, ev);
            }
            return -1;
        }
        int replayed = 0;
        for (long s = fromSeq; s <= toSeq; s++) {
            final int idx = ring.indexFor(s);
            if (offerReplaySlot(sub, ring.pluginAt(idx), ring.bodyAt(idx),
                    ring.lengthAt(idx), ring.spliceAt(idx), s)) {
                replayed++;
            }
        }
        return replayed;
    }

    /// Captures a freshly-encoded incremental body into the per-instrument REPLAY
    /// ring (lazily created). No-op unless REPLAY capture is enabled. MD dispatch
    /// thread only.
    private void captureForReplay(final int instrumentId, final int pluginIdx, final long rptSeq) {
        if (!replayCaptureEnabled) {
            return;
        }
        MdIncrementalReplayRing ring = replayRingByInstrument.get(instrumentId);
        if (ring == null) {
            ring = new MdIncrementalReplayRing(replayRingSlots, REPLAY_BODY_BYTES);
            replayRingByInstrument.put(instrumentId, ring);
        }
        ring.append(rptSeq, pluginIdx, bodyBufferByIndex[pluginIdx], 0,
                encodedLength[pluginIdx], encodedSplice[pluginIdx]);
    }

    /// Offers a single retained `35=X` body (from the replay ring) to one
    /// subscriber, splicing that subscriber's `MDReqID` at send time. Does not
    /// touch `lastSnapshotSeq` (it is an incremental, not a snapshot).
    private boolean offerReplaySlot(final SubscriberSnapshot sub, final int pluginIdx,
                                    final byte[] body, final int length, final int spliceOffset,
                                    final long rptSeq) {
        final FrameSlotWriter writer = writerPool.writerFor(sub.session());
        final FrameSlot slot = writer.slotPool().acquire();
        if (slot == null) {
            return false;
        }
        slot.populate(sub, body, 0, length, /*initialSnapshotArg=*/ false, pluginIdx,
                spliceOffset, FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH, rptSeq);
        stampLatency(slot);
        if (writer.offer(slot)) {
            sub.pendingFrames().incrementAndGet();
            return true;
        }
        return false;
    }

    /// T-0177 — offers a pre-encoded FIX 5.0 SP2 `ApplicationMessageReport (35=BY)`
    /// body to one subscriber, on the MD dispatch thread, immediately after its
    /// REPLAY `35=X` re-stream. The body is plugin-emitted (the dialect-specific
    /// `Fix50Sp2StandardPlugin`); this dispatcher stays format-agnostic — it only
    /// frames the slot (the writer adds the FIXT.1.1 header) and offers it, so the
    /// `35=BY` is sent with the next sequence number, monotonically after the
    /// replayed `35=X` (single writer thread, FIFO).
    ///
    /// @param sub        the subscriber to report completion to
    /// @param body       the pre-encoded `35=BY` body (`35=BY<SOH>…`)
    /// @param bodyLength valid bytes in `body`
    public void emitApplicationMessageReport(final SubscriberSnapshot sub,
                                             final byte[] body, final int bodyLength) {
        final FrameSlotWriter writer = writerPool.writerFor(sub.session());
        final FrameSlot slot = writer.slotPool().acquire();
        if (slot == null) {
            return;
        }
        slot.populate(sub, body, 0, bodyLength, /*initialSnapshotArg=*/ false, sub.pluginIndex(),
                /*spliceOffsetArg=*/ -1, FrameSlot.MSG_TYPE_APPL_MSG_REPORT, /*rptSeqArg=*/ 0L);
        stampLatency(slot);
        if (writer.offer(slot)) {
            sub.pendingFrames().incrementAndGet();
        }
    }

    /// Delivers a single `35=W` snapshot to one (active) subscriber — the REPLAY
    /// aged-out fallback. Encodes the body for the subscriber's plugin and offers
    /// it via the standard slot path (which advances `lastSnapshotSeq`).
    private void dispatchSnapshotTo(final SubscriberSnapshot sub, final SnapshotEvent event) {
        resetEncoded();
        offerSnapshot(sub, event, false);
    }

    /// T-0035 sub-scope A: fans out a `SecurityStatus` (`35=f`) event to
    /// every active subscriber of the instrument. PENDING_SNAPSHOT
    /// subscribers are skipped — they are sent the instrument's current
    /// status straight after their initial snapshot (T-0215,
    /// [InitialStatusSource]), so this one would be a duplicate. The plugin encodes the
    /// body once per plugin per dispatch; the writer pool fans to
    /// per-session writers.
    ///
    /// @param instrumentId the affected instrument
    /// @param event        the SPI event passed to the plugin's encoder
    public void dispatchSecurityStatus(final int instrumentId, final SecurityStatusEvent event) {
        final SubscriberSnapshot[] subs = subscriptionRegistry.subscribersFor(instrumentId);
        if (subs.length == 0) {
            return;
        }
        resetEncoded();
        for (final SubscriberSnapshot sub : subs) {
            if (sub.stateHolder().state() == SessionState.PENDING_SNAPSHOT) {
                continue;
            }
            final int pluginIdx = sub.pluginIndex();
            if (!encoded[pluginIdx] && !encodeSecurityStatusBody(pluginIdx, event)) {
                continue;
            }
            offerSlot(sub, pluginIdx,
                    /*initialSnapshot=*/ false,
                    FrameSlot.MSG_TYPE_SECURITY_STATUS,
                    event.rptSeq());
        }
    }

    /// T-0117: fans out a venue-wide `TradingSessionStatus (35=h)` event
    /// to every logged-in FIX session — one message per unique session
    /// regardless of how many instruments the session subscribes to. The
    /// dedup happens at the registry via
    /// [MdFixSubscriptionRegistry#uniqueSessionSubscribers]. PENDING_SNAPSHOT
    /// subscribers are skipped — they'll receive the venue state through
    /// their initial snapshot once they transition to ACTIVE.
    ///
    /// @param event the SPI event passed to the plugin's encoder
    public void dispatchSystemEvent(final TradingSessionStatusEvent event) {
        final SubscriberSnapshot[] subs = subscriptionRegistry.uniqueSessionSubscribers();
        if (subs.length == 0) {
            return;
        }
        resetEncoded();
        for (final SubscriberSnapshot sub : subs) {
            if (sub.stateHolder().state() == SessionState.PENDING_SNAPSHOT) {
                continue;
            }
            final int pluginIdx = sub.pluginIndex();
            if (!encoded[pluginIdx] && !encodeTradingSessionStatusBody(pluginIdx, event)) {
                continue;
            }
            offerSlot(sub, pluginIdx,
                    /*initialSnapshot=*/ false,
                    FrameSlot.MSG_TYPE_TRADING_SESSION_STATUS,
                    /*rptSeq=*/ event.sendingTimeNanos());
        }
    }

    /// Fans out a trade (T-0216). A subscriber that receives trade prints gets a one-entry
    /// `MarketDataIncrementalRefresh` (`35=X`, `MDEntryType=2`). A full-refresh subscriber never
    /// receives a `35=X`: if it asked for trades it sees the last trade as an entry of its
    /// snapshots, which the book change that accompanies the trade sends; one that asked for
    /// trades **only** has no book change to wait for and is sent a snapshot here.
    ///
    /// @param instrumentId the affected instrument
    /// @param event        the SPI event passed to the plugin's encoder
    public void dispatchTradePrint(final int instrumentId, final TradePrintEvent event) {
        dispatchTradePrint(instrumentId, event, /*bookChangeFollows=*/ true);
    }

    /// Fans out a trade, as [#dispatchTradePrint(int, TradePrintEvent)], for a trade that may
    /// have no book change with it. An RFQ trade (T-0307) changes no book, so with
    /// `bookChangeFollows` false a full-refresh subscriber that asked for trades and the book is
    /// sent a snapshot here too, carrying the new last trade.
    ///
    /// @param instrumentId      the affected instrument
    /// @param event             the SPI event passed to the plugin's encoder
    /// @param bookChangeFollows `true` for an order-book trade, whose book change sends the
    ///                          snapshots; `false` for an RFQ trade
    public void dispatchTradePrint(final int instrumentId, final TradePrintEvent event,
                                   final boolean bookChangeFollows) {
        final SubscriberSnapshot[] subs = subscriptionRegistry.subscribersFor(instrumentId);
        if (subs.length == 0) {
            return;
        }
        resetEncoded();
        @Nullable SnapshotEvent book = null;
        boolean bookResolved = false;
        for (final SubscriberSnapshot sub : subs) {
            if (sub.stateHolder().state() == SessionState.PENDING_SNAPSHOT) {
                continue;
            }
            final int pluginIdx = sub.pluginIndex();
            if (sub.wantsTradePrints()) {
                if (!encoded[pluginIdx] && !encodeTradeBody(pluginIdx, event)) {
                    continue;
                }
                offerSlot(sub, pluginIdx, false, FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH, event.rptSeq());
            } else if (sub.wantsTradeInSnapshot() && (!sub.wantsBook() || !bookChangeFollows)) {
                if (!bookResolved) {
                    final SnapshotEventSource source = snapshotEventSource;
                    book = source != null ? source.snapshotFor(instrumentId) : null;
                    bookResolved = true;
                }
                if (book != null) {
                    offerSnapshot(sub, book, false);
                }
            }
        }
    }

    /// T-0140 — convergence refresh (eventually-consistent delivery mode).
    /// Re-emits a `35=W` to every **full-refresh** subscriber whose last
    /// delivered snapshot lags the current committed book sequence, so a
    /// subscriber that missed an event-driven fan-out (e.g. the post-rest
    /// snapshot dispatched before its subscription was visible — Race A)
    /// converges to the true book within one refresh cadence.
    ///
    /// **Safety for incremental subscribers**: incremental (`MDUpdateType=1`)
    /// subscribers are skipped entirely, so the sequence-exact `35=X` delta
    /// streams are never perturbed. `PENDING_SNAPSHOT` subscribers are also
    /// skipped — the initial-snapshot drain owns their first delivery.
    ///
    /// **Dedup**: the per-subscriber keep-highest-seq guard means a converged
    /// subscriber (whose `lastSnapshotSeq` already equals the committed seq) is
    /// a no-op; only genuinely-lagging subscribers receive a `35=W`. Because a
    /// real book change advances the sequence, this never double-sends a
    /// snapshot an active fan-out already delivered.
    ///
    /// **Threading**: matching/MD dispatch thread only (same single-thread
    /// invariant as the fan-out methods); invoked from the MD driver's
    /// post-drain hook.
    ///
    /// @param source the seq-lock-consistent current-book source
    /// @return the number of convergence snapshots offered this pass
    public int convergeStaleSnapshots(final SnapshotEventSource source) {
        return periodicSnapshotPass(source, /*onlyLaggards=*/ true);
    }

    /// T-0167 PERIODIC_FULL delivery model: re-emits a `35=W` to **every**
    /// full-refresh subscriber each tick (not only laggards), reproducing a
    /// venue that periodically broadcasts the full book regardless of change.
    /// Same incremental/PENDING skipping and single-thread invariant as
    /// [#convergeStaleSnapshots].
    ///
    /// @param source the seq-lock-consistent current-book source
    /// @return the number of snapshots offered this pass
    public int broadcastFullSnapshots(final SnapshotEventSource source) {
        return periodicSnapshotPass(source, /*onlyLaggards=*/ false);
    }

    /// T-0259 — per-session conflation: sends each conflated subscriber whose interval has
    /// elapsed the latest book as a `35=W`, if the book has changed since the last one it was
    /// sent. A subscriber with a dropped frame is resynchronised by the same send. Conflated
    /// subscribers receive no book message between these; trade prints and status messages are
    /// not conflated.
    ///
    /// **Threading**: MD dispatch thread only.
    ///
    /// @param source the seq-lock-consistent current-book source
    /// @param nowNanos `System.nanoTime()` now
    /// @return the number of snapshots offered
    public int flushConflated(final SnapshotEventSource source, final long nowNanos) {
        final Int2ObjectHashMap<SubscriberSnapshot[]> snap = subscriptionRegistry.snapshot();
        if (snap.isEmpty()) {
            return 0;
        }
        int offered = 0;
        for (final int instrumentId : snap.keySet()) {
            final SubscriberSnapshot[] subs = snap.get(instrumentId);
            if (subs != null && subs.length > 0) {
                offered += flushConflated(source, nowNanos, instrumentId, subs);
            }
        }
        return offered;
    }

    /// [#flushConflated(SnapshotEventSource, long)] for one instrument's subscribers.
    private int flushConflated(final SnapshotEventSource source, final long nowNanos, final int instrumentId,
                               final SubscriberSnapshot[] subs) {
        int offered = 0;
        boolean reset = false;
        @Nullable SnapshotEvent event = null;
        boolean resolved = false;
        for (final SubscriberSnapshot sub : subs) {
            if (!conflatedFlushDue(sub, nowNanos)) {
                continue;
            }
            sub.nextConflatedFlushNanos(nowNanos + sub.conflationIntervalNanos());
            if (!resolved) {
                event = source.snapshotFor(instrumentId);
                resolved = true;
            }
            if (event == null) {
                break;
            }
            if (event.rptSeq() <= sub.lastSnapshotSeq().get() && !sub.hasDroppedFrames()) {
                continue;
            }
            if (!reset) {
                resetEncoded();
                reset = true;
            }
            sub.clearDroppedFrames();
            if (offerSnapshot(sub, event, false)) {
                offered++;
            }
        }
        return offered;
    }

    /// Whether `sub` is an active conflated book subscriber whose interval has elapsed.
    private static boolean conflatedFlushDue(final SubscriberSnapshot sub, final long nowNanos) {
        return sub.conflated() && sub.wantsBook()
                && sub.stateHolder().state() != SessionState.PENDING_SNAPSHOT
                && nowNanos - sub.nextConflatedFlushNanos() >= 0L;
    }

    private int periodicSnapshotPass(final SnapshotEventSource source, final boolean onlyLaggards) {
        final Int2ObjectHashMap<SubscriberSnapshot[]> snap = subscriptionRegistry.snapshot();
        if (snap.isEmpty()) {
            return 0;
        }
        int offered = 0;
        for (final int instrumentId : snap.keySet()) {
            final SubscriberSnapshot[] subs = snap.get(instrumentId);
            if (subs != null && subs.length > 0) {
                offered += periodicSnapshotPass(source, onlyLaggards, instrumentId, subs);
            }
        }
        return offered;
    }

    /// [#periodicSnapshotPass(SnapshotEventSource, boolean)] for one instrument's subscribers.
    private int periodicSnapshotPass(final SnapshotEventSource source, final boolean onlyLaggards,
                                     final int instrumentId, final SubscriberSnapshot[] subs) {
        resetEncoded();
        int offered = 0;
        @Nullable SnapshotEvent event = null;
        boolean resolved = false;
        for (final SubscriberSnapshot sub : subs) {
            // T-0259: a conflated subscriber is sent the book at its own interval only.
            if (!periodicSnapshotTarget(sub, onlyLaggards)) {
                continue;
            }
            if (!resolved) {
                event = source.snapshotFor(instrumentId);
                resolved = true;
            }
            if (event == null) {
                break;
            }
            // Laggard pass (convergence): skip a subscriber already at the
            // committed seq. Full-broadcast pass (PERIODIC_FULL): always send.
            if (onlyLaggards && event.rptSeq() <= sub.lastSnapshotSeq().get()) {
                continue;
            }
            if (offerSnapshot(sub, event, false)) {
                offered++;
            }
        }
        return offered;
    }

    /// Whether a periodic snapshot pass serves `sub`: an active, non-conflated full-refresh
    /// subscriber (one that asked for the book, on the laggard pass).
    private static boolean periodicSnapshotTarget(final SubscriberSnapshot sub, final boolean onlyLaggards) {
        return !sub.incremental() && !sub.conflated()
                && sub.stateHolder().state() != SessionState.PENDING_SNAPSHOT
                && (!onlyLaggards || sub.wantsBook());
    }

    /// Returns the per-plugin body-encode buffer. Single-writer (matching dispatch
    /// thread).
    ///
    /// @param formatId the plugin's `formatId`
    /// @return the pre-allocated buffer
    public byte[] bodyBuffer(final String formatId) {
        final byte[] buf = bodyBufferByFormatId.get(formatId);
        if (buf == null) {
            throw new IllegalArgumentException("No body buffer for formatId='" + formatId + "'");
        }
        return buf;
    }

    /// Returns the registry the dispatcher dispatches into. Test-only convenience.
    ///
    /// @return the FIX format plugin registry backing this dispatcher
    public MdFixPluginRegistry registry() {
        return registry;
    }

    private void resetEncoded() {
        for (int i = 0; i < encoded.length; i++) {
            encoded[i] = false;
            for (int v = 1; v < SNAPSHOT_VARIANTS; v++) {
                snapVariantEncoded[v][i] = false;
            }
        }
    }

    /// Offers `event` to one subscriber as a `35=W` holding what that subscriber asked for
    /// (book levels, last trade). The body is encoded once per variant per plugin per dispatch.
    ///
    /// @return `true` if the frame was queued
    private boolean offerSnapshot(final SubscriberSnapshot sub, final SnapshotEvent event, final boolean initial) {
        final int pluginIdx = sub.pluginIndex();
        final int variant = (sub.wantsBook() ? VARIANT_BOOK : 0)
                | (sub.wantsTradeInSnapshot() ? VARIANT_TRADE : 0);
        if (variant == 0) {
            // Trade prints only: nothing of this subscriber's belongs in a snapshot, but its
            // first one still has to go out (empty) to open the stream.
            return offerSnapshotVariant(sub, pluginIdx, VARIANT_TRADE, event, initial);
        }
        return offerSnapshotVariant(sub, pluginIdx, variant, event, initial);
    }

    private boolean offerSnapshotVariant(final SubscriberSnapshot sub, final int pluginIdx, final int variant,
                                         final SnapshotEvent event, final boolean initial) {
        final byte[] buf = snapVariantBuffer[variant][pluginIdx];
        if (!snapVariantEncoded[variant][pluginIdx]) {
            final MdFixFormatPlugin plugin = registry.pluginAtIndex(pluginIdx);
            snapshotVariantView.wrap(event, (variant & VARIANT_BOOK) != 0, (variant & VARIANT_TRADE) != 0);
            final int len = plugin.encodeSnapshotFullRefreshBody(snapshotVariantView, buf, 0);
            if (len <= 0) {
                return false;
            }
            snapVariantLength[variant][pluginIdx] = len;
            snapVariantSplice[variant][pluginIdx] = plugin.lastMdReqIdSpliceOffset();
            snapVariantEncoded[variant][pluginIdx] = true;
        }
        return offerBody(sub, pluginIdx, buf, snapVariantLength[variant][pluginIdx],
                snapVariantSplice[variant][pluginIdx], initial,
                FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH, event.rptSeq());
    }

    private boolean encodeIncrementalBody(final int pluginIdx, final IncrementalRefreshEvent event) {
        final MdFixFormatPlugin plugin = registry.pluginAtIndex(pluginIdx);
        final byte[] buf = bodyBufferByIndex[pluginIdx];
        final int len = plugin.encodeIncrementalRefreshBody(event, buf, 0);
        if (len <= 0) {
            return false;
        }
        encodedLength[pluginIdx] = len;
        encodedSplice[pluginIdx] = plugin.lastMdReqIdSpliceOffset();
        encoded[pluginIdx] = true;
        return true;
    }

    private boolean encodeTradeBody(final int pluginIdx, final TradePrintEvent event) {
        final MdFixFormatPlugin plugin = registry.pluginAtIndex(pluginIdx);
        final byte[] buf = bodyBufferByIndex[pluginIdx];
        final int len = plugin.encodeTradePrintBody(event, buf, 0);
        if (len <= 0) {
            return false;
        }
        encodedLength[pluginIdx] = len;
        encodedSplice[pluginIdx] = plugin.lastMdReqIdSpliceOffset();
        encoded[pluginIdx] = true;
        return true;
    }

    private boolean encodeSecurityStatusBody(final int pluginIdx, final SecurityStatusEvent event) {
        final MdFixFormatPlugin plugin = registry.pluginAtIndex(pluginIdx);
        final byte[] buf = bodyBufferByIndex[pluginIdx];
        final int len = plugin.encodeSecurityStatusBody(event, buf, 0);
        if (len <= 0) {
            return false;
        }
        encodedLength[pluginIdx] = len;
        encodedSplice[pluginIdx] = plugin.lastMdReqIdSpliceOffset();
        encoded[pluginIdx] = true;
        return true;
    }

    private boolean encodeTradingSessionStatusBody(
            final int pluginIdx, final TradingSessionStatusEvent event) {
        final MdFixFormatPlugin plugin = registry.pluginAtIndex(pluginIdx);
        final byte[] buf = bodyBufferByIndex[pluginIdx];
        final int len = plugin.encodeTradingSessionStatusBody(event, buf, 0);
        if (len <= 0) {
            return false;
        }
        encodedLength[pluginIdx] = len;
        encodedSplice[pluginIdx] = plugin.lastMdReqIdSpliceOffset();
        encoded[pluginIdx] = true;
        return true;
    }

    private void offerSlot(
            final SubscriberSnapshot sub,
            final int pluginIdx,
            final boolean initialSnapshot,
            final byte msgType,
            final long rptSeq) {
        offerBody(sub, pluginIdx, bodyBufferByIndex[pluginIdx], encodedLength[pluginIdx],
                encodedSplice[pluginIdx], initialSnapshot, msgType, rptSeq);
    }

    /// Queues one encoded body for one subscriber. When the frame cannot be queued (the
    /// writer's queue is full, or its slot pool is exhausted) the drop is recorded on the
    /// subscriber for the slow-consumer policy to act on (T-0216).
    ///
    /// @return `true` if the frame was queued
    private boolean offerBody(
            final SubscriberSnapshot sub,
            final int pluginIdx,
            final byte[] body,
            final int length,
            final int splice,
            final boolean initialSnapshot,
            final byte msgType,
            final long rptSeq) {
        final FrameSlotWriter writer = writerPool.writerFor(sub.session());
        final FrameSlot slot = writer.slotPool().acquire();
        if (slot == null) {
            sub.recordDroppedFrame(msgType);
            return false;
        }
        slot.populate(sub, body, 0, length, initialSnapshot, pluginIdx, splice, msgType, rptSeq);
        stampLatency(slot);
        if (!writer.offer(slot)) {
            // offer() released the slot back to the pool.
            sub.recordDroppedFrame(msgType);
            return false;
        }
        sub.pendingFrames().incrementAndGet();
        // T-0140: advance the per-subscriber highest-snapshot-seq on a
        // successful 35=W offer. Feeds the convergence refresher (detect
        // lag) and the keep-highest-seq ordering guard (reject a later,
        // staler snapshot). Single-writer (this dispatch thread); the
        // record-on-success placement avoids marking a dropped frame as sent.
        if (msgType == FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH) {
            final AtomicLong seq = sub.lastSnapshotSeq();
            if (rptSeq > seq.get()) {
                seq.set(rptSeq);
            }
        }
        return true;
    }

    /// A [SnapshotEvent] narrowed to what one kind of subscriber asked for: with or without
    /// the book's levels, with or without the last trade. Reused; valid until the next `wrap`.
    private static final class SnapshotVariantView implements SnapshotEvent {
        private @Nullable SnapshotEvent delegate;
        private boolean book;
        private boolean trade;

        void wrap(final SnapshotEvent delegateArg, final boolean bookArg, final boolean tradeArg) {
            this.delegate = delegateArg;
            this.book = bookArg;
            this.trade = tradeArg;
        }

        private SnapshotEvent event() {
            return Objects.requireNonNull(delegate, "view used before wrap");
        }

        @Override public int instrumentId() { return event().instrumentId(); }
        @Override public CharSequence symbol() { return event().symbol(); }
        @Override public InstrumentReference reference() { return event().reference(); }
        @Override public long rptSeq() { return event().rptSeq(); }
        @Override public BookChanged depth() { return event().depth(); }
        @Override public long sendingTimeNanos() { return event().sendingTimeNanos(); }
        @Override public OptionalInt haltStatus() { return event().haltStatus(); }
        @Override public @Nullable Object pluginLocalState() { return event().pluginLocalState(); }
        @Override public long lastTradeId() { return trade ? event().lastTradeId() : 0L; }
        @Override public long lastTradePrice() { return event().lastTradePrice(); }
        @Override public long lastTradeQuantity() { return event().lastTradeQuantity(); }
        @Override public int lastTradeMarkTag() { return trade ? event().lastTradeMarkTag() : 0; }
        @Override public CharSequence lastTradeMarkValue() {
            return trade ? event().lastTradeMarkValue() : "";
        }
        @Override public boolean includesBook() { return book && event().includesBook(); }
    }

    /// T-0168: stamps the slot's not-before deadline from the active venue
    /// latency. Read once into a local (the field is volatile) so the deadline
    /// is consistent for this offer. Left at the slot's reset default of `0`
    /// when no latency is configured — the writer then delivers with no hold.
    private void stampLatency(final FrameSlot slot) {
        final long latency = latencyNanos;
        if (latency > 0L) {
            slot.setNotBeforeNanos(System.nanoTime() + latency);
        }
    }

    private static int defaultBodySizeBytes() {
        return 8 * 1024;
    }
}
