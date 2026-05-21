package com.soliscode.market.marketdata.fixmd;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Session;

/// Immutable value carrier stored in the subscription registry's per-instrument
/// `SubscriberSnapshot[]` (one entry per subscriber).
///
/// Fields are sized for a primitive index walk on the matching dispatch thread:
/// dense `pluginIndex` for direct array lookup; pre-encoded `mdReqId` bytes so
/// the framer substitutes without re-encoding ASCII.
///
/// Modelled as a final class (rather than a `record`) because the payload
/// includes a `byte[]` for the MDReqID and arrays compare by reference
/// identity — record `equals` / `hashCode` would be misleading. Subscriber
/// identity is established by the bound [Session]'s `targetCompId()`, not by
/// reference equality of this snapshot.
public final class SubscriberSnapshot {

    private final Session session;
    private final int pluginIndex;
    private final SessionStateHolder stateHolder;
    private final @Nullable Object pluginLocalState;
    private final byte[] mdReqId;
    private final long subscriptionEpoch;

    /// In-flight FrameSlot count for this subscriber. Incremented by the
    /// matching dispatch thread after a successful `MdFixWriter.offer(slot)`;
    /// decremented by the writer thread after a successful send. Read by the
    /// dispatcher to detect "writer behind" → upgrade DELTA to SNAPSHOT
    /// (pre-overflow coalesce per `substrate-refactor-design.md §5`). The
    /// AtomicInteger reference itself is final; only its counter mutates.
    private final AtomicInteger pendingFrames = new AtomicInteger();

    public SubscriberSnapshot(
            final Session sessionArg,
            final int pluginIndexArg,
            final SessionStateHolder stateHolderArg,
            final @Nullable Object pluginLocalStateArg,
            final byte[] mdReqIdArg,
            final long subscriptionEpochArg) {
        Objects.requireNonNull(sessionArg, "session");
        if (pluginIndexArg < 0) {
            throw new IllegalArgumentException("pluginIndex must be non-negative: " + pluginIndexArg);
        }
        Objects.requireNonNull(stateHolderArg, "stateHolder");
        Objects.requireNonNull(mdReqIdArg, "mdReqId");
        this.session = sessionArg;
        this.pluginIndex = pluginIndexArg;
        this.stateHolder = stateHolderArg;
        this.pluginLocalState = pluginLocalStateArg;
        this.mdReqId = mdReqIdArg;
        this.subscriptionEpoch = subscriptionEpochArg;
    }

    public Session session() {
        return session;
    }

    public int pluginIndex() {
        return pluginIndex;
    }

    public SessionStateHolder stateHolder() {
        return stateHolder;
    }

    public @Nullable Object pluginLocalState() {
        return pluginLocalState;
    }

    /// Returns the pre-encoded ASCII `MDReqID` bytes. The reference is shared
    /// with the framer for allocation-free substitution on the hot path;
    /// callers MUST NOT mutate the array.
    ///
    /// @return the MDReqID bytes
    public byte[] mdReqId() {
        return mdReqId;
    }

    public long subscriptionEpoch() {
        return subscriptionEpoch;
    }

    /// Returns the in-flight FrameSlot counter. Public for the dispatcher and
    /// writer; tests use it to assert coalesce-state transitions. The counter
    /// is incremented after a successful `MdFixWriter.offer(slot)` and
    /// decremented after a successful send.
    ///
    /// @return the pending-frames counter (mutable shared state)
    public AtomicInteger pendingFrames() {
        return pendingFrames;
    }
}
