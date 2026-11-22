/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/// One session's queue of over-limit messages, in arrival order (Feature 027 Rules RL-14, RL-15).
///
/// A ring of pre-allocated slots, each holding a copy of one inbound message of at most
/// [#SLOT_BYTES] bytes, with its packed `MsgType`, weight and arrival time on `System.nanoTime()`
/// (for expiry, the wait metric, and the released order's time of receipt), and the protocol it came
/// on with its FIXP sequence number (Feature 042 design §4.3). The ring is
/// sized at logon and grows, once, when a runtime change raises the bound above it
/// ([#ensureCapacity]); it never shrinks. Queueing copies bytes into a slot and allocates nothing.
///
/// Single-threaded: used only from the session layer's poller thread.
public final class ThrottleQueue {

    /// The largest message the queue holds, in bytes.
    public static final int SLOT_BYTES = 2048;

    private UnsafeBuffer[] slots;
    private int[] lengths;
    private long[] messageTypes;
    private double[] weights;
    private long[] arrivalNanos;
    private OrderEntryProtocol[] protocols;
    private long[] seqNums;
    private int head;
    private int size;
    /// The size, published for the queue-depth gauge, which other threads read.
    private volatile int publishedSize;

    /// Creates an empty queue with room for `capacity` messages.
    ///
    /// @param capacity the number of slots, at least 1
    public ThrottleQueue(final int capacity) {
        int n = Math.max(1, capacity);
        slots = newSlots(n);
        lengths = new int[n];
        messageTypes = new long[n];
        weights = new double[n];
        arrivalNanos = new long[n];
        protocols = new OrderEntryProtocol[n];
        seqNums = new long[n];
    }

    /// Returns whether the queue holds no message.
    ///
    /// @return whether it is empty
    public boolean isEmpty() {
        return size == 0;
    }

    /// Returns the number of messages queued.
    ///
    /// @return the count
    public int size() {
        return size;
    }

    /// Returns the number of messages queued, safe from any thread (it may be a moment old).
    ///
    /// @return the count
    public int publishedSize() {
        return publishedSize;
    }

    /// Returns the number of slots.
    ///
    /// @return the count
    public int slotCount() {
        return slots.length;
    }

    /// Grows the ring to at least `capacity` slots, keeping its messages in order. Does nothing
    /// if it is already as large.
    ///
    /// @param capacity the number of slots wanted
    public void ensureCapacity(final int capacity) {
        if (capacity <= slots.length) {
            return;
        }
        UnsafeBuffer[] newSlots = newSlots(capacity);
        int[] newLengths = new int[capacity];
        long[] newTypes = new long[capacity];
        double[] newWeights = new double[capacity];
        long[] newArrival = new long[capacity];
        OrderEntryProtocol[] newProtocols = new OrderEntryProtocol[capacity];
        long[] newSeqNums = new long[capacity];
        for (int i = 0; i < size; i++) {
            int from = (head + i) % slots.length;
            newSlots[i].putBytes(0, slots[from], 0, lengths[from]);
            newLengths[i] = lengths[from];
            newTypes[i] = messageTypes[from];
            newWeights[i] = weights[from];
            newArrival[i] = arrivalNanos[from];
            newProtocols[i] = protocols[from];
            newSeqNums[i] = seqNums[from];
        }
        slots = newSlots;
        lengths = newLengths;
        messageTypes = newTypes;
        weights = newWeights;
        arrivalNanos = newArrival;
        protocols = newProtocols;
        seqNums = newSeqNums;
        head = 0;
    }

    /// Copies a message to the tail of the queue. The caller has checked the length bound, the
    /// slot size and the ring's room.
    ///
    /// @param buffer the message's buffer
    /// @param offset its offset
    /// @param length its length, at most [#SLOT_BYTES]
    /// @param messageType its packed `MsgType`
    /// @param weight its weight
    /// @param nanos its arrival on `System.nanoTime()`
    public void add(final DirectBuffer buffer, final int offset, final int length, final long messageType,
                    final double weight, final long nanos) {
        add(OrderEntryProtocol.FIX, buffer, offset, length, messageType, QueuedRequest.NO_SEQ_NUM, weight, nanos);
    }

    /// Copies a request's frame to the tail of the queue, with its protocol and FIXP number. The
    /// caller has checked the length bound, the slot size and the ring's room.
    ///
    /// @param request the request, its length at most [#SLOT_BYTES]
    /// @param weight its weight
    /// @param nanos its arrival on `System.nanoTime()`
    public void add(final QueuedRequest request, final double weight, final long nanos) {
        add(request.protocol(), request.buffer(), request.offset(), request.length(), request.messageType(),
                request.seqNum(), weight, nanos);
    }

    private void add(final OrderEntryProtocol protocol, final DirectBuffer buffer, final int offset,
                     final int length, final long messageType, final long seqNum, final double weight,
                     final long nanos) {
        if (length > SLOT_BYTES || size == slots.length) {
            throw new IllegalStateException("throttle queue slot unavailable: length=" + length + " size=" + size);
        }
        int tail = (head + size) % slots.length;
        slots[tail].putBytes(0, buffer, offset, length);
        lengths[tail] = length;
        messageTypes[tail] = messageType;
        weights[tail] = weight;
        arrivalNanos[tail] = nanos;
        protocols[tail] = protocol;
        seqNums[tail] = seqNum;
        size++;
        publishedSize = size;
    }

    /// Returns the buffer holding the head message, valid until it is removed.
    ///
    /// @return the buffer, the message at offset 0
    public DirectBuffer headBuffer() {
        return slots[head];
    }

    /// Returns the head message's length.
    ///
    /// @return the length
    public int headLength() {
        return lengths[head];
    }

    /// Returns the head message's packed `MsgType`.
    ///
    /// @return the type
    public long headMessageType() {
        return messageTypes[head];
    }

    /// Returns the head message's weight.
    ///
    /// @return the weight
    public double headWeight() {
        return weights[head];
    }

    /// Returns the head message's FIXP sequence number.
    ///
    /// @return the number, or [QueuedRequest#NO_SEQ_NUM] for a FIX message
    public long headSeqNum() {
        return seqNums[head];
    }

    /// Returns the FIXP number of the oldest message queued with a number above `seqNum`. A
    /// session's numbers are queued in increasing order, so the scan stops at the first one above.
    ///
    /// @param seqNum the number
    /// @return the oldest queued number above it, or [QueuedRequest#NO_SEQ_NUM] when there is none
    public long seqNumAbove(final long seqNum) {
        for (int i = 0; i < size; i++) {
            long queued = seqNums[(head + i) % slots.length];
            if (queued > seqNum) {
                return queued;
            }
        }
        return QueuedRequest.NO_SEQ_NUM;
    }

    /// Returns the head message's arrival on `System.nanoTime()`.
    ///
    /// @return the time
    public long headArrivalNanos() {
        return arrivalNanos[head];
    }

    /// Fills `into` with the head message: its frame (in the slot, at offset 0), protocol, `MsgType`
    /// and FIXP number. The frame stays readable as [#removeHead] says.
    ///
    /// @param into the request to fill
    /// @return `into`
    public QueuedRequest head(final QueuedRequest into) {
        return into.set(protocols[head], slots[head], 0, lengths[head], messageTypes[head], seqNums[head]);
    }

    /// Removes the head message. Its slot's bytes stay readable until the slot is reused, so a
    /// caller may remove the head and then process it, as long as it queues nothing meanwhile.
    public void removeHead() {
        if (size == 0) {
            throw new IllegalStateException("throttle queue is empty");
        }
        head = (head + 1) % slots.length;
        size--;
        publishedSize = size;
    }

    /// Removes every message.
    public void clear() {
        head = 0;
        size = 0;
        publishedSize = 0;
    }

    private static UnsafeBuffer[] newSlots(final int n) {
        UnsafeBuffer[] s = new UnsafeBuffer[n];
        for (int i = 0; i < n; i++) {
            s[i] = new UnsafeBuffer(new byte[SLOT_BYTES]);
        }
        return s;
    }
}
