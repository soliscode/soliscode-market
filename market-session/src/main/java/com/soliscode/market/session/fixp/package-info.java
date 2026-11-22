/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Feature 042 (ADR 050): the venue's own FIXP 1.1 session layer for binary order entry.
///
/// T-0432 lays its foundation:
///
///   - [com.soliscode.market.session.fixp.Sofh] - the Simple Open Framing Header every frame starts
///       with (FXS-2).
///   - [com.soliscode.market.session.fixp.FixpMessageStore] - a FIXP session's outbound messages,
///       numbered from 1 and kept for retransmission up to the retention (RTX-1, RTX-4), in memory
///       ([com.soliscode.market.session.fixp.InMemoryFixpMessageStore], Topology A) or in a mapped
///       file ([com.soliscode.market.session.fixp.MappedFixpMessageStore], Topologies B and C), with
///       the journal position last stored per shard (RTX-6).
///   - [com.soliscode.market.session.fixp.FixpSessionState] - a configured session's FIXP state:
///       its current session id, the trading day's used ids, the inbound numbers (FXS-5, SEQ-3).
///
/// T-0442 adds the acceptor and the state machine:
///
///   - [com.soliscode.market.session.fixp.FixpAcceptor] - the binary port, polled on the order-entry
///       library poller's thread; its connections run Negotiate, Establish, Idempotent inbound and
///       Recoverable outbound sequencing, retransmission, keepalive and termination.
///   - [com.soliscode.market.session.fixp.FixpSession] - a configured session: its state, the
///       current FIXP session's store and the lock its appends take.
///
/// T-0443 adds the per-session behaviour a FIX session has:
///
///   - [com.soliscode.market.session.fixp.FixpOrderEntry] - at each Establish, the session's id,
///       participant and rate limits from the FIX acceptor's
///       [com.soliscode.market.session.OrderEntrySessions]; the throttle in front of the request
///       handler; at each end, the queue discarded and cancel on disconnect (SET-2, SET-3, THR).
///   - [com.soliscode.market.session.fixp.FixpSessionSink] - the session's
///       [com.soliscode.market.session.OrderEntrySink]: reports numbered and stored, live or not, a
///       journal event already held skipped (RTX-4, RTX-6).
///
/// T-0433 adds the application messages:
///
///   - [com.soliscode.market.session.fixp.FixpOrderRequests] - the request handler: templates 1 to 4
///       read in place as the order-entry views ([com.soliscode.market.session.fixp.SbeRequestViews])
///       and handed to the [com.soliscode.market.session.OrderEntryCore] FIX shares, their rejects
///       written in the venue's schema; the throttle's rejects each type's FIX counterpart.
///   - [com.soliscode.market.session.fixp.SbeReportEncoder] - the outbound messages from the report
///       views, field for field as FIX 4.4's.
///
/// The session codec is generated from the FIX Trading Community's published schema into
/// `com.soliscode.market.session.fixp.sbe.session.generated`, the application codec from the
/// venue's (`oe-sbe-v1.xml`, schema 300) into `com.soliscode.market.session.fixp.sbe.oe.generated`.
/// This package
/// imports the seams of `com.soliscode.market.session`; that package never imports this one.
@NullMarked
package com.soliscode.market.session.fixp;

import org.jspecify.annotations.NullMarked;
