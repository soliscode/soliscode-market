/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.admin;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.Aeron;
import io.aeron.FragmentAssembler;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.logbuffer.Header;

/// T-0092 — the `AERON` mode of the admin broadcast channel: across hosts (Topology C and D),
/// where the processes share no file system for the Chronicle queue.
///
/// The Chronicle channel gives every reader the whole history: a reader tails the queue from
/// its start, so a process that starts after the admin process has published (the market's
/// `MARKET_STATE_OPEN`, a configuration change) applies those records too. Aeron keeps no
/// history, so this channel keeps it in the writer and serves it on request:
///
///   - **Broadcast** (writer → readers, one channel, multi-destination where there are several
///     readers): each record goes out as `[epoch][index][record]`. The index counts the
///     writer's records from 1; the epoch is drawn when the writer starts.
///   - **Requests** (readers → writer): `[from]`, "send me every record after `from`". A reader
///     asks for the whole history (`from` = 0) as soon as it reaches the writer, and again from
///     the last record it applied whenever it sees a gap.
///   - **Registration** (T-0266): until the broadcast reaches it, a reader sends
///     `[0][endpoint length][endpoint]` once a second; a multi-destination writer adds the
///     endpoint to its destinations, so that a process the writer was not started with (a
///     market-data process added by a scale-up) receives the broadcast and its history.
///
/// A reader applies a record only if it is the next one (`index` = last applied + 1) of the
/// writer's epoch, and drops a record it already has. So each reader applies every record of
/// the writer's history exactly once and in order, as a Chronicle reader does, whether it
/// started before the writer, after it, or missed records while it was slow.
///
/// The writer's history is in memory: a writer that restarts starts a new epoch, and readers
/// apply its records from 1 again. (The Chronicle channel is the durable one.)
///
/// Threading: [Writer#publish] may be called from several threads; the writer answers requests
/// on its own daemon thread. A [Reader] is polled from one thread.
final class AeronAdminBroadcast {

    private static final Logger LOG = LoggerFactory.getLogger(AeronAdminBroadcast.class);
    private static final int HEADER_BYTES = 2 * Long.BYTES;
    private static final long BACK_OFF_NANOS = TimeUnit.MICROSECONDS.toNanos(50);
    private static final long REQUEST_RETRY_NANOS = TimeUnit.SECONDS.toNanos(1);

    private AeronAdminBroadcast() {
    }

    /// Whether an offer's result ends the attempts to send a record: it was sent, or it never can be
    /// (no reader connected, the publication closed or at its maximum position). Back-pressure and an
    /// admin action are retried.
    ///
    /// @param offerResult what [Publication#offer] returned
    /// @return `true` when the record is not offered again
    static boolean settled(final long offerResult) {
        return offerResult > 0 || offerResult == Publication.NOT_CONNECTED || offerResult == Publication.CLOSED
                || offerResult == Publication.MAX_POSITION_EXCEEDED;
    }

    /// The writer: the `admin-active` process.
    static final class Writer implements AdminBroadcastChannel.Backend {

        private final Publication broadcast;
        private final Subscription requests;
        private final long sendTimeoutNanos;
        private final long epoch = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        private final List<byte[]> history = new ArrayList<>();
        private final UnsafeBuffer out =
                new UnsafeBuffer(new byte[HEADER_BYTES + AdminBroadcastFrame.MAX_RECORD_BYTES]);
        private final FragmentAssembler requestAssembler = new FragmentAssembler(this::onRequest);
        private final Thread answering;
        private final boolean multiDestination;
        private final Set<String> destinations = new HashSet<>();
        private volatile boolean closed;

        Writer(final Aeron aeron, final String broadcastChannel, final int broadcastStreamId,
                final List<String> broadcastDestinations, final String requestChannel, final int requestStreamId,
                final long sendTimeoutMillis) {
            this.broadcast = aeron.addPublication(broadcastChannel, broadcastStreamId);
            this.multiDestination = broadcastChannel.contains("control-mode=manual");
            for (final String destination : broadcastDestinations) {
                broadcast.addDestination(destination);
                destinations.add(destination);
            }
            this.requests = aeron.addSubscription(requestChannel, requestStreamId);
            this.sendTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(sendTimeoutMillis);
            this.answering = new Thread(this::answerRequests, "admin-broadcast-replay");
            this.answering.setDaemon(true);
            this.answering.start();
        }

        @Override
        public long publish(final byte[] bytes, final int offset, final int length) {
            byte[] record = new byte[length];
            System.arraycopy(bytes, offset, record, 0, length);
            synchronized (this) {
                history.add(record);
                long index = history.size();
                // Readers not connected yet get it from the history when they ask for it.
                send(index, record);
                return index;
            }
        }

        /// Sends one record; under this writer's lock.
        private void send(final long index, final byte[] record) {
            out.putLong(0, epoch);
            out.putLong(Long.BYTES, index);
            out.putBytes(HEADER_BYTES, record);
            long deadline = System.nanoTime() + sendTimeoutNanos;
            while (!closed && !offered(index, HEADER_BYTES + record.length, deadline)) {
                LockSupport.parkNanos(BACK_OFF_NANOS);
            }
        }

        /// Offers the record in `out` once.
        ///
        /// @return `true` when this record is done with: sent, not sendable, or (back-pressure past
        ///     the deadline) given up
        private boolean offered(final long index, final int length, final long deadline) {
            if (settled(broadcast.offer(out, 0, length))) {
                return true;
            }
            if (System.nanoTime() - deadline > 0) {
                // A slow reader finds the gap and asks again.
                LOG.warn("Admin broadcast: record {} not sent within the send timeout (back-pressure)", index);
                return true;
            }
            return false;
        }

        private void answerRequests() {
            while (!closed) {
                try {
                    if (requests.poll(requestAssembler, 10) == 0) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                    }
                } catch (final RuntimeException e) {
                    if (!closed) {
                        LOG.warn("Admin broadcast: answering a replay request failed", e);
                    }
                }
            }
        }

        private void onRequest(final DirectBuffer buffer, final int offset, final int length, final Header header) {
            long from = buffer.getLong(offset);
            synchronized (this) {
                if (length > Long.BYTES && multiDestination) {
                    String endpoint = buffer.getStringAscii(offset + Long.BYTES);
                    if (destinations.add(endpoint)) {
                        broadcast.addDestination(endpoint);
                        LOG.info("Admin broadcast: reader {} added", endpoint);
                    }
                }
                LOG.info("Admin broadcast: replaying records {} to {} (epoch {})", from + 1, history.size(), epoch);
                for (long index = Math.max(0, from) + 1; index <= history.size() && !closed; index++) {
                    send(index, history.get((int) index - 1));
                }
            }
        }

        @Override
        public boolean poll(final Consumer<AdminBroadcastFrame.Decoded> handler) {
            return false;
        }

        @Override
        public void close() {
            closed = true;
            try {
                answering.join(TimeUnit.SECONDS.toMillis(5));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            synchronized (this) {
                broadcast.close();
            }
            requests.close();
        }
    }

    /// A reader: every other role process.
    static final class Reader implements AdminBroadcastChannel.Backend {

        private final Subscription broadcast;
        private final Publication requests;
        private final FragmentAssembler assembler = new FragmentAssembler(this::onRecord);
        private final UnsafeBuffer request = new UnsafeBuffer(new byte[Long.BYTES]);
        private final UnsafeBuffer registration;
        private final int registrationLength;
        private long registeredAt = Long.MIN_VALUE;
        private boolean registeredOnce;
        private final byte[] scratch = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        private long epoch;
        private long lastApplied;
        private long requestedAt = Long.MIN_VALUE;
        private boolean asked;
        private @Nullable Consumer<AdminBroadcastFrame.Decoded> handler;

        Reader(final Aeron aeron, final String broadcastChannel, final int broadcastStreamId,
                final String requestChannel, final int requestStreamId) {
            this.broadcast = aeron.addSubscription(broadcastChannel, broadcastStreamId);
            this.requests = aeron.addPublication(requestChannel, requestStreamId);
            this.registration = new UnsafeBuffer(new byte[Long.BYTES + Integer.BYTES + broadcastChannel.length()]);
            registration.putLong(0, 0L);
            this.registrationLength = Long.BYTES + registration.putStringAscii(Long.BYTES, broadcastChannel);
        }

        @Override
        public long publish(final byte[] bytes, final int offset, final int length) {
            throw new UnsupportedOperationException("an admin broadcast reader does not publish");
        }

        @Override
        public boolean poll(final Consumer<AdminBroadcastFrame.Decoded> handlerArg) {
            if (!asked && broadcast.isConnected()) {
                // The whole history, once the writer's broadcast reaches this reader (so that the
                // replay does too) and the writer can be asked.
                asked = ask(0L);
            } else if (!broadcast.isConnected()) {
                // T-0266: not reached yet: perhaps the writer does not know this reader.
                long now = System.nanoTime();
                if ((!registeredOnce || now - registeredAt > REQUEST_RETRY_NANOS)
                        && requests.offer(registration, 0, registrationLength) > 0) {
                    registeredOnce = true;
                    registeredAt = now;
                }
            }
            handler = handlerArg;
            try {
                return broadcast.poll(assembler, 1) > 0;
            } finally {
                handler = null;
            }
        }

        /// How many records of the writer's current epoch this reader has applied; for tests.
        long lastApplied() {
            return lastApplied;
        }

        /// Applies one broadcast fragment `[epoch][index][record]`; package-private for tests.
        void onRecord(final DirectBuffer buffer, final int offset, final int length, final Header header) {
            long recordEpoch = buffer.getLong(offset);
            long index = buffer.getLong(offset + Long.BYTES);
            if (recordEpoch != epoch) {
                // A writer we have not heard from (the first, or one that restarted): its records
                // are applied from 1.
                LOG.info("Admin broadcast: writer epoch {} (was {})", recordEpoch, epoch);
                epoch = recordEpoch;
                lastApplied = 0;
            }
            if (index <= lastApplied) {
                return;
            }
            if (index > lastApplied + 1) {
                // A gap: records before this one have not reached us. Ask for them, at most once a second.
                long now = System.nanoTime();
                if (now - requestedAt > REQUEST_RETRY_NANOS && ask(lastApplied)) {
                    requestedAt = now;
                }
                return;
            }
            int recordLength = length - HEADER_BYTES;
            buffer.getBytes(offset + HEADER_BYTES, scratch, 0, recordLength);
            lastApplied = index;
            Consumer<AdminBroadcastFrame.Decoded> apply = handler;
            if (apply != null) {
                apply.accept(AdminBroadcastFrame.decode(scratch, 0, recordLength));
            }
        }

        private boolean ask(final long from) {
            request.putLong(0, from);
            return requests.offer(request, 0, Long.BYTES) > 0;
        }

        @Override
        public void close() {
            broadcast.close();
            requests.close();
        }
    }
}
