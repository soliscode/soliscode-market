/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// FIX 4.4 session layer for the Electronic Market — **Artio runtime**
/// (T-0153; the pre-Artio QFJ description is preserved in git history).
///
/// This module accepts FIX 4.4 connections from order-entry participants,
/// translates inbound FIX messages into [com.soliscode.market.api.MatchingCommand]
/// or [com.soliscode.market.api.RfqCommand] objects, applies pre-trade validation,
/// routes commands to the sequencer via `SessionDispatcher`, and translates
/// [com.soliscode.market.api.MatchingEvent] results into FIX execution reports sent
/// back to participants.
///
/// ## Key runtime classes
///
///   - `ArtioMarketAcceptor` - `SessionAcquireHandler` + per-message entry
///       point for every acceptor session (OE, RFQ demux, DC): registration,
///       displacement detection, mass-cancel/mass-status, inline rejects.
///       Gates Logon until event-log catch-up completes.
///   - `ArtioFixTranslator` - decodes inbound FIX bytes into `MatchingCommand`
///       / `RfqCommand`; validation, rate limiting, `OrderContextStore.put`.
///   - `ArtioOutboundEventPoller` - drains matching events into ERs, with the
///       ADR-020 identity-validated restart routing fallback (T-0148).
///   - `ArtioRfqResponsePoller` / `DropCopyConsumerThread` - RFQ and
///       drop-copy outbound threads.
///   - `OrderContextStore` / `MutableOrderContext` - per-order session state;
///       threading contract per T-0151 (single map-mutator thread + concurrent
///       readers over ConcurrentHashMap; volatile / monitor-guarded fields).
///   - `SessionOutboundWriter` - the ONLY legal `Session.trySend` gateway
///       (T-0152); enforced at build time by `SessionOutboundWriterGuardTest`.
///   - `MatchingDispatchFailureHandler` - backpressure semantics (T-0150):
///       no command is silently dropped after FIX acceptance.
///   - `OrderIdSource` / `OrderIdAllocator` - ADR-022 restart-unique order-id
///       counters (T-0149).
///   - `PreTradeValidator` - pre-trade checks in order (step 0 kill-switch
///       plus 29 rules); first failure produces a rejection ER.
///
/// ## Sub-packages
///
///   - `dialect` - per-session FIX dialect plugin resolution at Logon.
///   - `features` - MsgType to feature-catalog gating.
///   - `artiogen` - generated Artio FIX 4.4 codecs.
///
/// ## Design constraints
///
///   - Annotation-free: no Spring, no framework annotations. All wiring is in `market-app`.
///   - Depends only on `market-api` at compile time (Chronicle Queue is a compile-scope
///       exception for `EventLogCatchUpReader` and `OrderContextStore` persistence;
///       Artio/Aeron are the FIX-engine dependencies).
///   - Never references `Transport` or `Codec` implementations directly; they are
///       injected by `market-app`.
///
/// Threading, backpressure, restart and outbound-send invariants are documented in
/// `docs/tech-design/modules/market-session.md` and the respective class javadocs.
@NullMarked
package com.soliscode.market.session;

import org.jspecify.annotations.NullMarked;
