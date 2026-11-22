/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Transport-agnostic core of the market event feed (ADR-037, T-0188).
///
/// The core tails the venue's Chronicle Queues **read-only** — the sequencer
/// command log, the matching event log, the matching book-changed log and the
/// primary's admin broadcast (see [com.soliscode.market.eventfeed.source.VenueSources])
/// — and runs [com.soliscode.market.eventfeed.Projection]s over them, emitting
/// flat keyed rows ([com.soliscode.market.eventfeed.FeedRow]) through the
/// [com.soliscode.market.eventfeed.FeedSink] output interface. The
/// single-threaded [com.soliscode.market.eventfeed.FeedRuntime] drives it,
/// checkpoints positions only after the sink confirms durability, and publishes
/// the `feed-status` row.
///
/// Two outputs embed this core: the Kafka output (`market-event-feed`, the
/// production process, T-0197) and the WebUI venue data-source plugin
/// (`admin-ui`, the Kafka-free dev mode, T-0198).
///
/// ## Design constraints (ADR-037 §1–§2)
///
///   - **Read-only (I-2).** Sources open venue queues with `readOnly(true)`,
///     only once they exist, and never write, create or delete venue files.
///   - **No retention coupling (I-3).** A checkpointed index that no longer
///     exists is a gap: the source restarts from the first retained record and
///     `feed-status` flags it.
///   - **No upstream back-pressure (I-5).** Sources are polled only while the
///     sink accepts; otherwise the feed lags.
///   - **Dependencies.** `market-api` and `market-transport` only — no
///     business-logic module, no Kafka (enforced by the `ban-kafka-clients`
///     enforcer rule), no WebUI, no Spring (the core is embedded in the WebUI
///     host).
package com.soliscode.market.eventfeed;
