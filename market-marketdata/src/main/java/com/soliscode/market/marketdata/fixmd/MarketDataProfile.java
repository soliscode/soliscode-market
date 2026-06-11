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
public record MarketDataProfile(
        DeliveryModel deliveryModel,
        long refreshIntervalNanos,
        long conflationIntervalNanos,
        long latencyNanos,
        int bookDepth,
        SubscribeConsistency subscribeConsistency,
        RecoveryMode recoveryMode,
        int replayRingSlots,
        ReplayRequestCarrier replayRequestCarrier) {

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

    /// Default per-instrument REPLAY ring size (number of `RptSeq` slots) used
    /// when [#replayRingSlots] is non-positive. Retains the most recent 1024
    /// incrementals per instrument.
    public static final int DEFAULT_REPLAY_RING_SLOTS = 1024;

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
                /*refreshIntervalNanos=*/ 500L * 1_000_000L,
                /*conflationIntervalNanos=*/ 0L,
                /*latencyNanos=*/ 0L,
                /*bookDepth=*/ 0,
                SubscribeConsistency.CONSISTENT_CAPTURE,
                RecoveryMode.RESUBSCRIBE,
                /*replayRingSlots=*/ 0,
                ReplayRequestCarrier.AUTO);
    }

    /// Returns the effective REPLAY ring slot count — the configured
    /// [#replayRingSlots] when positive, else [#DEFAULT_REPLAY_RING_SLOTS].
    ///
    /// @return the effective ring slot count
    public int effectiveReplayRingSlots() {
        return replayRingSlots > 0 ? replayRingSlots : DEFAULT_REPLAY_RING_SLOTS;
    }
}
