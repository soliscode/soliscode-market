package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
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
    /// T-0126 tuning tip 2: pre-encoded ASCII bytes for the FIX header's
    /// 49=/56= fields. Caching here lets `MdArtioFixFramer` do a single
    /// bulk `putBytes` per CompID instead of an O(n) `charAt`-per-byte
    /// loop, removing the UTF-16 lookup cost on every framed message.
    private final byte[] senderCompIdAscii;
    private final byte[] targetCompIdAscii;

    /// In-flight FrameSlot count for this subscriber. Incremented by the
    /// matching dispatch thread after a successful `MdFixWriter.offer(slot)`;
    /// decremented by the writer thread after a successful send. Read by the
    /// dispatcher to detect "writer behind" → upgrade DELTA to SNAPSHOT
    /// (pre-overflow coalesce per `substrate-refactor-design.md §5`). The
    /// AtomicInteger reference itself is final; only its counter mutates.
    private final AtomicInteger pendingFrames = new AtomicInteger();

    /// Creates an immutable per-subscriber snapshot.
    ///
    /// @param sessionArg          the FIX session this subscription belongs to
    /// @param pluginIndexArg      the dense plugin index serving this subscription
    /// @param stateHolderArg      the mutable session-state holder
    /// @param pluginLocalStateArg opaque per-plugin state, or null
    /// @param mdReqIdArg          the pre-encoded ASCII `MDReqID` bytes
    /// @param subscriptionEpochArg the monotonically increasing subscription epoch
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
        // T-0126 tuning tip 2: pre-encode CompIDs once at subscription time.
        // The venue Session's senderCompId == Artio compositeKey.localCompId,
        // and targetCompId == Artio compositeKey.remoteCompId, for any
        // session bound to this snapshot (both describe the same FIX session).
        this.senderCompIdAscii = sessionArg.senderCompId().getBytes(StandardCharsets.US_ASCII);
        this.targetCompIdAscii = sessionArg.targetCompId().getBytes(StandardCharsets.US_ASCII);
    }

    /// Returns the FIX session this subscription belongs to.
    ///
    /// @return the subscribing FIX session
    public Session session() {
        return session;
    }

    /// Returns the dense plugin index serving this subscription.
    ///
    /// @return the dense plugin index
    public int pluginIndex() {
        return pluginIndex;
    }

    /// Returns the mutable session-state holder for this subscription.
    ///
    /// @return the session-state holder
    public SessionStateHolder stateHolder() {
        return stateHolder;
    }

    /// Returns the opaque per-plugin state for this subscription, or null.
    ///
    /// @return the per-plugin local state, or null if none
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

    /// Returns the monotonically increasing subscription epoch.
    ///
    /// @return the subscription epoch
    public long subscriptionEpoch() {
        return subscriptionEpoch;
    }

    /// Returns the pre-encoded ASCII `SenderCompID` bytes (FIX `49=`).
    /// Shared with the framer for bulk `putBytes` substitution on the hot
    /// path; callers MUST NOT mutate the array.
    ///
    /// @return the SenderCompID bytes
    public byte[] senderCompIdAscii() {
        return senderCompIdAscii;
    }

    /// Returns the pre-encoded ASCII `TargetCompID` bytes (FIX `56=`).
    /// Shared with the framer for bulk `putBytes` substitution on the hot
    /// path; callers MUST NOT mutate the array.
    ///
    /// @return the TargetCompID bytes
    public byte[] targetCompIdAscii() {
        return targetCompIdAscii;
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
