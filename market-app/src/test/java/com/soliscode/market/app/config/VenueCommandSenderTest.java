/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.VenueCommandIds;
import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0523 (ADR 061, section 1): the gateway's venue command sender. On a cluster each command gets the next
/// id of the producer and goes to every shard in id order; a shard whose outbox is full holds up only its own
/// queue; the take-up queues the producer's outstanding commands, with their own ids and in id order, for the
/// shards that lack them, before any new one, and the count goes on above the highest. Off a cluster the
/// command is sent at once.
@Tag("unit")
class VenueCommandSenderTest {

    private static final int PRODUCER = 3;

    private final List<List<Long>> offered = List.of(new ArrayList<>(), new ArrayList<>());
    private final boolean[] full = new boolean[2];
    private final VenueCommandSender sender = VenueCommandSender.cluster(PRODUCER, new VenueCommandSender.Shards() {
        @Override
        public int count() {
            return 2;
        }

        @Override
        public int offer(final int shard, final MatchingCommand command) {
            synchronized (offered) {
                if (full[shard]) {
                    return ClusterSessionTransport.FULL;
                }
                offered.get(shard).add(command.orderId());
                return ClusterSessionTransport.OFFERED;
            }
        }
    });

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        sender.takeUp(0L, List.of()); // the gateway has read its state back
    }

    @AfterEach
    void tearDown() {
        sender.stop();
    }

    @Test
    @DisplayName("each venue command gets the next id of the producer and goes to every shard")
    void eachVenueCommandGetsTheNextIdAndGoesToEveryShard() {
        long first = sender.send(kill());
        long second = sender.send(kill());

        assertThat(VenueCommandIds.producer(first)).isEqualTo(PRODUCER);
        assertThat(VenueCommandIds.count(second)).isEqualTo(VenueCommandIds.count(first) + 1);
        assertThat(offered.get(0)).containsExactly(first, second);
        assertThat(offered.get(1)).containsExactly(first, second);
        assertThat(sender.onCluster()).isTrue();
        assertThat(sender.shardCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("a shard whose outbox is full holds up only its own queue and gets its commands in order")
    void aShardWhoseOutboxIsFullHoldsUpOnlyItsOwnQueue() {
        synchronized (offered) {
            full[1] = true;
        }
        long first = sender.send(kill());
        long second = sender.send(kill());
        assertThat(offered.get(0)).containsExactly(first, second);
        assertThat(offered.get(1)).isEmpty();
        assertThat(sender.queued(1)).isEqualTo(2);

        synchronized (offered) {
            full[1] = false;
        }
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (sender.queued(1) > 0) {
            assertThat(System.nanoTime()).as("offered again").isLessThan(deadline);
            LockSupport.parkNanos(1_000_000L);
        }
        assertThat(offered.get(1)).containsExactly(first, second);
    }

    @Test
    @DisplayName("the take-up sends the outstanding commands first in id order to the shards that lack them")
    void theTakeUpSendsTheOutstandingCommandsFirst() {
        long a = VenueCommandIds.of(PRODUCER, 7);
        long b = VenueCommandIds.of(PRODUCER, 9);
        sender.takeUp(9, List.of(
                new VenueCommandSender.Outstanding(kill().orderId(b), List.of(0, 1)),
                new VenueCommandSender.Outstanding(kill().orderId(a), List.of(1))));
        long next = sender.send(kill());

        assertThat(offered.get(0)).containsExactly(b, next);
        assertThat(offered.get(1)).containsExactly(a, b, next);
        assertThat(VenueCommandIds.count(next)).as("the count goes on above the highest").isEqualTo(10);
    }

    @Test
    @DisplayName("on a cluster nothing is sent before the gateway has read its state back")
    void onAClusterNothingIsSentBeforeTheReadBack() {
        VenueCommandSender spare = VenueCommandSender.cluster(PRODUCER, new VenueCommandSender.Shards() {
            @Override
            public int count() {
                return 1;
            }

            @Override
            public int offer(final int shard, final MatchingCommand command) {
                throw new AssertionError("a spare offers nothing");
            }
        });
        assertThat(spare.ready()).isFalse();
        assertThat(spare.send(kill())).isEqualTo(-1L);
        spare.takeUp(0L, List.of());
        assertThat(spare.ready()).isTrue();
        spare.stop();
    }

    @Test
    @DisplayName("off a cluster the command is sent at once with an id from the clock")
    void offAClusterTheCommandIsSentAtOnce() {
        ShardDays days = new ShardDays(1);
        FakeShards transport = new FakeShards(days);
        VenueCommandSender direct = VenueCommandSender.direct(transport, 1_000L);

        long id = direct.send(kill());
        assertThat(VenueCommandIds.count(id)).isEqualTo(1_001L);
        assertThat(transport.commands).singleElement().satisfies(c -> assertThat(c.orderId()).isEqualTo(id));
        direct.takeUp(5, List.of()); // nothing to take up off a cluster
        transport.accept = false;
        assertThat(direct.send(kill())).as("not taken").isEqualTo(-1L);
        assertThat(direct.onCluster()).isFalse();
        assertThat(direct.shardCount()).isEqualTo(1);
    }

    private static MutableMatchingCommand kill() {
        return new MutableMatchingCommand().commandType(CommandType.KILL_SWITCH_FIRM.wireValue()).instrumentId(-1)
                .firmId(4);
    }
}
