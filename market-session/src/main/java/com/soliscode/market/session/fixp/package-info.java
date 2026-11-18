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
/// The session codec is generated from the FIX Trading Community's published schema into
/// `com.soliscode.market.session.fixp.sbe.session.generated`. The per-session behaviour and the
/// session sink (T-0443) and the application codec (T-0433) build on these. This package
/// imports the seams of `com.soliscode.market.session`; that package never imports this one.
@NullMarked
package com.soliscode.market.session.fixp;

import org.jspecify.annotations.NullMarked;
