/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Operator-facing documentation label for a `ConfigKey` — tells the
/// admin UI and operators WHEN an accepted change becomes visible to
/// existing consumers. `TakesEffect` is documentation only; it does NOT
/// change service behaviour.
///
/// For runtime listeners that need to know immediately, `LIVE`
/// mutability + `IMMEDIATE`/`PER_ORDER` effect is the typical pairing.
/// For properties read only at a caller-driven boundary (e.g. FIX
/// logon, MDR subscription), `LIVE` + `PER_SESSION` or
/// `PER_SUBSCRIPTION` conveys "available now; existing consumers keep
/// their old value until their next boundary".
///
/// See ADR 015 for the full design.
public enum TakesEffect {

    /// Next `get()` by any consumer sees the new value. Typical for
    /// counters, flags, and hot-path-read values (rate-limit enabled,
    /// per-firm suspension).
    IMMEDIATE,

    /// Next order validation uses the new value. Documentation-equivalent
    /// to `IMMEDIATE` but makes the consumer pattern explicit.
    PER_ORDER,

    /// Only sessions that log on after the change see the new value.
    /// Existing sessions keep their old value until their next logon.
    /// Example: `sessions.heartbeat-policy`.
    PER_SESSION,

    /// Only subscriptions that start after the change see the new value.
    /// Existing subscribers keep their old behaviour until their next
    /// re-subscribe. Example: `market-data.incremental.enabled`.
    PER_SUBSCRIPTION,

    /// Change is durable immediately but takes effect only after the
    /// next end-of-day reset. Example: `sessions.acceptor-comp-id`.
    PER_TRADING_DAY,

    /// Change fires a listener only when a scheduled boundary event
    /// occurs. Paired with `Mutability.DEFERRED_TO_SCHEDULED_EVENT`.
    /// Example: `eod.admin-cut-time`.
    AT_SCHEDULED_EVENT
}
