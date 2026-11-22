/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.marketdata;

import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;

import org.agrona.DirectBuffer;

import com.soliscode.market.marketdata.sbe.v1.generated.MessageHeaderDecoder;

import io.aeron.Aeron;
import io.aeron.Subscription;

/// T-0266 — a listener on one line (A or B) of one shard's SBE live channel, keeping the sequence
/// number of every message in arrival order: a line that continues through its publisher's
/// failover has each number once, every one the last plus one ([#gaps], [#repeats]).
///
/// Every message of the feed's schema starts its body with its sequence number.
public final class SbeLineListener implements AutoCloseable {

    private final Subscription subscription;
    private final List<Long> seqNums = new CopyOnWriteArrayList<>();
    private volatile boolean running = true;

    /// Subscribes to a line.
    ///
    /// @param aeron the client
    /// @param channel the line's channel
    /// @param streamId its stream id
    public SbeLineListener(final Aeron aeron, final String channel, final int streamId) {
        this.subscription = aeron.addSubscription(channel, streamId);
        Thread poller = new Thread(this::poll, "sbe-line-" + streamId);
        poller.setDaemon(true);
        poller.start();
    }

    private void poll() {
        while (running) {
            int fragments = subscription.poll(this::onFragment, 64);
            if (fragments == 0) {
                LockSupport.parkNanos(500_000L);
            }
        }
    }

    private void onFragment(final DirectBuffer buffer, final int offset, final int length,
            final io.aeron.logbuffer.Header header) {
        seqNums.add(buffer.getLong(offset + MessageHeaderDecoder.ENCODED_LENGTH, ByteOrder.LITTLE_ENDIAN));
    }

    /// The sequence numbers received, in order.
    ///
    /// @return the numbers
    public List<Long> seqNums() {
        return List.copyOf(seqNums);
    }

    /// The last sequence number received.
    ///
    /// @return the number, or 0 if none
    public long last() {
        List<Long> all = seqNums;
        return all.isEmpty() ? 0L : all.get(all.size() - 1);
    }

    /// Places where a number was more than one past the one before.
    ///
    /// @return the count
    public int gaps() {
        List<Long> all = seqNums();
        int gaps = 0;
        for (int i = 1; i < all.size(); i++) {
            if (all.get(i) > all.get(i - 1) + 1) {
                gaps++;
            }
        }
        return gaps;
    }

    /// Places where a number was not above the one before.
    ///
    /// @return the count
    public int repeats() {
        List<Long> all = seqNums();
        int repeats = 0;
        for (int i = 1; i < all.size(); i++) {
            if (all.get(i) <= all.get(i - 1)) {
                repeats++;
            }
        }
        return repeats;
    }

    @Override
    public void close() {
        running = false;
        subscription.close();
    }
}
