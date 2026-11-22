/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// RFQ (Request-for-Quote) lifecycle engine for the Electronic Market.
///
/// This module manages multi-dealer and single-dealer quote workflows on a dedicated FIX 4.4
/// port, fully isolated from the CLOB matching engine. It handles quote collection, selection,
/// disclosure and execution for each RFQ session. The quote window and selection strategies are
/// pluggable; the disclosure model (T-0313, `RfqDisclosure`) is resolved per instrument when each
/// RFQ opens.
///
/// ## Key classes
///
///   - `RfqEngine` - Top-level entry point. Owns the `RfqCommandConsumer` loop.
///       Dispatches each `RfqCommand` to an `RfqProcessor` keyed on `rfqId`.
///       Manages startup, shutdown, and lease-aware event routing.
///   - `RfqProcessor` - Per-RFQ state machine: OPEN, QUOTES_PRESENTED, NEGOTIATING,
///       EXECUTED, EXPIRED, CANCELLED. Orchestrates window management, quote collection,
///       selection, disclosure and execution for a single RFQ session. Pooled and reset
///       between sessions via `RfqProcessorPool`.
///   - `QuoteCollector` - Per-RFQ quote set. Manages per-dealer state transitions
///       (ACTIVE_INDICATIVE, ACTIVE_TRADEABLE, PASSED, WITHDRAWN, QUOTE_EXPIRED). Uses
///       pre-allocated arrays sized to `max-dealers`.
///   - `QuoteWindowManager` - Delegates to the configured `QuoteWindowStrategy`
///       to determine when the collection window closes.
///   - `DealerRouter` - Routes quote requests to eligible dealers based on
///       `ParticipantRole` configuration.
///   - `DealerPolicy` - The firms behind the dealers, the relationships, each instrument's
///       dealer bounds and (T-0313) its disclosure model and anonymous minimum.
///   - `RfqTradeReporter` - Publishes RFQ fill events to the market data feed and
///       to the audit event log after a quote is executed.
///
///
/// ## Sub-package
/// `com.soliscode.market.rfq.strategy` contains all pluggable strategy implementations:
/// window strategies (`TimerWindowStrategy`, `MinDealerWindowStrategy`,
/// `RequesterControlledStrategy`, `FirstResponseStrategy`) and selection strategies
/// (`BestPriceStrategy`, `BestPriceAndSizeStrategy`, `WeightedStrategy`).
///
/// ## Design constraints
///
///   - Annotation-free: no Spring, no framework annotations. All wiring is in `market-app`.
///   - Depends only on `market-api` at compile time.
///   - No dependency on `market-matching`: RFQ quotes and CLOB orders share no liquidity.
///   - Allocation-free hot path in Topology B/C: `RfqProcessor` instances are pooled and
///       reset between sessions.
@NullMarked
package com.soliscode.market.rfq;

import org.jspecify.annotations.NullMarked;

