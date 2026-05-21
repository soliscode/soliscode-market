/// Shared domain types, interfaces, and enumerations for the Electronic Market system.
///
/// This is the dependency root of the multi-module build. Every other module depends on
/// `market-api` at compile time; this module depends on nothing except the JDK.
/// Consequently, this package contains no framework annotations, no I/O, no business logic,
/// and no concrete implementations.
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
///       provides the backing structure for order-book price levels. It uses pre-allocated
///       parallel arrays and binary-search insertion; no heap allocation after construction.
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
