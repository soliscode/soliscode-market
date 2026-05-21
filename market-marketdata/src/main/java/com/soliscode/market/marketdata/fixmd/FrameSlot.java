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

    private final byte[] bodyBuf;
    private @Nullable SubscriberSnapshot subscriber;
    private int bodyLength;
    private boolean initialSnapshot;
    private long subscriptionEpoch;
    private int pluginIndex;
    private int spliceOffset;
    private byte msgType;
    private long rptSeq;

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
    }

    public @Nullable SubscriberSnapshot subscriber() { return subscriber; }

    /// Returns the slot's owned body buffer. Bytes `[0, bodyLength())` are valid.
    public byte[] bodyBuf() { return bodyBuf; }

    /// Always `0` — the slot copies body bytes to position 0 of its owned buffer.
    public int bodyOffset() { return 0; }

    public int bodyLength() { return bodyLength; }

    public boolean initialSnapshot() { return initialSnapshot; }

    public long subscriptionEpoch() { return subscriptionEpoch; }

    public int pluginIndex() { return pluginIndex; }

    /// Body-relative offset where `262=<mdReqId><SOH>` is spliced by the writer,
    /// or `-1` for the no-splice path. Mirrors `plugin.lastMdReqIdSpliceOffset()`
    /// as captured by the dispatcher at encode time.
    public int spliceOffset() { return spliceOffset; }

    /// MsgType byte (`'X'` or `'W'`). The writer routes to the matching
    /// `PreEncodedRawBody*Message` based on this value.
    public byte msgType() { return msgType; }

    /// `RptSeq` (FIX tag 83) for the event. Informational — used for telemetry
    /// and log correlation; not re-written into the body by the writer (the
    /// plugin already emitted it inline in the body bytes).
    public long rptSeq() { return rptSeq; }

    /// Convenience accessor for the state holder associated with the bound
    /// subscriber. Returns `null` if the slot is not currently populated.
    ///
    /// @return the subscriber's state holder, or `null`
    public @Nullable SessionStateHolder stateHolder() {
        final SubscriberSnapshot sub = subscriber;
        return sub == null ? null : sub.stateHolder();
    }
}
