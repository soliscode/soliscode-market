/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Off-critical-path audit trade records for the Electronic Market (T-0307, ADR 049).
///
/// The recorder writes one record per side of every trade: order-book fills, busts and corrections,
/// and RFQ trade legs. It reads them from queues on disk it tails with durable positions (matching's
/// event log or transport events queue), from a cluster's recorded output keyed by each record's identity
/// (market-app's sources: a matching cluster's shards, RFQ's cluster), or from the session process's pollers
/// through a bounded feed that drops rather than wait (Topology A). Records go to daily files or the
/// `market_trade_records` table.
///
/// ## Key classes
///
///   - `AuditTradeRecorder` - the recorder's loop: each source in turn, a batch at a time, records
///       and position written together, a failed batch retried.
///   - `AuditSource` - where executions come from: `MatchingJournalSource` (durable),
///       `AuditFeed` (the pollers' feed), `BestExecutionFeed`.
///   - `AuditStore` - where records and positions go: `FileAuditStore`, `JdbcAuditStore`.
///   - `TradeRecord`, `TradeRecords`, `TradeRecordFormatter` - the record, how it is made, how a
///       line is written.
///
/// ## Design constraints
///
///   - Annotation-free: no Spring, no framework annotations. All wiring is in `market-app`.
///   - Depends only on `market-api` at compile time.
///   - Off-critical-path only: nothing here runs on the matching thread, and nothing makes the order
///       path or a journal's writer wait.
@NullMarked
package com.soliscode.market.audit;

import org.jspecify.annotations.NullMarked;
