/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

import org.agrona.BufferUtil;
import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

/// T-0513 (ADR 056, section 4, step 5) — the events of a shard's output that a gateway keeps,
/// unapplied, while it reads its state back from a replica: a queue, off the heap, in the output's
/// order, with a bound on how many it holds.
///
/// Each event is one slot of [#SLOT] bytes, in chunks of [#CHUNK_EVENTS] that are made as the queue
/// grows and let go as it is read.
///
/// Thread safety: one thread.
final class KeptEvents {

    /// The bytes of one kept event.
    static final int SLOT = 192;
    /// The events of one chunk.
    static final int CHUNK_EVENTS = 4096;

    private static final int NUMBER = 0;
    private static final int INCARNATION = 8;
    private static final int ORDER_ID = 16;
    private static final int FILL_PRICE = 24;
    private static final int FILL_QUANTITY = 32;
    private static final int LEAVES = 40;
    private static final int CUMULATIVE = 48;
    private static final int EVENT_SEQ_NO = 56;
    private static final int RECEIPT = 64;
    private static final int EXECUTION = 72;
    private static final int FILL_ID = 80;
    private static final int EVENT_TYPE = 88;
    private static final int EXEC_TYPE = 92;
    private static final int REFUSED_COMMAND = 96;
    private static final int REFUSAL_REASON = 100;
    private static final int INSTRUMENT = 104;
    private static final int SIDE = 108;
    private static final int ACCOUNT = 112;
    private static final int REPLACE_FILL = 116;
    private static final int SESSION = 117; // T-0522
    private static final int CL_ORD_ID_LENGTH = 121;
    private static final int CL_ORD_ID = 122;
    private static final int CL_ORD_ID_MAX = SLOT - CL_ORD_ID;

    private final ArrayDeque<UnsafeBuffer> chunks = new ArrayDeque<>();
    private final long limit;
    private final byte[] text = new byte[CL_ORD_ID_MAX];
    /// Events added and taken since the queue was last empty of chunks' history: the head is at
    /// `taken`, the tail at `added`, both counted from the first slot of the first chunk held.
    private long added;
    private long taken;

    /// Creates the queue.
    ///
    /// @param limitArg the most events it holds
    KeptEvents(final long limitArg) {
        if (limitArg <= 0) {
            throw new IllegalArgumentException("kept events limit " + limitArg);
        }
        this.limit = limitArg;
    }

    /// Adds an event at the tail.
    ///
    /// @param eventNumber the event's record number in the output
    /// @param incarnation the log incarnation of its record
    /// @param event the event
    /// @return whether it was added: `false` when the queue is full
    boolean add(final long eventNumber, final long incarnation, final MatchingEvent event) {
        if (added - taken >= limit) {
            return false;
        }
        int index = (int) (added % CHUNK_EVENTS);
        if (added / CHUNK_EVENTS == chunks.size()) {
            chunks.addLast(new UnsafeBuffer(BufferUtil.allocateDirectAligned(CHUNK_EVENTS * SLOT, 64)));
        }
        UnsafeBuffer chunk = chunks.getLast();
        int at = index * SLOT;
        chunk.putLong(at + NUMBER, eventNumber);
        chunk.putLong(at + INCARNATION, incarnation);
        chunk.putLong(at + ORDER_ID, event.orderId());
        chunk.putLong(at + FILL_PRICE, event.fillPrice());
        chunk.putLong(at + FILL_QUANTITY, event.fillQuantity());
        chunk.putLong(at + LEAVES, event.leavesQuantity());
        chunk.putLong(at + CUMULATIVE, event.cumulativeQuantity());
        chunk.putLong(at + EVENT_SEQ_NO, event.eventSeqNo());
        chunk.putLong(at + RECEIPT, event.receiptTimestampNs());
        chunk.putLong(at + EXECUTION, event.executionTimestampNs());
        chunk.putLong(at + FILL_ID, event.fillId());
        chunk.putInt(at + EVENT_TYPE, event.eventType());
        chunk.putInt(at + EXEC_TYPE, event.execType());
        chunk.putInt(at + REFUSED_COMMAND, event.refusedCommandType());
        chunk.putInt(at + REFUSAL_REASON, event.refusalReason());
        chunk.putInt(at + INSTRUMENT, event.instrumentId());
        chunk.putInt(at + SIDE, event.side());
        chunk.putInt(at + ACCOUNT, event.accountId());
        chunk.putByte(at + REPLACE_FILL, (byte) (event.isReplaceFill() ? 1 : 0));
        chunk.putInt(at + SESSION, event.sessionId());
        String clOrdId = event.clOrdId();
        int length = clOrdId == null ? 0 : Math.min(clOrdId.length(), CL_ORD_ID_MAX);
        chunk.putByte(at + CL_ORD_ID_LENGTH, (byte) length);
        for (int i = 0; i < length; i++) {
            chunk.putByte(at + CL_ORD_ID + i, (byte) clOrdId.charAt(i));
        }
        added++;
        return true;
    }

    /// Whether the queue holds no event.
    ///
    /// @return whether empty
    boolean isEmpty() {
        return added == taken;
    }

    /// The events held.
    ///
    /// @return the count
    long size() {
        return added - taken;
    }

    /// The record number of the event at the head. The queue must not be empty.
    ///
    /// @return the record number
    long headNumber() {
        return head().getLong(headOffset() + NUMBER);
    }

    /// Takes the event at the head into `into`. The queue must not be empty.
    ///
    /// @param into receives the event
    /// @param shardTag the high bits of the event's stream identity
    void take(final MutableMatchingEvent into, final long shardTag) {
        UnsafeBuffer chunk = head();
        int at = headOffset();
        int length = chunk.getByte(at + CL_ORD_ID_LENGTH);
        chunk.getBytes(at + CL_ORD_ID, text, 0, length);
        into.reset();
        into.eventType(chunk.getInt(at + EVENT_TYPE))
                .orderId(chunk.getLong(at + ORDER_ID))
                .execType(chunk.getInt(at + EXEC_TYPE))
                .fillPrice(chunk.getLong(at + FILL_PRICE))
                .fillQuantity(chunk.getLong(at + FILL_QUANTITY))
                .leavesQuantity(chunk.getLong(at + LEAVES))
                .cumulativeQuantity(chunk.getLong(at + CUMULATIVE))
                .eventSeqNo(chunk.getLong(at + EVENT_SEQ_NO))
                .receiptTimestampNs(chunk.getLong(at + RECEIPT))
                .executionTimestampNs(chunk.getLong(at + EXECUTION))
                .clOrdId(new String(text, 0, length, StandardCharsets.ISO_8859_1))
                .fillId(chunk.getLong(at + FILL_ID))
                .refusal(chunk.getInt(at + REFUSED_COMMAND), chunk.getInt(at + REFUSAL_REASON))
                .streamEventId(shardTag | chunk.getLong(at + NUMBER))
                .logIncarnation(chunk.getLong(at + INCARNATION))
                .replaceFill(chunk.getByte(at + REPLACE_FILL) != 0)
                .sessionId(chunk.getInt(at + SESSION))
                .attribution(chunk.getInt(at + INSTRUMENT), chunk.getInt(at + SIDE), chunk.getInt(at + ACCOUNT));
        drop();
    }

    /// Drops the event at the head. The queue must not be empty.
    void drop() {
        if (isEmpty()) {
            throw new IllegalStateException("no kept event");
        }
        taken++;
        if (taken == added) {
            clear();
        } else if (taken == CHUNK_EVENTS) {
            chunks.removeFirst();
            taken = 0;
            added -= CHUNK_EVENTS;
        }
    }

    /// Drops every event.
    void clear() {
        chunks.clear();
        added = 0;
        taken = 0;
    }

    private UnsafeBuffer head() {
        if (isEmpty()) {
            throw new IllegalStateException("no kept event");
        }
        return chunks.getFirst();
    }

    private int headOffset() {
        return (int) taken * SLOT;
    }
}
