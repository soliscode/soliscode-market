package com.soliscode.market.session;

import org.jctools.queues.MpscArrayQueue;

import uk.co.real_logic.artio.session.Session;

/// Plain-data holder for one registered drop copy session.
///
/// Immutable after construction. The `queue` field is an MPSC queue because multiple
/// session threads (one per order-entry FIX session) may call `DropCopyDispatcher.fanOut`
/// concurrently for the same drop copy session.
///
/// T-0129 slice 4c2g — `session` is the live Artio session reference
/// (was previously a QFJ `SessionID`); the queue carries pre-paired
/// trade records (was previously a pre-built `quickfix.Message`). The
/// consumer thread builds the `TradeCaptureReportEncoder` on its own
/// thread before calling `Session.trySend`.
///
/// @param session the live Artio session this DC subscriber is bound to
/// @param firmId the configured firm this session subscribes to
/// @param queue MPSC queue of paired trade records: multiple session
///        threads produce, one consumer thread drains
public record DropCopySessionState(
        Session session,
        int firmId,
        MpscArrayQueue<DropCopyTradeRecord> queue
) {}
