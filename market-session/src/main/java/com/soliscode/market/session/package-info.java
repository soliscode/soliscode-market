/// FIX 4.4 session layer for the Electronic Market.
///
/// This module accepts FIX 4.4 connections from order-entry participants (port A),
/// translates inbound FIX messages into [com.soliscode.market.api.MatchingCommand]
/// or [com.soliscode.market.api.RfqCommand] objects, applies pre-trade validation,
/// routes commands to the sequencer via `SessionDispatcher`, and translates inbound
/// [com.soliscode.market.api.MatchingEvent] results into FIX execution reports sent
/// back to participants.
///
/// ## Key classes
///
///   - `MarketAcceptor` - QuickFIX/J `Application` implementation. Manages
///       session factory, acceptor sockets, and session-ID allocation. Gates Logon until
///       event-log catch-up completes.
///   - `SessionHandler` - Per-session QuickFIX/J callback handler. Routes inbound
///       FIX messages to `FIXTranslator` and drains the per-session outbound SPSC queue.
///   - `FIXTranslator` - Translates FIX `Message` to `MatchingCommand` or
///       `RfqCommand`. Validates required fields, assigns `orderId` (upper 16 bits =
///       sessionId, lower 48 bits = per-session counter), and invokes `PreTradeValidator`.
///   - `PreTradeValidator` - Applies pre-trade checks in order (step 0 kill-switch plus
///       29 rules). First failure produces a rejection execution report. Single-threaded per session.
///   - `ExecutionReportBuilder` - Translates `MatchingEvent` to FIX
///       `ExecutionReport`. Assigns OrderID/ExecID, computes AvgPx, and updates
///       `OrderContext`.
///   - `OrderContextStore` - Thread-safe map of orderId to `OrderContext`.
///       Secondary index on clOrdId. In Topology B/C backed by Chronicle Queue log.
///   - `CancelOnDisconnectHandler` - Constructs `CancelAll` commands and dispatches
///       to all shards when a session logs out.
///
///
/// ## Design constraints
///
///   - Annotation-free: no Spring, no framework annotations. All wiring is in `market-app`.
///   - Depends only on `market-api` at compile time (Chronicle Queue is a compile-scope
///       exception for `EventLogCatchUpReader` and `OrderContextStore` persistence).
///   - Never references `Transport` or `Codec` implementations directly; they are
///       injected by `market-app`.
@NullMarked
package com.soliscode.market.session;

import org.jspecify.annotations.NullMarked;

