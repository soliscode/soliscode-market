/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.aeron;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.Transport;

import io.aeron.Aeron;
import io.aeron.FragmentAssembler;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.logbuffer.Header;

/// T-0092 — a cross-host [Transport] over Aeron: the `AERON` mode of the matching channel, for
/// topologies whose processes do not share a file system (Topology C and D). It is the Aeron
/// sibling of `ChronicleQueueTransport` / `ChronicleQueueTransportMatchingSide`: the same two
/// directions, each on its own Aeron channel and stream:
///
/// ```
/// commands   session → matching   (the session side publishes, the matching side subscribes)
/// events     matching → session   (the matching side publishes, the session side subscribes)
/// ```
///
/// [#sessionSide] and [#matchingSide] give the two views. As with the Chronicle pair, the matching
/// side is typed `Transport<C, E>` but sends events and polls commands (the bean contract of
/// `matchingSideTransport`, which `InstrumentRouter` relies on).
///
/// **Delivery.** Aeron is not durable: a message offered while no subscriber is connected, or
/// while the subscriber cannot keep up for longer than the send timeout, is not delivered, and
/// [#send] returns `false` (the caller's "queue full" handling applies). Durability is the
/// sequencer's command log and the matching event log, as in every topology.
///
/// **Threading.** As `InProcessTransport`: [#send] may be called from several threads (each
/// message is encoded and offered under one lock, so they reach the publication whole and in
/// the order the calls complete); [#poll] and [#drain] from one thread. The message [#poll]
/// returns is decoded into this transport's buffer and is valid until the next [#poll].
///
/// @param <O> the type this view sends
/// @param <I> the type this view receives
public final class AeronTransport<O, I> implements Transport<O, I> {

    /// The encode and decode buffer size: the SBE envelope of `SbeCodec`, as for Chronicle.
    public static final int DEFAULT_BUFFER_BYTES = 2048;

    private static final long BACK_OFF_NANOS = TimeUnit.MICROSECONDS.toNanos(50);

    /// Encodes one outbound message into a buffer, from offset 0.
    @FunctionalInterface
    interface Encoder<T> {
        int encode(T message, ByteBuffer buffer);
    }

    /// Decodes one inbound message from a buffer, from offset 0.
    @FunctionalInterface
    interface Decoder<T> {
        T decode(ByteBuffer buffer);
    }

    private final Publication publication;
    private final Subscription subscription;
    private final Encoder<O> encoder;
    private final Decoder<I> decoder;
    private final long sendTimeoutNanos;
    private final Object sendLock = new Object();
    private final ByteBuffer encodeBuffer;
    private final UnsafeBuffer encodeView;
    private final ByteBuffer decodeBuffer;
    private final FragmentAssembler assembler;
    private @Nullable I received;
    private volatile boolean closed;

    private AeronTransport(final Publication publicationArg, final Subscription subscriptionArg,
            final Encoder<O> encoderArg, final Decoder<I> decoderArg, final long sendTimeoutNanosArg,
            final int bufferBytes) {
        this.publication = publicationArg;
        this.subscription = subscriptionArg;
        this.encoder = encoderArg;
        this.decoder = decoderArg;
        this.sendTimeoutNanos = sendTimeoutNanosArg;
        this.encodeBuffer = ByteBuffer.allocate(bufferBytes);
        this.encodeView = new UnsafeBuffer(encodeBuffer);
        this.decodeBuffer = ByteBuffer.allocate(bufferBytes);
        this.assembler = new FragmentAssembler(this::onMessage);
    }

    /// The session side: publishes commands on `commands`, subscribes to events on `events`.
    ///
    /// @param <C> command type
    /// @param <E> event type
    /// @param aeron a connected Aeron client
    /// @param codec the command/event codec
    /// @param commands the commands' channel and stream
    /// @param events the events' channel and stream
    /// @param sendTimeoutMillis how long [#send] waits for a subscriber or for back-pressure to clear
    /// @return the session-side transport
    public static <C, E> AeronTransport<C, E> sessionSide(final Aeron aeron, final Codec<C, E> codec,
            final Endpoint commands, final Endpoint events, final long sendTimeoutMillis) {
        return new AeronTransport<>(
                publication(aeron, commands),
                aeron.addSubscription(events.channel(), events.streamId()),
                (command, buffer) -> codec.encode(command, buffer, 0),
                buffer -> codec.decode(buffer, 0),
                TimeUnit.MILLISECONDS.toNanos(sendTimeoutMillis), DEFAULT_BUFFER_BYTES);
    }

    /// The matching side: subscribes to commands on `commands`, publishes events on `events`.
    /// Typed as the session side is, and sends events and polls commands (see the class comment).
    ///
    /// @param <C> command type
    /// @param <E> event type
    /// @param aeron a connected Aeron client
    /// @param codec the command/event codec
    /// @param commands the commands' channel and stream
    /// @param events the events' channel and stream
    /// @param sendTimeoutMillis how long [#send] waits for a subscriber or for back-pressure to clear
    /// @return the matching-side transport
    @SuppressWarnings("unchecked")
    public static <C, E> AeronTransport<C, E> matchingSide(final Aeron aeron, final Codec<C, E> codec,
            final Endpoint commands, final Endpoint events, final long sendTimeoutMillis) {
        return new AeronTransport<>(
                publication(aeron, events),
                aeron.addSubscription(commands.channel(), commands.streamId()),
                (event, buffer) -> codec.encodeEvent((E) event, buffer, 0),
                buffer -> (E) codec.decodeCommand(buffer, 0),
                TimeUnit.MILLISECONDS.toNanos(sendTimeoutMillis), DEFAULT_BUFFER_BYTES);
    }

    /// Opens the publication of `endpoint`, with its destinations (a manual multi-destination
    /// channel: one publisher sending to each subscriber's own endpoint).
    private static Publication publication(final Aeron aeron, final Endpoint endpoint) {
        Publication publication = aeron.addPublication(endpoint.channel(), endpoint.streamId());
        for (final String destination : endpoint.destinations()) {
            publication.addDestination(destination);
        }
        return publication;
    }

    @Override
    public boolean send(final O message) {
        if (closed) {
            return false;
        }
        synchronized (sendLock) {
            encodeBuffer.clear();
            int length = encoder.encode(message, encodeBuffer);
            long deadline = System.nanoTime() + sendTimeoutNanos;
            while (true) {
                long result = publication.offer(encodeView, 0, length);
                if (result > 0) {
                    return true;
                }
                if (result == Publication.CLOSED || result == Publication.MAX_POSITION_EXCEEDED || closed
                        || System.nanoTime() - deadline > 0) {
                    return false;
                }
                // NOT_CONNECTED, BACK_PRESSURED or ADMIN_ACTION: wait for a subscriber or for room.
                LockSupport.parkNanos(BACK_OFF_NANOS);
            }
        }
    }

    @Override
    public @Nullable I poll() {
        if (closed) {
            return null;
        }
        received = null;
        // A message longer than one fragment arrives in several; poll until one is whole or
        // nothing more is there.
        while (received == null && subscription.poll(assembler, 1) > 0) {
            Thread.onSpinWait();
        }
        return received;
    }

    @Override
    public int drain(final Consumer<I> handler, final int limit) {
        if (closed) {
            return 0;
        }
        int count = 0;
        while (count < limit) {
            I message = poll();
            if (message == null) {
                break;
            }
            handler.accept(message);
            count++;
        }
        return count;
    }

    /// Whether a subscriber is connected to this view's publication.
    ///
    /// @return `true` once the other side has subscribed
    public boolean isConnected() {
        return publication.isConnected();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        synchronized (sendLock) {
            publication.close();
        }
        subscription.close();
    }

    private void onMessage(final DirectBuffer buffer, final int offset, final int length, final Header header) {
        if (length > decodeBuffer.capacity()) {
            throw new IllegalStateException("Message larger than decode buffer: " + length + " > "
                    + decodeBuffer.capacity());
        }
        decodeBuffer.clear();
        buffer.getBytes(offset, decodeBuffer, 0, length);
        received = decoder.decode(decodeBuffer);
    }

    /// One direction of the channel, as one process uses it: an Aeron channel URI and a stream id,
    /// and, where this process publishes on a manual multi-destination channel
    /// (`aeron:udp?control-mode=manual`), the subscribers' endpoints to send to.
    ///
    /// @param channel the Aeron channel, e.g. `aeron:udp?endpoint=host:port`
    /// @param streamId the stream id
    /// @param destinations the destinations of a publication (`aeron:udp?endpoint=host:port`); empty
    ///        otherwise
    public record Endpoint(String channel, int streamId, List<String> destinations) {
        /// Checks the endpoint.
        public Endpoint {
            if (channel == null || channel.isBlank()) {
                throw new IllegalArgumentException("an Aeron channel is required");
            }
            destinations = List.copyOf(destinations);
        }

        /// An endpoint with no destinations.
        ///
        /// @param channelArg the Aeron channel
        /// @param streamIdArg the stream id
        public Endpoint(final String channelArg, final int streamIdArg) {
            this(channelArg, streamIdArg, List.of());
        }
    }
}
