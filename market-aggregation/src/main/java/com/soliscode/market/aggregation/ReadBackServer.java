/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.ReadBackProtocol.RecordId;
import com.soliscode.market.aggregation.ReadBackProtocol.Status;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;

/// T-0543 (ADR 056, section 4) — answers the gateways' requests ([ReadBackProtocol]): the replica's
/// heading, its state as of a fence, and a session's report tail.
///
/// An answer's body is assembled on the replica's applying thread, between two records, and sent
/// from this server's thread, in chunks, as a checkpoint's copy is. One request is answered at a
/// time. The endpoint is not authenticated, as a checkpoint's is not (ADR 055, "Not tested").
///
/// Thread safety: its own thread; [#close] from any.
final class ReadBackServer implements AutoCloseable {

    /// Runs a reader of the state on the replica's applying thread ([Replica#inspect]).
    @FunctionalInterface
    interface Inspector {
        /// Runs the reader between two records, and waits for it.
        ///
        /// @param reader reads the state; it must not keep it
        /// @param timeoutNanos how long to wait for the applying thread
        /// @return whether the reader ran
        boolean inspect(java.util.function.Consumer<OrderRecords> reader, long timeoutNanos);
    }

    private static final Logger LOG = LoggerFactory.getLogger(ReadBackServer.class);
    private static final long CONNECT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long OFFER_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long INSPECT_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final Aeron aeron;
    private final Inspector inspector;
    private final BooleanSupplier ready;
    private final Subscription requests;
    private final Thread thread;
    private final UnsafeBuffer out = new UnsafeBuffer(new byte[ReadBackProtocol.CHUNK_BYTES_OFFSET
            + ReadBackProtocol.CHUNK_LENGTH]);
    private volatile boolean stopped;
    private volatile long answered;

    /// Creates the server and starts its thread.
    ///
    /// @param aeronArg the replica's Aeron client
    /// @param endpoint where requests arrive: this host and a port
    /// @param inspectorArg runs a reader of the state on the applying thread
    /// @param readyArg whether the replica is ready
    ReadBackServer(final Aeron aeronArg, final String endpoint, final Inspector inspectorArg,
            final BooleanSupplier readyArg) {
        this.aeron = aeronArg;
        this.inspector = inspectorArg;
        this.ready = readyArg;
        this.requests = aeronArg.addSubscription(CheckpointCopy.channel(endpoint), ReadBackProtocol.STREAM_ID);
        this.thread = new Thread(this::run, "aggregation-read-back-server");
        thread.setDaemon(true);
        thread.start();
    }

    /// Requests answered since the start, whatever the status.
    ///
    /// @return the count
    long answered() {
        return answered;
    }

    private void run() {
        FragmentAssembler assembler = new FragmentAssembler((buffer, offset, length, header) -> {
            try {
                answer(buffer, offset, length);
            } catch (final RuntimeException e) {
                LOG.warn("A gateway's request was not answered", e);
            }
        });
        while (!stopped) {
            if (requests.poll(assembler, 1) == 0) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
        }
    }

    private void answer(final DirectBuffer buffer, final int offset, final int length) {
        if (length < ReadBackProtocol.ANSWER_CHANNEL_OFFSET + Integer.BYTES
                || buffer.getInt(offset + ReadBackProtocol.TYPE_OFFSET) != ReadBackProtocol.REQUEST) {
            return; // not a request of this venue: nothing names where to answer
        }
        String channel = buffer.getStringAscii(offset + ReadBackProtocol.ANSWER_CHANNEL_OFFSET);
        int stream = buffer.getInt(offset + ReadBackProtocol.ANSWER_STREAM_OFFSET);
        long correlation = buffer.getLong(offset + ReadBackProtocol.CORRELATION_OFFSET);
        int bodyAt = ReadBackProtocol.ANSWER_CHANNEL_OFFSET + Integer.BYTES + channel.length();
        try (ExclusivePublication to = aeron.addExclusivePublication(channel, stream)) {
            if (!connected(to)) {
                return;
            }
            Made made;
            if (buffer.getInt(offset + ReadBackProtocol.VERSION_OFFSET) != ReadBackProtocol.VERSION) {
                made = new Made(Status.OTHER_VERSION, null);
            } else {
                made = make(buffer.getInt(offset + ReadBackProtocol.ASK_OFFSET), body(buffer, offset + bodyAt,
                        length - bodyAt));
            }
            send(to, correlation, made);
            long count = answered + 1; // one writer, this thread
            answered = count;
        }
    }

    private static byte @Nullable [] body(final DirectBuffer buffer, final int offset, final int available) {
        if (available < Integer.BYTES) {
            return new byte[0];
        }
        int stated = buffer.getInt(offset);
        if (stated < 0 || stated > ReadBackProtocol.MAX_REQUEST_BODY || stated > available - Integer.BYTES) {
            return null;
        }
        byte[] bytes = new byte[stated];
        buffer.getBytes(offset + Integer.BYTES, bytes);
        return bytes;
    }

    /// What was made of a request: a status and, if it is [Status#OK], the answer's body.
    private record Made(Status status, byte @Nullable [] body) {
    }

    /// Makes an answer: reads the request, and has the applying thread assemble the body.
    private Made make(final int ask, final byte @Nullable [] request) {
        if (request == null) {
            return new Made(Status.BAD_REQUEST, null);
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(request))) {
            switch (ask) {
                case ReadBackProtocol.ASK_HEADING -> {
                    return inspected(state -> new Made(Status.OK, ReadBackProtocol.heading(state,
                            ready.getAsBoolean())));
                }
                case ReadBackProtocol.ASK_STATE -> {
                    int producerId = in.readInt();
                    List<RecordId> fences = ReadBackProtocol.readIds(in);
                    return inspected(state -> {
                        if (fences.size() != state.shardCount()) {
                            return new Made(Status.BAD_REQUEST, null);
                        }
                        if (!ReadBackProtocol.atFences(state, producerId, fences)) {
                            return new Made(Status.NOT_AT_FENCE, null);
                        }
                        return new Made(Status.OK, ReadBackProtocol.state(state, ready.getAsBoolean(), producerId));
                    });
                }
                case ReadBackProtocol.ASK_TAIL -> {
                    String sender = ReadBackProtocol.readText(in);
                    List<RecordId> places = ReadBackProtocol.readIds(in);
                    return inspected(state -> {
                        if (places.size() != state.shardCount()) {
                            return new Made(Status.BAD_REQUEST, null);
                        }
                        if (!ReadBackProtocol.reached(state, places)) {
                            return new Made(Status.BEHIND, null);
                        }
                        return new Made(Status.OK, ReadBackProtocol.tail(state, sender, places));
                    });
                }
                default -> {
                    return new Made(Status.BAD_REQUEST, null);
                }
            }
        } catch (final IOException e) {
            return new Made(Status.BAD_REQUEST, null);
        }
    }

    /// Has the applying thread make an answer between two records.
    private Made inspected(final java.util.function.Function<OrderRecords, Made> maker) {
        AtomicReference<@Nullable Made> made = new AtomicReference<>();
        boolean ran = inspector.inspect(state -> made.set(maker.apply(state)), INSPECT_NANOS);
        Made result = made.get();
        return ran && result != null ? result : new Made(Status.FAILED, null);
    }

    private void send(final ExclusivePublication to, final long correlation, final Made made) {
        byte[] body = made.body() == null ? new byte[0] : made.body();
        out.putInt(ReadBackProtocol.TYPE_OFFSET, ReadBackProtocol.ANSWER);
        out.putInt(ReadBackProtocol.VERSION_OFFSET, ReadBackProtocol.VERSION);
        out.putLong(ReadBackProtocol.CORRELATION_OFFSET, correlation);
        out.putInt(ReadBackProtocol.STATUS_OFFSET, made.status().code());
        out.putLong(ReadBackProtocol.TOTAL_OFFSET, body.length);
        int sent = 0;
        do {
            int chunk = Math.min(ReadBackProtocol.CHUNK_LENGTH, body.length - sent);
            out.putLong(ReadBackProtocol.CHUNK_OFFSET_OFFSET, sent);
            out.putInt(ReadBackProtocol.CHUNK_LENGTH_OFFSET, chunk);
            out.putBytes(ReadBackProtocol.CHUNK_BYTES_OFFSET, body, sent, chunk);
            if (!offer(to, ReadBackProtocol.CHUNK_BYTES_OFFSET + chunk)) {
                return; // the gateway stopped taking it: it asks again
            }
            sent += chunk;
        } while (sent < body.length);
    }

    /// Waits for the requester to be connected to its answer.
    private boolean connected(final ExclusivePublication to) {
        long deadline = System.nanoTime() + CONNECT_NANOS;
        while (!to.isConnected() && !stopped && System.nanoTime() - deadline < 0) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return to.isConnected();
    }

    private boolean offer(final ExclusivePublication to, final int length) {
        long deadline = System.nanoTime() + OFFER_NANOS;
        while (to.offer(out, 0, length) < 0) {
            if (stopped || System.nanoTime() - deadline > 0) {
                return false;
            }
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(100));
        }
        return true;
    }

    @Override
    public void close() {
        stopped = true;
        try {
            thread.join(TimeUnit.SECONDS.toMillis(5));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        requests.close();
    }
}
