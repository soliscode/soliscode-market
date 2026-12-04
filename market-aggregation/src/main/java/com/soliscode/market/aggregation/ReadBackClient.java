/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.aggregation.ReadBackProtocol.Answer;
import com.soliscode.market.aggregation.ReadBackProtocol.Heading;
import com.soliscode.market.aggregation.ReadBackProtocol.RecordId;
import com.soliscode.market.aggregation.ReadBackProtocol.State;
import com.soliscode.market.aggregation.ReadBackProtocol.Status;
import com.soliscode.market.aggregation.ReadBackProtocol.TailReport;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;

/// T-0543 (ADR 056, section 4) — a gateway's client of one aggregation replica: it asks for the
/// replica's heading, for its state as of a fence, and for a session's report tail
/// ([ReadBackProtocol]), and waits for each answer.
///
/// No gateway uses it yet: a gateway reads its state back in T-0513. The build's tests ask a
/// replica through it.
///
/// Thread safety: one thread at a time; a request blocks its caller until the answer is whole or
/// the time allowed has passed.
public final class ReadBackClient implements AutoCloseable {

    /// The stream of the answers.
    private static final int ANSWER_STREAM = 4213;
    private static final long CONNECT_NANOS = TimeUnit.SECONDS.toNanos(5);
    /// The largest answer that is taken: a larger one is not an answer of this venue.
    private static final long MAX_BODY = Integer.MAX_VALUE - 8;

    private final Aeron aeron;
    private final String replica;
    private final Subscription answers;
    private final String answerChannel;
    private final UnsafeBuffer request = new UnsafeBuffer(new byte[ReadBackProtocol.ANSWER_CHANNEL_OFFSET + 512
            + ReadBackProtocol.MAX_REQUEST_BODY]);
    private long correlation = System.nanoTime();

    /// Creates the client.
    ///
    /// @param aeronArg the gateway's Aeron client
    /// @param replicaEndpoint the replica's gateway endpoint (`host:port`)
    /// @param answerHost this host, as the replica reaches it: the answers arrive on a port of it
    ///        that the media driver chooses
    public ReadBackClient(final Aeron aeronArg, final String replicaEndpoint, final String answerHost) {
        this.aeron = aeronArg;
        this.replica = replicaEndpoint;
        this.answers = aeronArg.addSubscription(CheckpointCopy.channel(answerHost + ":0"), ANSWER_STREAM);
        long deadline = System.nanoTime() + CONNECT_NANOS;
        String resolved = answers.tryResolveChannelEndpointPort();
        while (resolved == null && System.nanoTime() - deadline < 0) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            resolved = answers.tryResolveChannelEndpointPort();
        }
        if (resolved == null) {
            answers.close();
            throw new IllegalStateException("the media driver did not bind the answers' endpoint on " + answerHost);
        }
        this.answerChannel = resolved;
    }

    /// Asks the replica for its heading: whether it is ready and complete, and where it is.
    ///
    /// @param timeoutNanos how long to wait for the answer
    /// @return the answer
    public Answer<Heading> heading(final long timeoutNanos) {
        return ask(ReadBackProtocol.ASK_HEADING, new byte[0], timeoutNanos, ReadBackProtocol::readHeading);
    }

    /// Asks the replica for its state as of a fence: everything of a producer, once the fence
    /// records named are the producer's latest that the replica has applied in every shard.
    ///
    /// @param producerId the gateway's producer id
    /// @param fences the gateway's fence record in each shard, by its identity
    /// @param timeoutNanos how long to wait for the answer
    /// @return the answer; [Status#NOT_AT_FENCE] while the replica is not at those records
    public Answer<State> state(final int producerId, final List<RecordId> fences, final long timeoutNanos) {
        return ask(ReadBackProtocol.ASK_STATE, ReadBackProtocol.stateRequest(producerId, fences), timeoutNanos,
                ReadBackProtocol::readState);
    }

    /// Asks the replica for a session's report tail as of the gateway's places: in each shard, the
    /// reports of the tail up to the gateway's place there.
    ///
    /// @param senderCompId the session's `SenderCompID`
    /// @param places the gateway's place in each shard, by its identity; [RecordId#NONE] for a
    ///        shard of which it has read nothing
    /// @param timeoutNanos how long to wait for the answer
    /// @return the answer; [Status#BEHIND] while the replica has not reached those places
    public Answer<List<TailReport>> tail(final String senderCompId, final List<RecordId> places,
            final long timeoutNanos) {
        return ask(ReadBackProtocol.ASK_TAIL, ReadBackProtocol.tailRequest(senderCompId, places), timeoutNanos,
                ReadBackProtocol::readTail);
    }

    private <T> Answer<T> ask(final int what, final byte[] body, final long timeoutNanos,
            final Function<byte[], T> reader) {
        long deadline = System.nanoTime() + timeoutNanos;
        long id = ++correlation;
        request.putInt(ReadBackProtocol.TYPE_OFFSET, ReadBackProtocol.REQUEST);
        request.putInt(ReadBackProtocol.VERSION_OFFSET, ReadBackProtocol.VERSION);
        request.putLong(ReadBackProtocol.CORRELATION_OFFSET, id);
        request.putInt(ReadBackProtocol.ASK_OFFSET, what);
        request.putInt(ReadBackProtocol.ANSWER_STREAM_OFFSET, ANSWER_STREAM);
        int at = ReadBackProtocol.ANSWER_CHANNEL_OFFSET
                + request.putStringAscii(ReadBackProtocol.ANSWER_CHANNEL_OFFSET, answerChannel);
        request.putInt(at, body.length);
        request.putBytes(at + Integer.BYTES, body);
        int length = at + Integer.BYTES + body.length;
        try (ExclusivePublication to = aeron.addExclusivePublication(CheckpointCopy.channel(replica),
                ReadBackProtocol.STREAM_ID)) {
            while (to.offer(request, 0, length) < 0) {
                if (System.nanoTime() - deadline > 0) {
                    return new Answer<>(Status.NO_ANSWER, null);
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
        }
        Receiving receiving = new Receiving();
        FragmentAssembler assembler = new FragmentAssembler((buffer, offset, size, header) -> {
            if (size >= ReadBackProtocol.CHUNK_BYTES_OFFSET
                    && buffer.getInt(offset + ReadBackProtocol.TYPE_OFFSET) == ReadBackProtocol.ANSWER
                    && buffer.getLong(offset + ReadBackProtocol.CORRELATION_OFFSET) == id) {
                receiving.take(buffer, offset, size);
            }
        });
        while (!receiving.done) {
            if (answers.poll(assembler, 16) == 0) {
                if (System.nanoTime() - deadline > 0) {
                    return new Answer<>(Status.NO_ANSWER, null);
                }
                LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(200));
            }
        }
        if (receiving.status != Status.OK) {
            return new Answer<>(receiving.status, null);
        }
        return new Answer<>(Status.OK, reader.apply(receiving.body));
    }

    /// One answer as its messages arrive: in order, each where the last one ended.
    static final class Receiving {
        private Status status = Status.NO_ANSWER;
        private byte[] body = new byte[0];
        private int received;
        private boolean done;

        Receiving() {
        }

        /// How the replica answered; [Status#FAILED] if a message was out of its place.
        Status status() {
            return status;
        }

        /// The answer's body, whole once [#done].
        byte[] body() {
            return body;
        }

        /// Whether the answer has ended: it is whole, or it is not an answer with a body.
        boolean done() {
            return done;
        }

        /// Takes one message of the answer.
        void take(final org.agrona.DirectBuffer buffer, final int offset, final int size) {
            if (done) {
                return;
            }
            status = Status.of(buffer.getInt(offset + ReadBackProtocol.STATUS_OFFSET));
            long total = buffer.getLong(offset + ReadBackProtocol.TOTAL_OFFSET);
            long chunkOffset = buffer.getLong(offset + ReadBackProtocol.CHUNK_OFFSET_OFFSET);
            int chunk = buffer.getInt(offset + ReadBackProtocol.CHUNK_LENGTH_OFFSET);
            if (status == Status.OK && !inPlace(total, chunkOffset, chunk, size)) {
                status = Status.FAILED; // a message out of its place: the answer is not whole
            }
            if (status != Status.OK) {
                done = true;
                return;
            }
            if (received == 0) {
                body = new byte[(int) total];
            }
            buffer.getBytes(offset + ReadBackProtocol.CHUNK_BYTES_OFFSET, body, received, chunk);
            received += chunk;
            done = received == total;
        }

        private boolean inPlace(final long total, final long chunkOffset, final int chunk, final int size) {
            boolean sized = total >= 0 && total <= MAX_BODY && chunk >= 0
                    && chunk <= size - ReadBackProtocol.CHUNK_BYTES_OFFSET;
            return sized && chunkOffset == received && chunkOffset + chunk <= total;
        }
    }

    @Override
    public void close() {
        answers.close();
    }
}
