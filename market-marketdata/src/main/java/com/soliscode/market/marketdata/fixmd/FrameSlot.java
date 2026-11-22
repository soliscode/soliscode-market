/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import org.jspecify.annotations.Nullable;

/// Hot-path mutable slot handed off from [MdFixEventDispatcher] (matching dispatch
/// thread) to an `MdFixWriter` via the per-writer `SpscArrayQueue<FrameSlot>`.
///
/// Allocation-free: instances are pooled per writer; each slot owns a single
/// pre-allocated `byte[]` body buffer. Per `substrate-refactor-design.md §5.4`
/// the slot stores a **copy** of the body bytes (`populate` invokes
/// `System.arraycopy` from the caller-supplied source into the owned buffer) —
/// **not** a reference to the dispatcher's per-plugin shared buffer. This is
/// the load-bearing safety property under back-pressure: the dispatcher may
/// reuse its per-plugin buffer for the next event while the writer is still
/// draining this slot.
///
/// **Splice metadata** ([#spliceOffset], [#msgType], [#rptSeq]) is recorded per
/// `substrate-refactor-design.md §5.1`. The writer reads [#msgType] to route
/// between `PreEncodedRawIncrementalRefreshMessage` (`'X'`) and
/// `PreEncodedRawSnapshotMessage` (`'W'`), and reads [#spliceOffset] to drive
/// `PreEncodedRawBodyAssembler.buildBody`. [#rptSeq] is informational
/// (telemetry / log correlation); it is not re-written into the body by the
/// writer.
public final class FrameSlot {

    /// MsgType byte for `MarketDataIncrementalRefresh` (`35=X`).
    public static final byte MSG_TYPE_INCREMENTAL_REFRESH = (byte) 'X';

    /// MsgType byte for `MarketDataSnapshotFullRefresh` (`35=W`).
    public static final byte MSG_TYPE_SNAPSHOT_FULL_REFRESH = (byte) 'W';

    /// MsgType byte for `SecurityStatus` (`35=f`). T-0035 sub-scope A:
    /// per-instrument trading-state change notification.
    public static final byte MSG_TYPE_SECURITY_STATUS = (byte) 'f';

    /// MsgType byte for `TradingSessionStatus` (`35=h`). T-0117:
    /// venue-wide system events (session start/end, market open/close,
    /// market-state change).
    public static final byte MSG_TYPE_TRADING_SESSION_STATUS = (byte) 'h';

    /// T-0177 — internal routing sentinel for the FIX 5.0 SP2
    /// `ApplicationMessageReport (35=BY)` emitted on REPLAY completion. The wire
    /// MsgType is the two-character `BY`, carried in the plugin-emitted body
    /// (`35=BY<SOH>…`); this single byte only routes the slot through the writer
    /// (no `MDReqID`, like `35=f`/`35=h`) and is mapped to Artio's two-char
    /// `messageType` at send time. The `'Y'` value is the second char and never
    /// collides with the single-char MD types above.
    public static final byte MSG_TYPE_APPL_MSG_REPORT = (byte) 'Y';

    private final byte[] bodyBuf;
    private @Nullable SubscriberSnapshot subscriber;
    private int bodyLength;
    private boolean initialSnapshot;
    private long subscriptionEpoch;
    private int pluginIndex;
    private int spliceOffset;
    private byte msgType;
    private long rptSeq;
    private long notBeforeNanos;

    /// Creates a slot with a pre-allocated body buffer.
    ///
    /// @param bodyBufferCapacity buffer size in bytes; sized to the largest
    ///                           expected FIX body (matches the plugin's
    ///                           `PluginManifest.maxBodyBytes()` default of 8 KB)
    public FrameSlot(final int bodyBufferCapacity) {
        if (bodyBufferCapacity <= 0) {
            throw new IllegalArgumentException(
                    "bodyBufferCapacity must be positive: " + bodyBufferCapacity);
        }
        this.bodyBuf = new byte[bodyBufferCapacity];
        reset();
    }

    /// Populates the slot for hand-off by **copying** the body bytes from
    /// `srcBuf[srcOffset..srcOffset+bodyLength]` into the slot's owned buffer.
    /// After this call, the caller is free to reuse `srcBuf` immediately — the
    /// slot holds an independent copy.
    ///
    /// @param subscriberArg     the bound subscription
    /// @param srcBuf            source body bytes (typically the dispatcher's
    ///                           per-plugin shared buffer)
    /// @param srcOffset         start offset within `srcBuf`
    /// @param bodyLengthArg     number of bytes to copy
    /// @param initialSnapshotArg `true` if this slot carries the initial snapshot
    ///                           (writer transitions subscription to `ACTIVE`
    ///                           after send)
    /// @param pluginIndexArg    index of the bound plugin in the registry
    /// @param spliceOffsetArg   body-relative splice offset for `262=<mdReqId>`,
    ///                           or `-1` for the no-splice path
    /// @param msgTypeArg        MsgType byte (`'X'` or `'W'`)
    /// @param rptSeqArg         `RptSeq` (tag 83) for telemetry / log correlation
    public void populate(
            final SubscriberSnapshot subscriberArg,
            final byte[] srcBuf,
            final int srcOffset,
            final int bodyLengthArg,
            final boolean initialSnapshotArg,
            final int pluginIndexArg,
            final int spliceOffsetArg,
            final byte msgTypeArg,
            final long rptSeqArg) {
        if (bodyLengthArg > bodyBuf.length) {
            throw new IllegalArgumentException(
                    "body length " + bodyLengthArg + " exceeds slot capacity " + bodyBuf.length);
        }
        System.arraycopy(srcBuf, srcOffset, bodyBuf, 0, bodyLengthArg);
        this.subscriber = subscriberArg;
        this.bodyLength = bodyLengthArg;
        this.initialSnapshot = initialSnapshotArg;
        this.subscriptionEpoch = subscriberArg.subscriptionEpoch();
        this.pluginIndex = pluginIndexArg;
        this.spliceOffset = spliceOffsetArg;
        this.msgType = msgTypeArg;
        this.rptSeq = rptSeqArg;
    }

    /// Clears the slot for return to the pool. The owned `bodyBuf` is retained
    /// (only `bodyLength` is reset, marking the slot as empty).
    public void reset() {
        this.subscriber = null;
        this.bodyLength = 0;
        this.initialSnapshot = false;
        this.subscriptionEpoch = 0L;
        this.pluginIndex = -1;
        this.spliceOffset = -1;
        this.msgType = 0;
        this.rptSeq = 0L;
        this.notBeforeNanos = 0L;
    }

    /// Returns the subscriber bound to this slot, or `null` if the slot is unbound.
    ///
    /// @return the bound subscriber snapshot, or `null`
    public @Nullable SubscriberSnapshot subscriber() { return subscriber; }

    /// Returns the slot's owned body buffer. Bytes `[0, bodyLength())` are valid.
    ///
    /// @return the slot's owned body buffer
    public byte[] bodyBuf() { return bodyBuf; }

    /// Always `0` — the slot copies body bytes to position 0 of its owned buffer.
    ///
    /// @return always `0`
    public int bodyOffset() { return 0; }

    /// Returns the number of valid body bytes in the buffer.
    ///
    /// @return the valid body length in bytes
    public int bodyLength() { return bodyLength; }

    /// Returns whether this frame carries an initial snapshot.
    ///
    /// @return `true` if this frame is an initial snapshot, `false` for an incremental
    public boolean initialSnapshot() { return initialSnapshot; }

    /// Returns the subscription epoch captured when the slot was populated.
    ///
    /// @return the subscription epoch
    public long subscriptionEpoch() { return subscriptionEpoch; }

    /// Returns the index of the MD format plugin that produced the body bytes.
    ///
    /// @return the plugin index
    public int pluginIndex() { return pluginIndex; }

    /// Body-relative offset where `262=<mdReqId><SOH>` is spliced by the writer,
    /// or `-1` for the no-splice path. Mirrors `plugin.lastMdReqIdSpliceOffset()`
    /// as captured by the dispatcher at encode time.
    ///
    /// @return the body-relative splice offset, or `-1` for no splice
    public int spliceOffset() { return spliceOffset; }

    /// MsgType byte (`'X'` or `'W'`). The writer routes to the matching
    /// `PreEncodedRawBody*Message` based on this value.
    ///
    /// @return the FIX MsgType byte for this frame
    public byte msgType() { return msgType; }

    /// `RptSeq` (FIX tag 83) for the event. Informational — used for telemetry
    /// and log correlation; not re-written into the body by the writer (the
    /// plugin already emitted it inline in the body bytes).
    ///
    /// @return the `RptSeq` value for this event
    public long rptSeq() { return rptSeq; }

    /// T-0168 — earliest `System.nanoTime()` at which the writer may deliver
    /// this frame. `0` means "no added latency" (the default; deliver as soon
    /// as drained). When a venue configures
    /// `market.market-data.profile.latency-millis > 0`, the dispatcher stamps
    /// this at offer time as `System.nanoTime() + latencyNanos`; the writer's
    /// drain loop performs a head-of-line hold until the head slot is due,
    /// preserving FIFO order under a uniform per-venue latency.
    ///
    /// @return the not-before deadline in `System.nanoTime()` units, or `0` for
    ///         no added latency
    public long notBeforeNanos() { return notBeforeNanos; }

    /// Sets the not-before delivery deadline (see [#notBeforeNanos]). Called by
    /// the dispatcher at offer time when the active venue profile configures
    /// latency injection; left at `0` otherwise. This is a primitive write on
    /// the pooled slot — no allocation.
    ///
    /// @param notBeforeNanosArg the `System.nanoTime()` deadline before which
    ///                          the writer must not deliver this frame
    public void setNotBeforeNanos(final long notBeforeNanosArg) {
        this.notBeforeNanos = notBeforeNanosArg;
    }

    /// Convenience accessor for the state holder associated with the bound
    /// subscriber. Returns `null` if the slot is not currently populated.
    ///
    /// @return the subscriber's state holder, or `null`
    public @Nullable SessionStateHolder stateHolder() {
        final SubscriberSnapshot sub = subscriber;
        return sub == null ? null : sub.stateHolder();
    }
}
