package com.soliscode.market.session;

import org.jctools.queues.MpscArrayQueue;

import quickfix.Message;
import quickfix.SessionID;

/// Plain-data holder for one registered drop copy session.
///
/// Immutable after construction. The `queue` field is an MPSC queue because multiple
/// session threads (one per order-entry FIX session) may call `DropCopyDispatcher.fanOut`
/// concurrently for the same drop copy session.
///
/// @param sessionId the QFJ session identity
/// @param firmId the configured firm this session subscribes to
/// @param queue MPSC queue: multiple session threads produce, one consumer thread drains
public record DropCopySessionState(
        SessionID sessionId,
        int firmId,
        MpscArrayQueue<Message> queue
) {}
