/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Shared domain types, interfaces, and enumerations for the Electronic Market system.
///
/// This is the dependency root of the multi-module build. Every other module depends on
/// `market-api` at compile time; this module depends on nothing except the JDK.
/// Consequently, this package contains no framework annotations, no I/O, and no business
/// logic. Service implementations live in consuming modules — the in-memory reference-data
/// services (membership, instruments, instrument groups, system config, effective-config
/// resolution) moved to `market-refdata` under T-0144; only the **sanctioned concrete
/// utilities** listed below remain.
///
/// ## Key responsibilities
///
///   - **Layer isolation:** [com.soliscode.market.api.Transport] and
///       [com.soliscode.market.api.Codec] define the boundaries between the session,
///       sequencer, matching, and market-data layers. No layer imports another layer's
///       internals — all cross-layer communication flows through these interfaces.
///   - **Command and event contracts:** [com.soliscode.market.api.MatchingCommand]
///       and [com.soliscode.market.api.MatchingEvent] are the primary message types
///       crossing the session-to-matching boundary. Implementations may be flyweights
///       (SBE-backed) or POJOs, selected by the configured deployment topology.
///   - **Domain enumerations:** [com.soliscode.market.api.Side],
///       [com.soliscode.market.api.OrderType], [com.soliscode.market.api.TimeInForce],
///       [com.soliscode.market.api.ExecType], [com.soliscode.market.api.CommandType],
///       and [com.soliscode.market.api.EventType] define the vocabulary shared across all
///       modules. SBE wire values are encoded as small integers.
///   - **Allocation-free data structures:** [com.soliscode.market.api.SortedLongKeyMap]
///       provides the backing structure for order-book price levels (it appears in the
///       [com.soliscode.market.api.AuctionStrategy] contract, which is why it lives here
///       rather than in `market-matching`). It uses pre-allocated parallel arrays and
///       binary-search insertion; no heap allocation after construction.
///   - **Sanctioned concrete utilities (T-0144):** a small closed set of cross-layer,
///       allocation-free helpers that multiple business-logic modules share and that no
///       single module can own without creating an illegal inter-module dependency:
///       [com.soliscode.market.api.PollIdle] (hot-loop idle strategy),
///       [com.soliscode.market.api.features.ExecInstFlags] (ExecInst bit-flag codec),
///       [com.soliscode.market.api.features.FeatureRejectText] (feature-catalog reject
///       text), [com.soliscode.market.api.PegConfig] (immutable peg configuration value),
///       [com.soliscode.market.api.GroupableField] (typed config-field keys), and
///       [com.soliscode.market.api.ConfigValidationException], and the venue clock (T-0218):
///       [com.soliscode.market.api.VenueClock], its custom implementation
///       [com.soliscode.market.api.ScaledVenueClock], [com.soliscode.market.api.VenueClockAware]
///       and [com.soliscode.market.api.RealTime]. Every layer reads the time of day, so no
///       single module can own them. Anything beyond this set belongs in a consuming module or
///       `market-refdata`.
///   - **Extended features:** interfaces for the RFQ engine (`RfqCommand`,
///       `RfqEvent`), admin API (`AdminCommand`, `AdminResponse`), auction
///       strategies (`AuctionStrategy`), kill-switch coordination (`LeaseManager`),
///       EOD processing (`EodEventSource`), and audit trail (`NanosecondClock`,
///       `AuditRejectionNotification`) are defined here so that all consuming modules
///       can depend on stable contracts.
///
///
/// ## Design constraints
///
///   - Annotation-free: no Spring, no QuickFIX/J, no SBE annotations.
///   - No transitive dependencies on any other `market-*` module.
///   - Interfaces over classes: cross-module contracts are always expressed as interfaces.
///
///
/// @see com.soliscode.market.api.Transport
/// @see com.soliscode.market.api.MatchingCommand
/// @see com.soliscode.market.api.MatchingEvent
/// @see com.soliscode.market.api.SortedLongKeyMap
@NullMarked
package com.soliscode.market.api;

import org.jspecify.annotations.NullMarked;
