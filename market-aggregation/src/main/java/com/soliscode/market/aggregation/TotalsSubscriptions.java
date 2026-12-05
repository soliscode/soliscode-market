/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0584 (ADR 058, section 3) — the gateways' subscriptions to a replica's totals, and what each is
/// sent, apart from Aeron: the [TotalsPublisher]'s thread drives it.
///
/// - **A subscription** is made, or renewed, by a request; one for another channel replaces it. A new
///   one, and one that asks, waits for a whole publication.
/// - **A turn** gives each subscription the changes, or the whole snapshot if it waits for one.
/// - **Each subscription is offered on its own**: a refused offer leaves that subscription's next
///   message pending. A refused publication of changes is dropped, with the changes behind it, and the
///   subscription waits for a whole one; a whole publication is offered until taken, for at most
///   [TotalsPublisher#WHOLE_NANOS], and then the subscription ends. So does one not renewed for
///   [TotalsPublisher#EXPIRY_NANOS].
///
/// Thread safety: one thread.
final class TotalsSubscriptions {

    /// Where one subscription's messages go: an Aeron publication, or a test's.
    interface Sink extends AutoCloseable {
        /// Offers a message.
        ///
        /// @param buffer the message
        /// @param offset where it starts
        /// @param length its length
        /// @return a positive position if taken, else a negative refusal
        long offer(DirectBuffer buffer, int offset, int length);

        @Override
        void close();
    }

    private static final Logger LOG = LoggerFactory.getLogger(TotalsSubscriptions.class);

    private final long startId;
    private final Function<TotalsProtocol.Request, Sink> sinks;
    private final Map<Integer, Subscriber> subscribers = new HashMap<>();
    private final UnsafeBuffer out = new UnsafeBuffer(new byte[0]);
    private boolean wholeWanted;
    private long publications;

    /// Creates no subscriptions.
    ///
    /// @param startIdArg the replica's start id
    /// @param sinksArg makes a subscription's sink from its request
    TotalsSubscriptions(final long startIdArg, final Function<TotalsProtocol.Request, Sink> sinksArg) {
        this.startId = startIdArg;
        this.sinks = sinksArg;
    }

    /// Takes a subscription request.
    ///
    /// @param request the request
    /// @param now the clock
    void subscribe(final TotalsProtocol.Request request, final long now) {
        Subscriber known = subscribers.get(request.producerId());
        if (known != null && known.channel.equals(request.channel()) && known.stream == request.stream()) {
            known.renewed = now;
            if (request.wantWhole() && !known.awaitingWhole && !known.sendingWhole()) {
                known.waitForWhole();
                wholeWanted = true;
            }
            return;
        }
        if (known != null) {
            known.sink.close();
            subscribers.remove(request.producerId());
        }
        Sink sink;
        try {
            sink = sinks.apply(request);
        } catch (final RuntimeException e) {
            // An endpoint the driver refuses (a host that does not resolve): this one subscription is not
            // made; the gateway asks again at its next renewal, and every other one goes on.
            LOG.warn("Gateway {}'s subscription to the totals on {} stream {} was not made", request.producerId(),
                    request.channel(), request.stream(), e);
            return;
        }
        subscribers.put(request.producerId(), new Subscriber(sink, request.channel(), request.stream(),
                request.producerId(), now));
        wholeWanted = true;
        LOG.info("Gateway {} subscribes to the totals on {} stream {}", request.producerId(), request.channel(),
                request.stream());
    }

    /// Whether a subscription waits for a whole publication; asking clears it.
    ///
    /// @return `true` if the next turn should carry one
    boolean takeWholeWanted() {
        boolean wanted = wholeWanted;
        wholeWanted = false;
        return wanted;
    }

    /// Every subscription drops what it has pending and waits for a whole publication: turns were
    /// dropped (the publisher fell behind), so changes alone would leave the copies wrong.
    void allWaitForWhole() {
        subscribers.values().forEach(Subscriber::waitForWhole);
        wholeWanted = true;
    }

    /// Gives each subscription what a turn holds for it.
    ///
    /// @param turn the turn
    void take(final TotalsPublisher.Turn turn) {
        for (final Subscriber subscriber : subscribers.values()) {
            if (!subscriber.awaitingWhole) {
                subscriber.enqueue(startId, TotalsProtocol.CHANGES, turn.changes());
                continue;
            }
            TotalsProtocol.Snapshot whole = turn.whole();
            if (whole != null) {
                subscriber.enqueue(startId, TotalsProtocol.WHOLE, whole);
                subscriber.awaitingWhole = false;
            }
        }
    }

    /// Offers each subscription's pending messages, and ends the subscriptions that have expired or
    /// whose whole publication was given up.
    ///
    /// @param now the clock
    /// @return the messages taken
    int offerAll(final long now) {
        int work = 0;
        Iterator<Subscriber> each = subscribers.values().iterator();
        while (each.hasNext()) {
            Subscriber subscriber = each.next();
            if (now - subscriber.renewed > TotalsPublisher.EXPIRY_NANOS || subscriber.wholeGivenUp(now)) {
                LOG.info("Gateway {}'s subscription to the totals ends", subscriber.producerId);
                subscriber.sink.close();
                each.remove();
                continue;
            }
            work += offer(subscriber, now);
        }
        return work;
    }

    private int offer(final Subscriber subscriber, final long now) {
        int work = 0;
        for (Message head = subscriber.pending.peek(); head != null; head = subscriber.pending.peek()) {
            if (head.whole && subscriber.wholeStarted == 0L) {
                subscriber.wholeStarted = now;
            }
            out.wrap(head.bytes);
            if (subscriber.sink.offer(out, 0, head.bytes.length) < 0) {
                if (!head.whole) {
                    subscriber.waitForWhole();
                    wholeWanted = true;
                }
                return work;
            }
            subscriber.pending.poll();
            subscriber.taken(head);
            if (head.last) {
                publications++;
            }
            work++;
        }
        return work;
    }

    /// How many gateways subscribe.
    ///
    /// @return the count
    int size() {
        return subscribers.size();
    }

    /// The publications whose last message was taken.
    ///
    /// @return the count
    long publications() {
        return publications;
    }

    /// Ends every subscription.
    void closeAll() {
        subscribers.values().forEach(subscriber -> subscriber.sink.close());
        subscribers.clear();
    }

    /// One gateway's subscription.
    private static final class Subscriber {
        private final Sink sink;
        private final String channel;
        private final int stream;
        private final int producerId;
        private final Deque<Message> pending = new ArrayDeque<>();
        private long sequence;
        private long renewed;
        private boolean awaitingWhole = true;
        private long wholeStarted;

        Subscriber(final Sink sinkArg, final String channelArg, final int streamArg, final int producerIdArg,
                final long now) {
            this.sink = sinkArg;
            this.channel = channelArg;
            this.stream = streamArg;
            this.producerId = producerIdArg;
            this.renewed = now;
        }

        boolean sendingWhole() {
            Message head = pending.peek();
            return head != null && head.whole;
        }

        void waitForWhole() {
            pending.clear();
            awaitingWhole = true;
            wholeStarted = 0L;
        }

        boolean wholeGivenUp(final long now) {
            return wholeStarted != 0L && sendingWhole() && now - wholeStarted > TotalsPublisher.WHOLE_NANOS;
        }

        void taken(final Message message) {
            if (message.last && message.whole) {
                wholeStarted = 0L;
            }
        }

        void enqueue(final long startId, final int kind, final TotalsProtocol.Snapshot snapshot) {
            sequence++;
            List<byte[]> messages = TotalsProtocol.messages(startId, sequence, kind, snapshot.bodyFor(producerId));
            boolean whole = kind == TotalsProtocol.WHOLE;
            for (int i = 0; i < messages.size(); i++) {
                pending.add(new Message(messages.get(i), whole, i == messages.size() - 1));
            }
        }
    }

    /// One message of a publication.
    private record Message(byte[] bytes, boolean whole, boolean last) {
    }
}
