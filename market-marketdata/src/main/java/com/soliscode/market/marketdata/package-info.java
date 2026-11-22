/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Market data broadcast layer for the Electronic Market.
///
/// This module consumes `BookChanged` events from the matching layer, maintains a
/// per-instrument depth cache, encodes `MarketDataSnapshotFullRefresh` (MsgType=W) once
/// per book change, and fans out pre-encoded snapshots to FIX subscribers on a dedicated port.
/// All interactions with the matching layer use non-blocking queues with drop-on-full semantics
/// so that market data can never stall matching.
///
/// ## Key classes
///
///   - `MdEventPump` - Single-threaded event loop (T-0143 / ADR-033). Drains
///     the matching-layer `MdEventChannel` in emission order, drives the
///     `MatchingEventBroker` fan-out, runs the FIX initial-snapshot drain,
///     and recycles pooled buffers.
///   - `DepthCacheStore` - Per-instrument depth state: pre-allocated `long[]`
///       arrays for bid/ask prices and quantities. Optionally holds order-count, last-trade,
///       trading-status, and session-statistics fields depending on configured field groups.
///   - `SnapshotEncoder` - Encodes a `DepthCacheEntry` into a pre-allocated
///       QuickFIX/J `MarketDataSnapshotFullRefresh` message. One encode per book change;
///       the result is reused for all subscribers.
///   - `SnapshotPublisher` - Fans out the encoded snapshot to all active subscribers
///       in `SubscriptionRegistry` via per-session outbound queues.
///   - `MarketDataAcceptor` - QuickFIX/J `Application` managing subscriber
///       sessions on the market-data port. Handles Logon, Logout, and subscribe/unsubscribe
///       requests.
///   - `SubscriptionRegistry` - Tracks active per-instrument subscriptions. Thread-safe
///       for concurrent Logon/Logout events and the single consumer thread.
///   - `TimeSeriesSink` - Pluggable interface for capturing depth snapshots to a
///       time-series database. `BatchingTimeSeriesSink` batches writes and flushes on
///       a background thread.
///
///
/// ## Design constraints
///
///   - Annotation-free: no Spring, no framework annotations. All wiring is in `market-app`.
///   - Depends only on `market-api` at compile time.
///   - Off-critical-path only: never blocks or slows the matching hot path.
@NullMarked
package com.soliscode.market.marketdata;

import org.jspecify.annotations.NullMarked;

