package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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

    /// Default `BeginString (8)` field bytes — FIX 4.4. Used by every
    /// construction site that pre-dates the T-0034 dialect-aware framing, so
    /// the FIX 4.4 wire output is byte-identical to before.
    private static final byte[] DEFAULT_BEGIN_STRING_PREFIX =
            "8=FIX.4.4".getBytes(StandardCharsets.US_ASCII);
    /// Default `ApplVerID (1128)` value bytes — empty (no `1128` emitted) for a
    /// non-FIXT FIX 4.4 subscriber.
    private static final byte[] NO_APPL_VER_ID = new byte[0];

    private final Session session;
    private final int pluginIndex;
    private final SessionStateHolder stateHolder;
    private final @Nullable Object pluginLocalState;
    private final byte[] mdReqId;
    private final long subscriptionEpoch;
    /// T-0140: true when this subscriber requested incremental refreshes
    /// (`MDUpdateType=1`); false for full-refresh / snapshot subscribers
    /// (`MDUpdateType=0`). The convergence refresher (eventually-consistent
    /// delivery mode) re-emits `35=W` only to full-refresh subscribers, so
    /// incremental delta streams are never perturbed.
    private final boolean incremental;
    /// T-0140: highest `RptSeq` of a `35=W` snapshot offered to this subscriber,
    /// or `-1` if none yet. Read+advanced on the single MD dispatch thread; it
    /// (a) lets the convergence refresher detect a subscriber lagging the
    /// committed book, and (b) provides the keep-highest-seq ordering guard so a
    /// late, stale initial snapshot never supersedes a fresher one. `AtomicLong`
    /// for safe publication; not contended (single-writer).
    private final AtomicLong lastSnapshotSeq = new AtomicLong(-1L);
    /// T-0126 tuning tip 2: pre-encoded ASCII bytes for the FIX header's
    /// 49=/56= fields. Caching here lets `MdArtioFixFramer` do a single
    /// bulk `putBytes` per CompID instead of an O(n) `charAt`-per-byte
    /// loop, removing the UTF-16 lookup cost on every framed message.
    private final byte[] senderCompIdAscii;
    private final byte[] targetCompIdAscii;
    /// T-0034 / ADR-034: pre-encoded `BeginString (8)` field bytes for this
    /// subscriber's dialect — `"8=FIX.4.4"` for a FIX 4.4 plugin,
    /// `"8=FIXT.1.1"` for a FIXT.1.1 / FIX 5.0 SP2 plugin. Carried here (rather
    /// than re-derived per frame) so [MdArtioFixFramer] emits the right
    /// `BeginString` without a per-message branch. Never includes the trailing
    /// `SOH`. MUST NOT be mutated by callers.
    private final byte[] beginStringPrefixAscii;
    /// T-0034 / ADR-034: pre-encoded `ApplVerID (1128)` *value* bytes for this
    /// subscriber's dialect (e.g. `"9"` for FIX 5.0 SP2), or an empty array for
    /// a non-FIXT (FIX 4.4) plugin. When non-empty the framer injects
    /// `1128=<value><SOH>` into the header; when empty no `1128` is emitted.
    /// MUST NOT be mutated by callers.
    private final byte[] applVerIdAscii;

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
    /// @param incrementalArg      true for an incremental (`MDUpdateType=1`)
    ///                            subscriber; false for full-refresh/snapshot
    public SubscriberSnapshot(
            final Session sessionArg,
            final int pluginIndexArg,
            final SessionStateHolder stateHolderArg,
            final @Nullable Object pluginLocalStateArg,
            final byte[] mdReqIdArg,
            final long subscriptionEpochArg,
            final boolean incrementalArg) {
        this(sessionArg, pluginIndexArg, stateHolderArg, pluginLocalStateArg, mdReqIdArg,
                subscriptionEpochArg, incrementalArg,
                DEFAULT_BEGIN_STRING_PREFIX, NO_APPL_VER_ID);
    }

    /// T-0034 / ADR-034 — full constructor carrying the subscriber's dialect
    /// framing bytes. Used by the production subscribe path
    /// ([MdFixSubscriber#subscribe]) to record the bound plugin's
    /// `BeginString` and `ApplVerID` so [MdArtioFixFramer] frames the right
    /// dialect header (`8=FIXT.1.1` + `1128=<applVerId>` for a FIXT.1.1 / FIX
    /// 5.0 SP2 plugin; `8=FIX.4.4` with no `1128` for FIX 4.4).
    ///
    /// @param sessionArg          the FIX session this subscription belongs to
    /// @param pluginIndexArg      the dense plugin index serving this subscription
    /// @param stateHolderArg      the mutable session-state holder
    /// @param pluginLocalStateArg opaque per-plugin state, or null
    /// @param mdReqIdArg          the pre-encoded ASCII `MDReqID` bytes
    /// @param subscriptionEpochArg the monotonically increasing subscription epoch
    /// @param incrementalArg      true for an incremental (`MDUpdateType=1`)
    ///                            subscriber; false for full-refresh/snapshot
    /// @param beginStringPrefixArg pre-encoded `BeginString (8)` field bytes
    ///                            (e.g. `"8=FIX.4.4"` / `"8=FIXT.1.1"`), without
    ///                            the trailing `SOH`; the reference is retained
    ///                            and MUST NOT be mutated by the caller
    /// @param applVerIdArg        pre-encoded `ApplVerID (1128)` value bytes, or
    ///                            an empty array for a non-FIXT plugin; retained
    ///                            and MUST NOT be mutated by the caller
    public SubscriberSnapshot(
            final Session sessionArg,
            final int pluginIndexArg,
            final SessionStateHolder stateHolderArg,
            final @Nullable Object pluginLocalStateArg,
            final byte[] mdReqIdArg,
            final long subscriptionEpochArg,
            final boolean incrementalArg,
            final byte[] beginStringPrefixArg,
            final byte[] applVerIdArg) {
        Objects.requireNonNull(sessionArg, "session");
        if (pluginIndexArg < 0) {
            throw new IllegalArgumentException("pluginIndex must be non-negative: " + pluginIndexArg);
        }
        Objects.requireNonNull(stateHolderArg, "stateHolder");
        Objects.requireNonNull(mdReqIdArg, "mdReqId");
        Objects.requireNonNull(beginStringPrefixArg, "beginStringPrefix");
        Objects.requireNonNull(applVerIdArg, "applVerId");
        this.session = sessionArg;
        this.pluginIndex = pluginIndexArg;
        this.stateHolder = stateHolderArg;
        this.pluginLocalState = pluginLocalStateArg;
        this.mdReqId = mdReqIdArg;
        this.subscriptionEpoch = subscriptionEpochArg;
        this.incremental = incrementalArg;
        this.beginStringPrefixAscii = beginStringPrefixArg;
        this.applVerIdAscii = applVerIdArg;
        // T-0126 tuning tip 2: pre-encode CompIDs once at subscription time.
        // The venue Session's senderCompId == Artio compositeKey.localCompId,
        // and targetCompId == Artio compositeKey.remoteCompId, for any
        // session bound to this snapshot (both describe the same FIX session).
        this.senderCompIdAscii = sessionArg.senderCompId().getBytes(StandardCharsets.US_ASCII);
        this.targetCompIdAscii = sessionArg.targetCompId().getBytes(StandardCharsets.US_ASCII);
    }

    /// Back-compatible constructor defaulting to a full-refresh subscriber
    /// (`incremental=false`). Used by tests and by construction sites that
    /// pre-date the T-0140 update-type field.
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
        this(sessionArg, pluginIndexArg, stateHolderArg, pluginLocalStateArg, mdReqIdArg,
                subscriptionEpochArg, /*incrementalArg=*/ false);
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

    /// Returns true if this subscriber requested incremental refreshes
    /// (`MDUpdateType=1`); false for a full-refresh/snapshot subscriber.
    ///
    /// @return true for an incremental subscriber
    public boolean incremental() {
        return incremental;
    }

    /// Returns the mutable highest-`35=W`-`RptSeq` tracker for this subscriber
    /// (`-1` until the first snapshot is offered). Used by the convergence
    /// refresher and the keep-highest-seq ordering guard; mutated only on the
    /// single MD dispatch thread.
    ///
    /// @return the last-snapshot-seq tracker
    public AtomicLong lastSnapshotSeq() {
        return lastSnapshotSeq;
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

    /// Returns the pre-encoded `BeginString (8)` field bytes for this
    /// subscriber's dialect (`"8=FIX.4.4"` / `"8=FIXT.1.1"`), without the
    /// trailing `SOH`. Shared with the framer; callers MUST NOT mutate.
    ///
    /// @return the BeginString field bytes
    public byte[] beginStringPrefixAscii() {
        return beginStringPrefixAscii;
    }

    /// Returns the pre-encoded `ApplVerID (1128)` value bytes for this
    /// subscriber's dialect, or an empty array for a non-FIXT (FIX 4.4)
    /// subscriber (in which case the framer emits no `1128`). Shared with the
    /// framer; callers MUST NOT mutate.
    ///
    /// @return the ApplVerID value bytes (possibly empty)
    public byte[] applVerIdAscii() {
        return applVerIdAscii;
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
