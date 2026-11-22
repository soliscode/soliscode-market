/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// CLOB matching engine, order book, stop list, and instrument lifecycle for the Electronic Market.
///
/// This module is the matching layer. It receives sequenced [com.soliscode.market.api.MatchingCommand]
/// messages, executes price-time priority matching, maintains per-instrument resting order state,
/// and emits [com.soliscode.market.api.MatchingEvent] results. The entire execution path is
/// single-threaded per instrument and allocation-free after startup.
///
/// ## Key classes
///
///   - [com.soliscode.market.matching.InstrumentProcessor] — Single-threaded owner of all
///       mutable state for one or more instruments. Dispatches sequenced commands, invokes the
///       matching engine, triggers stop-list checks, and emits events to the session and market-data
///       transports. Runs on a dedicated thread from `MatchingThreadPool`.
///   - [com.soliscode.market.matching.ClobMatchingEngine] — Price-time priority CLOB
///       implementation of `MatchingEngine`. Manages bid/ask `OrderBook` sides and
///       executes the sweep loop. One instance per instrument.
///   - [com.soliscode.market.matching.OrderBook] — Wraps a
///       `SortedLongKeyMap<ArrayDeque<OrderEntry>>` for one side of the book.
///       Bid side uses inverted keys (`Long.MAX_VALUE - price`) so that the best bid
///       appears at index 0.
///   - [com.soliscode.market.matching.StopList] — Resting stop and stop-limit orders
///       indexed by trigger price. Checked after every sweep via `checkTriggers(highPx, lowPx)`.
///       Triggered orders are converted to synthetic limit/market commands and re-submitted.
///   - [com.soliscode.market.matching.OrderManager] — Order lifecycle, state tracking, and
///       session/firm/account-to-order indexes. Manages IOC/FOK residual handling and cancel-all.
///   - [com.soliscode.market.matching.InstrumentRouter] — Routes sequenced command frames
///       from the sequencer log to the owning `InstrumentProcessor` by instrument shard.
///       Admin-command frames are routed to `AdminCommandProcessor`.
///   - [com.soliscode.market.matching.AuctionManager] — Orchestrates auction uncrossing
///       for opening, closing, and intraday auction phases (Feature 016).
///
///
/// ## Design constraints
///
///   - Annotation-free: no Spring, no QuickFIX/J, no framework imports.
///   - Depends only on `market-api` at compile time.
///   - Allocation-free hot path: all pools (`OrderEntryPool`, `StopEntryPool`,
///       `ArrayDequePool`) are pre-allocated at startup.
///   - Single-threaded per instrument: no locking on hot-path state.
///
///
/// @see com.soliscode.market.matching.ClobMatchingEngine
/// @see com.soliscode.market.matching.InstrumentProcessor
/// @see com.soliscode.market.matching.OrderBook
/// @see com.soliscode.market.matching.StopList
@NullMarked
package com.soliscode.market.matching;

import org.jspecify.annotations.NullMarked;

