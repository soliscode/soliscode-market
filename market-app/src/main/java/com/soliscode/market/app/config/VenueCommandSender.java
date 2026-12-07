/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueCommandIds;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

/// T-0523 (ADR 061, section 1): the one place in a gateway that sends a venue command, a command for
/// every shard (`CLOSE_DAY`, the kill switches and their release, a venue-wide `STATE_TRANSITION`).
///
/// **On a matching cluster** ([#cluster]) each venue command gets an id, `[0:1][producer:12][count:51]`, in its
/// `orderId`; the count goes up by one for each, and starts above the highest count of the producer that
/// the gateway's read-back reports ([#takeUp]). Under one lock the id is taken and the command appended to
/// a queue of its own for each shard; nothing waits under that lock. Each queue is offered to its shard's
/// client in order, by an offer that does not wait: a command whose outbox is full stays at the head of
/// its queue and is offered again every millisecond, and the other shards' queues go on. So in each shard
/// the ids arrive in order, which the shards' venue marks need (a repeat is passed over), and a shard that
/// cannot acknowledge holds up only its own queue. There is no resend timer: the shard client's outbox
/// sends again until the leader has the request, and a lost gateway's commands are taken up by its next
/// instance from the read-back.
///
/// **Off a matching cluster** ([#direct]) there is one path into matching: the command is sent at once,
/// with an id from a count that starts at the venue clock's milliseconds (so that a record can be matched
/// to its command, and a restarted process does not take an old record for its own); no shard checks it.
///
/// Thread safety: [#send] and [#takeUp] may be called from any thread.
public final class VenueCommandSender {

    private static final Logger LOG = LoggerFactory.getLogger(VenueCommandSender.class);
    /// The producer of the ids off a cluster, where no shard reads it.
    private static final int DIRECT_PRODUCER = 1;
    /// [Shards#offer]'s answers, as `ClusterSessionTransport` gives them.
    private static final int OFFERED = 0;
    private static final int FULL = 1;

    /// The shards of a matching cluster, as the sender reaches them.
    public interface Shards {

        /// How many shards.
        ///
        /// @return the count
        int count();

        /// Offers a command to a shard without waiting.
        ///
        /// @param shard the shard
        /// @param command the command
        /// @return `ClusterSessionTransport.OFFERED`, `FULL` or `REFUSED`
        int offer(int shard, MatchingCommand command);
    }

    private final int producer;
    private final @Nullable Shards shards;
    private final @Nullable Transport<MatchingCommand, MatchingEvent> transport;
    private final Object lock = new Object();
    private final ArrayDeque<MutableMatchingCommand>[] queues;
    private long count;
    /// On a cluster, whether the take-up has run: the gateway has read its state back and holds its epochs
    /// (a spare that waits for the binding sends nothing, and opens no epoch that would fence the gateway).
    private volatile boolean ready;
    private @Nullable ScheduledExecutorService drainer;
    /// The next try, cancelled at [#stop].
    private @Nullable ScheduledFuture<?> pending;

    @SuppressWarnings("unchecked")
    private VenueCommandSender(final int producerArg, final @Nullable Shards shardsArg,
            final @Nullable Transport<MatchingCommand, MatchingEvent> transportArg, final long firstCount) {
        this.producer = producerArg;
        this.shards = shardsArg;
        this.transport = transportArg;
        int n = shardsArg == null ? 0 : shardsArg.count();
        this.queues = new ArrayDeque[n];
        for (int i = 0; i < n; i++) {
            queues[i] = new ArrayDeque<>();
        }
        this.count = firstCount;
        this.ready = shardsArg == null;
    }

    /// The sender of a gateway on a matching cluster.
    ///
    /// @param producer the gateway's producer id, 1 to 4093
    /// @param shards the shards
    /// @return the sender
    public static VenueCommandSender cluster(final int producer, final Shards shards) {
        return new VenueCommandSender(producer, shards, null, 0L);
    }

    /// The sender of a session process off a matching cluster.
    ///
    /// @param transport the matching transport
    /// @param nowMillis the venue clock's time, in milliseconds
    /// @return the sender
    public static VenueCommandSender direct(final Transport<MatchingCommand, MatchingEvent> transport,
            final long nowMillis) {
        return new VenueCommandSender(DIRECT_PRODUCER, null, transport, Math.max(0L, nowMillis));
    }

    /// Whether this sender can send: off a cluster always; on one once the take-up has run.
    ///
    /// @return `true` if ready
    public boolean ready() {
        return ready;
    }

    /// Whether this sender is a matching cluster's.
    ///
    /// @return `true` on a cluster
    public boolean onCluster() {
        return shards != null;
    }

    /// How many shards a venue command reaches.
    ///
    /// @return the count, 1 off a cluster
    public int shardCount() {
        Shards all = shards;
        return all == null ? 1 : all.count();
    }

    /// Sends a venue command to every shard, with the next id in its `orderId`.
    ///
    /// @param command the command; copied, not kept
    /// @return the id it was given, or -1 if the transport did not take it (off a cluster) or the gateway
    ///         has not read its state back (on one)
    public long send(final MatchingCommand command) {
        return send(command, id -> { });
    }

    /// Sends a venue command to every shard, telling `beforeSend` its id before it can reach a shard (so
    /// that the answers are expected before they can come).
    ///
    /// @param command the command; copied, not kept
    /// @param beforeSend told the id it is given
    /// @return the id it was given, or -1 off a cluster if the transport did not take it
    public long send(final MatchingCommand command, final LongConsumer beforeSend) {
        if (!ready) {
            LOG.warn("Venue command of type {} not sent: this gateway has not read its state back (a spare)",
                    command.commandType());
            return -1L;
        }
        long id;
        synchronized (lock) {
            id = VenueCommandIds.of(producer, ++count);
            beforeSend.accept(id);
            if (shards != null) {
                for (final ArrayDeque<MutableMatchingCommand> queue : queues) {
                    queue.add(copy(command, id));
                }
            }
        }
        Transport<MatchingCommand, MatchingEvent> direct = transport;
        if (direct != null) {
            return direct.send(copy(command, id)) ? id : -1L;
        }
        drain();
        return id;
    }

    /// T-0523 (ADR 061, section 1): at the gateway's start, before any new venue command: continues the
    /// count above the highest the read-back reports, and queues each outstanding command of the
    /// producer, with its own id and in id order, for the shards that lack it.
    ///
    /// @param highestCount the highest count of the producer in any shard
    /// @param outstanding the producer's commands that some shard reported and another lacks
    public void takeUp(final long highestCount, final List<Outstanding> outstanding) {
        if (shards == null) {
            return;
        }
        synchronized (lock) {
            ready = true;
            count = Math.max(count, highestCount);
            for (final Outstanding each : outstanding.stream()
                    .sorted((a, b) -> Long.compare(a.command().orderId(), b.command().orderId())).toList()) {
                count = Math.max(count, VenueCommandIds.count(each.command().orderId()));
                for (final int shard : each.missingShards()) {
                    if (shard >= 0 && shard < queues.length) {
                        queues[shard].add(copy(each.command(), each.command().orderId()));
                    }
                }
                LOG.info("Venue command {} taken up for shards {}", each.command().orderId(), each.missingShards());
            }
        }
        drain();
    }

    /// The commands still waiting to be offered to each shard.
    ///
    /// @param shard the shard
    /// @return how many
    public int queued(final int shard) {
        synchronized (lock) {
            return queues[shard].size();
        }
    }

    /// Stops the thread that offers again.
    public void stop() {
        synchronized (lock) {
            ScheduledFuture<?> next = pending;
            if (next != null) {
                next.cancel(false);
                pending = null;
            }
            ScheduledExecutorService running = drainer;
            if (running != null) {
                running.shutdownNow();
                drainer = null;
            }
        }
    }

    /// Offers each queue's head commands until a shard's outbox is full; arms the next try if any is left.
    void drain() {
        Shards all = shards;
        if (all == null) {
            return;
        }
        boolean left = false;
        synchronized (lock) {
            for (int shard = 0; shard < queues.length; shard++) {
                ArrayDeque<MutableMatchingCommand> queue = queues[shard];
                MutableMatchingCommand head;
                while ((head = queue.peek()) != null) {
                    int outcome = all.offer(shard, head);
                    if (outcome == FULL) {
                        left = true;
                        break;
                    }
                    queue.poll();
                    if (outcome != OFFERED) {
                        LOG.warn("Venue command {} not sent to shard {}: its client is closed or fenced",
                                head.orderId(), shard);
                    }
                }
            }
            if (left) {
                arm();
            }
        }
    }

    private void arm() {
        ScheduledFuture<?> next = pending;
        if (next != null && !next.isDone()) {
            return; // one try at a time, whatever was queued meanwhile (review of T-0523)
        }
        ScheduledExecutorService running = drainer;
        if (running == null) {
            running = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "venue-commands");
                t.setDaemon(true);
                return t;
            });
            drainer = running;
        }
        pending = running.schedule(this::retry, 1, TimeUnit.MILLISECONDS);
    }

    /// The scheduled try: it is no longer pending, so the drain may arm the next.
    private void retry() {
        synchronized (lock) {
            pending = null;
        }
        drain();
    }

    private static MutableMatchingCommand copy(final MatchingCommand command, final long id) {
        return new MutableMatchingCommand().commandType(command.commandType()).instrumentId(command.instrumentId())
                .price(command.price()).quantity(command.quantity()).displayQuantity(command.displayQuantity())
                .minQuantity(command.minQuantity()).sessionId(command.sessionId()).firmId(command.firmId())
                .accountId(command.accountId()).stopPrice(command.stopPrice()).orderId(id).clOrdId("");
    }

    /// A venue command of the producer that some shard has and another lacks, as a read-back gives it.
    ///
    /// @param command the command, with its id in `orderId`
    /// @param missingShards the shards that lack it
    public record Outstanding(MatchingCommand command, List<Integer> missingShards) {

        /// Copies the list.
        public Outstanding {
            missingShards = List.copyOf(missingShards);
        }
    }
}
