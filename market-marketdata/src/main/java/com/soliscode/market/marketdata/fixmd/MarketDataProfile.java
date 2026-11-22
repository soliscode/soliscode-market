/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

/// Per-venue market-data behaviour profile (T-0167 — the market-data
/// simulator). Carries the full set of knobs that let the platform reproduce
/// other venues' FIX market-data semantics. Built once at wiring time from
/// `market.market-data.profile.*` and handed to [MdFixAcceptorBridge].
///
/// Every knob's default reproduces the pre-T-0167 behaviour (EVENTUALLY_CONSISTENT
/// delivery, no conflation, no added latency, re-subscribe recovery,
/// best-effort+converge subscribe consistency) so an unconfigured venue is
/// unchanged.
///
/// This is a plain value object (not a `@ConfigurationProperties` record): it is
/// constructed imperatively from `@Value`-bound scalars in the `@Bean` factory,
/// sidestepping the nested-record binding fragility documented for this project.
///
/// @param deliveryModel        how snapshots/incrementals are delivered
/// @param refreshIntervalNanos periodic cadence for the convergence /
///                             periodic-full / periodic-snapshot mechanisms
///                             (&lt;= 0 = the 500 ms default)
/// @param conflationIntervalNanos coalescing window (0 = no conflation; per-event delivery)
/// @param latencyNanos         artificial delivery latency (0 = none)
/// @param bookDepth            max per-side depth published (&lt;= 0 = use the venue default)
/// @param subscribeConsistency snapshot-at-subscribe consistency guarantee
/// @param recoveryMode         gap-recovery semantics offered to subscribers
/// @param replayRingSlots      per-instrument REPLAY ring size in `RptSeq` slots
///                             (retains the most recent N incrementals; &lt;= 0 =
///                             the [#DEFAULT_REPLAY_RING_SLOTS] default). Only
///                             consulted when `recoveryMode == REPLAY`.
/// @param replayRequestCarrier the FIX message a client uses to request a REPLAY
///                             range (see [ReplayRequestCarrier]); `AUTO`
///                             (the default) resolves by the session's FIX version
/// @param updateTypeMismatch   what happens to a request whose `MDUpdateType (265)` the
///                             delivery model does not offer (T-0216)
/// @param entryTypePolicy      whether the request's `MDEntryType (269)` list decides what
///                             the subscriber receives (T-0216)
/// @param slowConsumerPolicy   what happens to a subscriber for which a frame had to be
///                             dropped (T-0216)
public record MarketDataProfile(
        DeliveryModel deliveryModel,
        long refreshIntervalNanos,
        long conflationIntervalNanos,
        long latencyNanos,
        int bookDepth,
        SubscribeConsistency subscribeConsistency,
        RecoveryMode recoveryMode,
        int replayRingSlots,
        ReplayRequestCarrier replayRequestCarrier,
        UpdateTypeMismatch updateTypeMismatch,
        EntryTypePolicy entryTypePolicy,
        SlowConsumerPolicy slowConsumerPolicy) {

    /// Default per-instrument REPLAY ring size (number of `RptSeq` slots) used
    /// when [#replayRingSlots] is non-positive. Retains the most recent 1024
    /// incrementals per instrument.
    public static final int DEFAULT_REPLAY_RING_SLOTS = 1024;

    /// The profile with the T-0216 knobs at their defaults ([UpdateTypeMismatch#REJECT],
    /// [EntryTypePolicy#HONOUR_REQUEST], [SlowConsumerPolicy#RESYNC_AFTER_DROP]).
    ///
    /// @param deliveryModelArg see the record
    /// @param refreshIntervalNanosArg see the record
    /// @param conflationIntervalNanosArg see the record
    /// @param latencyNanosArg see the record
    /// @param bookDepthArg see the record
    /// @param subscribeConsistencyArg see the record
    /// @param recoveryModeArg see the record
    /// @param replayRingSlotsArg see the record
    /// @param replayRequestCarrierArg see the record
    public MarketDataProfile(
            final DeliveryModel deliveryModelArg,
            final long refreshIntervalNanosArg,
            final long conflationIntervalNanosArg,
            final long latencyNanosArg,
            final int bookDepthArg,
            final SubscribeConsistency subscribeConsistencyArg,
            final RecoveryMode recoveryModeArg,
            final int replayRingSlotsArg,
            final ReplayRequestCarrier replayRequestCarrierArg) {
        this(deliveryModelArg, refreshIntervalNanosArg, conflationIntervalNanosArg, latencyNanosArg, bookDepthArg,
                subscribeConsistencyArg, recoveryModeArg, replayRingSlotsArg, replayRequestCarrierArg,
                UpdateTypeMismatch.REJECT, EntryTypePolicy.HONOUR_REQUEST,
                SlowConsumerPolicy.RESYNC_AFTER_DROP);
    }

    /// T-0216 — what the venue does with a `MarketDataRequest` whose `MDUpdateType (265)` its
    /// delivery model cannot serve: incremental (`1`) on a venue that publishes snapshots only
    /// ([DeliveryModel#SNAPSHOT_ONLY], [DeliveryModel#PERIODIC_FULL], or any model with
    /// conflation), or full refresh (`0`) on an [DeliveryModel#INCREMENTAL_ONLY] venue.
    public enum UpdateTypeMismatch {
        /// Reject with `MarketDataRequestReject (35=Y)`, `MDReqRejReason=6` (unsupported
        /// `MDUpdateType`). What request-based FIX venues do; the default.
        REJECT,
        /// Accept, and serve the subscriber in the mode the venue offers: the delivery model
        /// overrides the request. The behaviour before T-0216.
        VENUE_MODEL_WINS
    }

    /// T-0216 — whether the `MDEntryType (269)` list of a `MarketDataRequest` decides what the
    /// subscriber receives.
    public enum EntryTypePolicy {
        /// The request decides. Book messages go to a subscriber that listed Bid (`0`) or
        /// Offer (`1`); trades go only to one that listed Trade (`2`). A request listing a
        /// type the venue does not publish is rejected with `MDReqRejReason=8`. The default.
        HONOUR_REQUEST,
        /// The list is not read: every subscriber receives the book and every trade print.
        /// The behaviour before T-0216.
        IGNORE_REQUEST
    }

    /// T-0216 — what happens to a subscriber when a frame addressed to it had to be dropped
    /// (its writer queue was full, or its connection pushed back).
    public enum SlowConsumerPolicy {
        /// Send one fresh `35=W` as soon as it can be queued, then carry on. A subscriber that
        /// keeps up never receives a snapshot it did not ask for. The default.
        RESYNC_AFTER_DROP,
        /// Disconnect the session. The client logs on again and re-subscribes. What exchange
        /// TCP feeds do with a consumer that cannot keep up.
        DISCONNECT,
        /// Do nothing: the stream continues with a hole in `RptSeq`, and the client recovers by
        /// the venue's [RecoveryMode] (re-subscribe or replay).
        CLIENT_RECOVERS
    }

    /// Whether the delivery model publishes book updates as incrementals (`35=X`). False for
    /// the snapshot-only models and whenever conflation is on (conflation publishes the latest
    /// book as a snapshot at a fixed interval).
    ///
    /// @return `true` if an incremental subscription can be served as asked
    public boolean offersIncremental() {
        return offersIncremental(conflationIntervalNanos > 0);
    }

    /// T-0259 — as [#offersIncremental()], for a session whose own conflation setting may differ
    /// from the venue's.
    ///
    /// @param conflated whether the session is conflated
    /// @return `true` if an incremental subscription can be served as asked
    public boolean offersIncremental(final boolean conflated) {
        return !conflated
                && deliveryModel != DeliveryModel.SNAPSHOT_ONLY
                && deliveryModel != DeliveryModel.PERIODIC_FULL;
    }

    /// Whether the delivery model publishes a snapshot (`35=W`) for each book change.
    ///
    /// @return `true` if a full-refresh subscription can be served as asked
    public boolean offersFullRefresh() {
        return deliveryModel != DeliveryModel.INCREMENTAL_ONLY;
    }

    /// Whether a request for the given update type can be served as asked.
    ///
    /// @param incremental `true` for `MDUpdateType=1`, `false` for full refresh
    /// @return `true` if the delivery model offers that mode
    public boolean offers(final boolean incremental) {
        return offers(incremental, conflationIntervalNanos > 0);
    }

    /// T-0259 — as [#offers(boolean)], for a session whose own conflation setting may differ
    /// from the venue's.
    ///
    /// @param incremental `true` for `MDUpdateType=1`, `false` for full refresh
    /// @param conflated whether the session is conflated
    /// @return `true` if the session can be served that mode
    public boolean offers(final boolean incremental, final boolean conflated) {
        return incremental ? offersIncremental(conflated) : offersFullRefresh();
    }

    /// The mode a subscriber is actually served in. Equal to the request when the venue offers
    /// it, otherwise the venue's own mode (reached only under
    /// [UpdateTypeMismatch#VENUE_MODEL_WINS]: a rejected request never subscribes).
    ///
    /// @param requestedIncremental the requested update type
    /// @return `true` if the subscriber is served incrementals
    public boolean effectiveIncremental(final boolean requestedIncremental) {
        return effectiveIncremental(requestedIncremental, conflationIntervalNanos > 0);
    }

    /// T-0259 — as [#effectiveIncremental(boolean)], for a session whose own conflation setting
    /// may differ from the venue's.
    ///
    /// @param requestedIncremental the requested update type
    /// @param conflated whether the session is conflated
    /// @return `true` if the subscriber is served incrementals
    public boolean effectiveIncremental(final boolean requestedIncremental, final boolean conflated) {
        return offers(requestedIncremental, conflated) ? requestedIncremental : offersIncremental(conflated);
    }

    /// The FIX message that carries a `RecoveryMode.REPLAY` range request
    /// (`ApplBegSeqNo (1182)` / `ApplEndSeqNo (1183)`). Configurable per venue;
    /// the `AUTO` default resolves from the bound session's negotiated FIX
    /// version, matching how real venues expose application-level replay.
    public enum ReplayRequestCarrier {
        /// Resolve by FIX version: `<= FIX.4.4` (and FIX.4.x) → [#MARKET_DATA_REQUEST]
        /// (the range fields ride on `35=V`); `FIXT.1.1` / FIX 5.0+ →
        /// [#APPLICATION_MESSAGE_REQUEST] (`35=BW`). The default.
        AUTO,
        /// The range rides on the existing `MarketDataRequest (35=V,
        /// SubscriptionRequestType=1)` carrying `1182`/`1183`. The pre-5.0
        /// carrier, used by FIX 4.x sessions (T-0169).
        MARKET_DATA_REQUEST,
        /// The FIX 5.0 `ApplicationMessageRequest (35=BW)` carrier, acknowledged
        /// by an `ApplicationMessageRequestAck (35=BX)`. Wired end-to-end for
        /// FIXT.1.1 sessions (T-0175): `MdArtioSessionHandler` decodes the inbound
        /// `35=BW` range and routes it through the same replay engine as the
        /// `35=V` carrier; `Fix50Sp2StandardPlugin` encodes the `35=BX` ack.
        APPLICATION_MESSAGE_REQUEST;

        /// Resolves this carrier setting against an inbound session's
        /// `BeginString (8)`. A concrete (non-`AUTO`) value is returned as-is;
        /// `AUTO` maps `FIXT.1.1` → [#APPLICATION_MESSAGE_REQUEST] and every other
        /// (FIX 4.x) begin-string → [#MARKET_DATA_REQUEST].
        ///
        /// @param beginString the session's `BeginString` (e.g. `FIX.4.4`, `FIXT.1.1`)
        /// @return the effective carrier for that version
        public ReplayRequestCarrier resolve(final String beginString) {
            if (this != AUTO) {
                return this;
            }
            return beginString != null && beginString.startsWith("FIXT")
                    ? APPLICATION_MESSAGE_REQUEST
                    : MARKET_DATA_REQUEST;
        }
    }


    /// Delivery model — how a subscriber's book view is maintained.
    public enum DeliveryModel {
        /// Initial snapshot + event-driven fan-out + keep-highest-seq guard; no
        /// periodic refresh. Relies on every change reaching the subscriber.
        AUTHORITATIVE_ON_SUBSCRIBE,
        /// As above plus a periodic convergence refresh that self-heals a missed
        /// fan-out (the T-0140 default). Convergence invariant holds.
        EVENTUALLY_CONSISTENT,
        /// Snapshots only — `35=W` (initial + event-driven + convergence); the
        /// `35=X` incremental stream is suppressed. Convergence invariant holds.
        SNAPSHOT_ONLY,
        /// Incremental — initial `35=W` then `35=X` deltas only; post-initial
        /// snapshot fan-out and the periodic convergence refresh are suppressed.
        /// Gap recovery is the subscriber's responsibility (re-subscribe).
        INCREMENTAL_ONLY,
        /// Periodic full-book broadcast — every subscriber receives a full `35=W`
        /// on a fixed timer (the convergence cadence), regardless of lag; the
        /// `35=X` incremental stream is suppressed. Convergence invariant holds.
        PERIODIC_FULL
    }

    /// Snapshot-at-subscribe consistency guarantee.
    public enum SubscribeConsistency {
        /// The initial snapshot is captured via the seq-lock-consistent provider
        /// (non-torn, committed book) — the default.
        CONSISTENT_CAPTURE,
        /// Best-effort initial snapshot; the subscriber converges to the true
        /// book via the delivery model's refresh/fan-out.
        BEST_EFFORT_CONVERGE
    }

    /// Gap-recovery semantics offered to a subscriber that detects a sequence gap.
    public enum RecoveryMode {
        /// The subscriber re-issues `35=V`; the venue replies with a fresh
        /// baseline `35=W` (the default; no server-side replay).
        RESUBSCRIBE,
        /// The venue retains a bounded per-instrument event ring and replays the
        /// missed range on request.
        REPLAY,
        /// The venue periodically broadcasts a full `35=W` tagged with
        /// `LastMsgSeqNumProcessed (369)` so a subscriber can rejoin the
        /// incremental stream without re-subscribing.
        PERIODIC_SNAPSHOT
    }

    /// The default profile — reproduces pre-T-0167 behaviour exactly.
    ///
    /// @return the default `MarketDataProfile`
    public static MarketDataProfile defaults() {
        return new MarketDataProfile(
                DeliveryModel.EVENTUALLY_CONSISTENT,
                /*refreshIntervalNanosArg=*/ 500L * 1_000_000L,
                /*conflationIntervalNanosArg=*/ 0L,
                /*latencyNanosArg=*/ 0L,
                /*bookDepthArg=*/ 0,
                SubscribeConsistency.CONSISTENT_CAPTURE,
                RecoveryMode.RESUBSCRIBE,
                /*replayRingSlotsArg=*/ 0,
                ReplayRequestCarrier.AUTO);
    }

    /// This profile with a different mismatch policy.
    ///
    /// @param policy the new policy
    /// @return the changed copy
    public MarketDataProfile withUpdateTypeMismatch(final UpdateTypeMismatch policy) {
        return new MarketDataProfile(deliveryModel, refreshIntervalNanos, conflationIntervalNanos,
                latencyNanos, bookDepth, subscribeConsistency, recoveryMode, replayRingSlots,
                replayRequestCarrier, policy, entryTypePolicy, slowConsumerPolicy);
    }

    /// This profile with a different entry-type policy.
    ///
    /// @param policy the new policy
    /// @return the changed copy
    public MarketDataProfile withEntryTypePolicy(final EntryTypePolicy policy) {
        return new MarketDataProfile(deliveryModel, refreshIntervalNanos, conflationIntervalNanos,
                latencyNanos, bookDepth, subscribeConsistency, recoveryMode, replayRingSlots,
                replayRequestCarrier, updateTypeMismatch, policy, slowConsumerPolicy);
    }

    /// This profile with a different slow-consumer policy.
    ///
    /// @param policy the new policy
    /// @return the changed copy
    public MarketDataProfile withSlowConsumerPolicy(final SlowConsumerPolicy policy) {
        return new MarketDataProfile(deliveryModel, refreshIntervalNanos, conflationIntervalNanos,
                latencyNanos, bookDepth, subscribeConsistency, recoveryMode, replayRingSlots,
                replayRequestCarrier, updateTypeMismatch, entryTypePolicy, policy);
    }

    /// Returns the effective REPLAY ring slot count — the configured
    /// [#replayRingSlots] when positive, else [#DEFAULT_REPLAY_RING_SLOTS].
    ///
    /// @return the effective ring slot count
    public int effectiveReplayRingSlots() {
        return replayRingSlots > 0 ? replayRingSlots : DEFAULT_REPLAY_RING_SLOTS;
    }
}
