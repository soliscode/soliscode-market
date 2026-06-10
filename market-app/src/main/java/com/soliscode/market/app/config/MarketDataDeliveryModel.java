package com.soliscode.market.app.config;

/// Per-venue market-data delivery model (T-0140 — the `MarketDataProfile`
/// scaffold). Selects how a FIX market-data subscriber's view converges to the
/// committed order book.
///
/// This is the config-time selector (mirrors the RFQ `QuoteWindowStrategy`
/// pattern: an enum in properties switched in the `@Bean` factory). Additional
/// venue knobs (conflation, latency injection, snapshot-only / incremental-only
/// modes, recovery semantics) are a deferred extension of this profile.
public enum MarketDataDeliveryModel {

    /// The subscriber's view is established authoritatively at subscribe time
    /// (a consistent initial snapshot) and maintained by event-driven fan-out,
    /// with the keep-highest-seq ordering guard preventing a stale snapshot from
    /// superseding a fresher one. No periodic re-snapshot. Suitable when every
    /// book change reliably reaches the subscriber.
    AUTHORITATIVE_ON_SUBSCRIBE,

    /// Eventually-consistent delivery: in addition to the initial snapshot and
    /// event-driven fan-out, a periodic convergence pass re-snapshots any
    /// full-refresh subscriber lagging the committed book, guaranteeing that a
    /// subscriber that missed a fan-out (e.g. a post-rest snapshot dispatched
    /// before its subscription was visible) converges within one refresh
    /// cadence. The convergence invariant — a subscriber never permanently
    /// diverges from the committed book — holds under this model.
    EVENTUALLY_CONSISTENT
}
