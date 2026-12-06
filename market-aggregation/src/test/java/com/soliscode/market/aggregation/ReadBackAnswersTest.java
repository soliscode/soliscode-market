/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.net.DatagramSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Function;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.aggregation.ReadBackProtocol.Answer;
import com.soliscode.market.aggregation.ReadBackProtocol.Heading;
import com.soliscode.market.aggregation.ReadBackProtocol.RecordId;
import com.soliscode.market.aggregation.ReadBackProtocol.State;
import com.soliscode.market.aggregation.ReadBackProtocol.Status;
import com.soliscode.market.aggregation.ReadBackProtocol.TailReport;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.exceptions.RegistrationException;

import static com.soliscode.market.aggregation.RecordFeed.CANCEL;
import static com.soliscode.market.aggregation.RecordFeed.FIRST;
import static com.soliscode.market.aggregation.RecordFeed.REPLACE;
import static com.soliscode.market.aggregation.RecordFeed.block;
import static com.soliscode.market.aggregation.RecordFeed.bytes;
import static com.soliscode.market.aggregation.RecordFeed.command;
import static com.soliscode.market.aggregation.RecordFeed.exec;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0543 (ADR 056, section 4, step 3; "A replica's answers"): a gateway's three requests, asked
/// through the client in the build of a server whose state the test makes by hand, over Aeron on a
/// media driver of the test's own. The same against a real replica is `ReplicaClusterTest`.
@Tag("integration")
class ReadBackAnswersTest {

    private static final long TIMEOUT = Duration.ofSeconds(20).toNanos();
    private static final long OTHER = 0x7272L;

    @TempDir
    private Path dir;

    private MediaDriver driver;
    private Aeron aeron;
    private ReadBackServer server;
    private ReadBackClient client;
    private String endpoint;
    private final Object lock = new Object();
    private final RecordFeed feed = new RecordFeed(new OrderRecords(2, 1_000, 100));
    private final AtomicBoolean ready = new AtomicBoolean(true);
    private final AtomicBoolean runs = new AtomicBoolean(true);

    @BeforeEach
    void start() {
        driver = MediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(dir.resolve("driver").toString())
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        server = serve();
        client = new ReadBackClient(aeron, endpoint, "localhost");
    }

    /// Starts the server at a free port. A port that was free when it was looked for can be taken
    /// before the media driver binds it (an ephemeral port of another socket): another is tried.
    private ReadBackServer serve() {
        RegistrationException last = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            endpoint = "localhost:" + freePort();
            try {
                return new ReadBackServer(aeron, endpoint, this::inspect, ready::get);
            } catch (final RegistrationException e) {
                last = e;
            }
        }
        throw new IllegalStateException("no free port for the server", last);
    }

    @AfterEach
    void stop() {
        client.close();
        server.close();
        aeron.close();
        driver.close();
    }

    private static int freePort() {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /// The server's inspector: runs the reader on the test's state, as a replica's applying thread
    /// does between two records.
    private boolean inspect(final Consumer<OrderRecords> reader, final long timeoutNanos) {
        if (!runs.get()) {
            return false;
        }
        synchronized (lock) {
            reader.accept(feed.records());
        }
        return true;
    }

    /// Applies records to the server's state, as the applying thread does.
    private <T> T applied(final Function<RecordFeed, T> records) {
        synchronized (lock) {
            return records.apply(feed);
        }
    }

    /// How many requests the server has answered, once it has counted the last answer that was read.
    private long answered(final long expected) {
        long deadline = System.nanoTime() + TIMEOUT;
        while (server.answered() < expected && System.nanoTime() < deadline) {
            LockSupport.parkNanos(1_000_000L);
        }
        return server.answered();
    }

    private static RecordId id(final Place place) {
        return new RecordId(place.incarnation(), place.recordNumber());
    }

    private Place order(final int shard, final int producer, final long time, final long orderId,
            final String sender, final String clOrdId) {
        return applied(to -> to.order(shard, producer, 2, time, block(ClientBlock.TYPE_ORDER, orderId, sender, clOrdId,
                100)));
    }

    // --- The heading ---

    @Test
    @DisplayName("the heading says whether the replica is ready and incomplete, its retention and hold, and the "
            + "place that it has applied in each shard")
    void theHeading() {
        Answer<Heading> empty = client.heading(TIMEOUT);
        assertThat(empty.status()).isEqualTo(Status.OK);
        assertThat(empty.value()).isEqualTo(new Heading(true, false, 1_000, 100, List.of(RecordId.NONE,
                RecordId.NONE)));

        order(0, 5, 10, 40, "S1", "A");
        applied(to -> {
            to.incarnation(0, OTHER);
            return to.alive(0, 5, 2, 11);
        });
        applied(to -> {
            to.records().incompleteFrom(1, 7);
            return to;
        });
        ready.set(false);

        Answer<Heading> later = client.heading(TIMEOUT);
        assertThat(later.status()).isEqualTo(Status.OK);
        assertThat(later.value()).isEqualTo(new Heading(false, true, 1_000, 100, List.of(new RecordId(OTHER, 2),
                RecordId.NONE)));
        assertThat(answered(2)).isEqualTo(2);
    }

    // --- The state as of a fence ---

    /// Gateway 5's and gateway 6's orders in both shards, and gateway 5's fence in each.
    private List<RecordId> gatewaysAndFences() {
        order(0, 5, 10, (1L << 48) | 40, "S1", "A");
        order(0, 6, 11, (1L << 48) | 900, "S9", "A");
        applied(to -> to.record(0, RecordFeed.suspended(5, 2, 12, block(ClientBlock.TYPE_SUSPENDED, (2L << 48) | 41,
                "S2", "G", 25)), ClusterProtocol.OUT_SUSPENDED));
        order(0, 5, 13, (1L << 48) | 42, "S1", "B");
        applied(to -> to.event(0, command(6, 2, 14, CANCEL, null), exec((1L << 48) | 40, ExecType.PARTIAL_FILL, 30,
                1_010, 70, "")));
        applied(to -> to.event(0, command(5, 2, 15, REPLACE, block(ClientBlock.TYPE_REPLACE, (1L << 48) | 40, "S1",
                "A2", 90)), exec((1L << 48) | 40, ExecType.REPLACE, 0, 0, 60, "A2")));
        applied(to -> to.event(0, command(5, 2, 16, CANCEL, null), exec((1L << 48) | 42, ExecType.CANCELLED, 0, 0, 0,
                "X")));
        order(1, 5, 20, (3L << 48) | 7, "S1", "N");
        order(1, 6, 21, (1L << 48) | 901, "S9", "N");
        Place zero = applied(to -> to.fence(0, 5, 3, 30));
        Place one = applied(to -> to.fence(1, 5, 3, 31));
        return List.of(id(zero), id(one));
    }

    @Test
    @DisplayName("a state as of a fence is everything of that producer: its open records, suspended ones "
            + "included, with block, quantities, value, both ClOrdIDs and sender, its used ClOrdIDs, and its "
            + "highest count over the shards; nothing of another producer")
    void theStateAsOfAFence() {
        List<RecordId> fences = gatewaysAndFences();

        Answer<State> answer = client.state(5, fences, TIMEOUT);

        assertThat(answer.status()).isEqualTo(Status.OK);
        State state = answer.value();
        assertThat(state.heading()).isEqualTo(new Heading(true, false, 1_000, 100, fences));
        assertThat(state.highestCount()).as("42 in shard 0, 7 in shard 1").isEqualTo(42);
        assertThat(state.orders()).extracting(order -> order.shard() + "/" + (order.orderId() & 0xFFFF) + "/"
                + order.senderCompId() + "/" + order.now().clOrdId() + "/" + order.now().previousClOrdId() + "/"
                + order.suspended()).containsExactly("0/40/S1/A2/A/false", "0/41/S2/G//true", "1/7/S1/N//false");
        ReadBackProtocol.Order replaced = state.orders().get(0);
        assertThat(replaced.orderId()).isEqualTo((1L << 48) | 40);
        assertThat(replaced.now().openQuantity()).isEqualTo(60);
        assertThat(replaced.now().doneQuantity()).isEqualTo(30);
        assertThat(replaced.now().fillValue()).isEqualTo(30 * 1_010);
        assertThat(replaced.now().block()).as("the replace's block")
                .isEqualTo(bytes(block(ClientBlock.TYPE_REPLACE, (1L << 48) | 40, "S1", "A2", 90)));
        ReadBackProtocol.Order suspended = state.orders().get(1);
        assertThat(suspended.now().openQuantity()).isEqualTo(25);
        assertThat(suspended.now().block())
                .isEqualTo(bytes(block(ClientBlock.TYPE_SUSPENDED, (2L << 48) | 41, "S2", "G", 25)));
        assertThat(state.used()).extracting(used -> used.shard() + "/" + (used.orderId() & 0xFFFF) + "/"
                + used.senderCompId() + "/" + used.clOrdId() + "/" + used.closed() + "/" + used.closedAt())
                .containsExactly("0/40/S1/A/false/0", "0/40/S1/A2/false/0", "0/42/S1/B/true/16", "1/7/S1/N/false/0",
                        "0/42/S1/X/true/16", "0/41/S2/G/false/0");

        Answer<State> other = client.state(6, List.of(RecordId.NONE, RecordId.NONE), TIMEOUT);
        assertThat(other.status()).as("gateway 6 has no fence record").isEqualTo(Status.NOT_AT_FENCE);
    }

    @Test
    @DisplayName("a state is answered only when the fence records asked by are the producer's latest that the "
            + "replica has applied in every shard: not before it has applied them, not for the same number in "
            + "another incarnation, not when a later fence was applied, and not with a shard's fence missing")
    void notAtTheFence() {
        order(0, 5, 10, 40, "S1", "A");
        Place zero = applied(to -> to.fence(0, 5, 3, 30));
        RecordId inZero = id(zero);
        RecordId ahead = new RecordId(FIRST, 2);

        assertThat(client.state(5, List.of(inZero, ahead), TIMEOUT).status())
                .as("shard 1's fence is not applied yet").isEqualTo(Status.NOT_AT_FENCE);
        assertThat(client.state(5, List.of(inZero, RecordId.NONE), TIMEOUT).status())
                .as("no fence is named for shard 1").isEqualTo(Status.NOT_AT_FENCE);

        // Shard 1 reads a stretch that a restore abandoned: its record 2 is a fence, of another incarnation.
        applied(to -> {
            to.incarnation(1, OTHER);
            to.alive(1, 9, 1, 5);
            return to.fence(1, 5, 3, 31);
        });
        assertThat(client.state(5, List.of(inZero, ahead), TIMEOUT).status())
                .as("the number is right and the incarnation is another").isEqualTo(Status.NOT_AT_FENCE);
        assertThat(client.state(5, List.of(inZero, new RecordId(OTHER, 2)), TIMEOUT).status()).isEqualTo(Status.OK);
        assertThat(client.state(5, List.of(inZero), TIMEOUT).status()).as("one shard's fence for two shards")
                .isEqualTo(Status.BAD_REQUEST);

        // A later fence of the producer in shard 0: the gateway that asks by the earlier one is fenced.
        Place later = applied(to -> to.fence(0, 5, 4, 40));
        assertThat(client.state(5, List.of(inZero, new RecordId(OTHER, 2)), TIMEOUT).status())
                .as("a later fence was applied").isEqualTo(Status.NOT_AT_FENCE);
        Answer<State> answer = client.state(5, List.of(id(later), new RecordId(OTHER, 2)), TIMEOUT);
        assertThat(answer.status()).isEqualTo(Status.OK);
        assertThat(answer.value().orders()).hasSize(1);
        // Another producer's fence after it changes nothing of this one's.
        applied(to -> to.fence(0, 6, 9, 41));
        assertThat(client.state(5, List.of(id(later), new RecordId(OTHER, 2)), TIMEOUT).status())
                .isEqualTo(Status.OK);
    }

    @Test
    @DisplayName("an answer of several thousand records, many chunks long, arrives whole")
    void aLargeStateArrivesWhole() {
        int orders = 5_000;
        List<RecordId> fences = applied(to -> {
            for (int i = 1; i <= orders; i++) {
                to.order(i % 2, 5, 2, 10 + i, block(ClientBlock.TYPE_ORDER, i, "SENDER-" + i % 7, "ORDER-" + i,
                        100 + i));
            }
            return List.of(id(to.fence(0, 5, 3, 10_000)), id(to.fence(1, 5, 3, 10_000)));
        });

        Answer<State> answer = client.state(5, fences, TIMEOUT);

        assertThat(answer.status()).isEqualTo(Status.OK);
        State state = answer.value();
        assertThat(state.orders()).hasSize(orders);
        assertThat(state.used()).hasSize(orders);
        assertThat(state.highestCount()).isEqualTo(orders);
        long bytes = 0;
        for (final ReadBackProtocol.Order order : state.orders()) {
            int number = (int) order.orderId();
            assertThat(order.shard()).isEqualTo(number % 2);
            assertThat(order.now().clOrdId()).isEqualTo("ORDER-" + number);
            assertThat(order.senderCompId()).isEqualTo("SENDER-" + number % 7);
            assertThat(order.now().openQuantity()).isEqualTo(100 + number);
            bytes += order.now().block().length;
        }
        assertThat(bytes).as("many chunks of 32 KiB").isGreaterThan(20L * ReadBackProtocol.CHUNK_LENGTH);
        assertThat(state.orders().get(orders - 1).now().block()).isEqualTo(bytes(block(ClientBlock.TYPE_ORDER,
                orders - 1, "SENDER-" + (orders - 1) % 7, "ORDER-" + (orders - 1), 100 + orders - 1)));
    }

    // --- A session's tail ---

    @Test
    @DisplayName("a session's tail is, for each shard, the tail's reports up to the asker's place and none after "
            + "it, in order, each with its record and the order right after it")
    void aSessionsTail() {
        Place first = order(0, 5, 10, 40, "S1", "A");
        byte[] acknowledgement = applied(RecordFeed::lastRecord);
        order(0, 5, 11, 41, "S2", "B");
        Place fill = applied(to -> to.event(0, command(6, 2, 12, CANCEL, null), exec(40, ExecType.PARTIAL_FILL, 30,
                1_010, 70, "")));
        Place refused = applied(to -> to.event(0, command(5, 2, 13, CANCEL, null), RecordFeed.refusal(40, CANCEL,
                "X1")));
        Place last = applied(to -> to.event(0, command(6, 2, 14, CANCEL, null), exec(40, ExecType.PARTIAL_FILL, 10,
                1_000, 60, "")));
        Place inOne = order(1, 5, 20, 50, "S1", "N");
        Place laterInOne = order(1, 5, 21, 51, "S1", "N2");

        Answer<List<TailReport>> whole = client.tail("S1", List.of(id(last), id(laterInOne)), TIMEOUT);

        assertThat(whole.status()).isEqualTo(Status.OK);
        assertThat(whole.value()).extracting(report -> report.shard() + ":" + report.report().recordNumber())
                .containsExactly("0:" + first.recordNumber(), "0:" + fill.recordNumber(),
                        "0:" + refused.recordNumber(), "0:" + last.recordNumber(), "1:" + inOne.recordNumber(),
                        "1:" + laterInOne.recordNumber());
        ReadBackState.Report acknowledged = whole.value().get(0).report();
        assertThat(acknowledged.record()).isEqualTo(acknowledgement);
        assertThat(acknowledged.incarnation()).isEqualTo(FIRST);
        assertThat(acknowledged.time()).isEqualTo(10);
        assertThat(acknowledged.after().openQuantity()).isEqualTo(100);
        assertThat(acknowledged.after().block()).isEqualTo(bytes(block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100)));
        ReadBackState.After afterFill = whole.value().get(1).report().after();
        assertThat(afterFill.openQuantity()).isEqualTo(70);
        assertThat(afterFill.doneQuantity()).isEqualTo(30);
        assertThat(afterFill.fillValue()).isEqualTo(30 * 1_010);
        assertThat(afterFill.clOrdId()).isEqualTo("A");
        assertThat(afterFill.previousClOrdId()).isEmpty();

        // An asker that is behind the replica gets the reports up to its own places: the later ones
        // reach it on the shards' outputs.
        Answer<List<TailReport>> part = client.tail("S1", List.of(id(fill), id(inOne)), TIMEOUT);
        assertThat(part.status()).isEqualTo(Status.OK);
        assertThat(part.value()).extracting(report -> report.shard() + ":" + report.report().recordNumber())
                .containsExactly("0:" + first.recordNumber(), "0:" + fill.recordNumber(), "1:" + inOne.recordNumber());
    }

    @Test
    @DisplayName("a tail is answered once the replica has reached the asker's places, each in the incarnation "
            + "that it reads; a shard of which the asker has read nothing gives no report and is not waited for; "
            + "a session with no state has an empty tail")
    void behindAndEmptyTails() {
        Place first = order(0, 5, 10, 40, "S1", "A");
        RecordId ahead = new RecordId(FIRST, first.recordNumber() + 1);

        assertThat(client.tail("S1", List.of(ahead, RecordId.NONE), TIMEOUT).status())
                .as("the replica has not reached the asker's place in shard 0").isEqualTo(Status.BEHIND);
        assertThat(client.tail("S1", List.of(id(first), new RecordId(FIRST, 1)), TIMEOUT).status())
                .as("the replica has applied nothing of shard 1").isEqualTo(Status.BEHIND);
        assertThat(client.tail("S1", List.of(new RecordId(OTHER, first.recordNumber()), RecordId.NONE), TIMEOUT)
                .status()).as("the same number in another incarnation").isEqualTo(Status.BEHIND);

        Answer<List<TailReport>> none = client.tail("S1", List.of(RecordId.NONE, RecordId.NONE), TIMEOUT);
        assertThat(none.status()).isEqualTo(Status.OK);
        assertThat(none.value()).as("the asker has read nothing: every report reaches it on the output").isEmpty();
        Answer<List<TailReport>> unknown = client.tail("S7", List.of(id(first), RecordId.NONE), TIMEOUT);
        assertThat(unknown.status()).isEqualTo(Status.OK);
        assertThat(unknown.value()).isEmpty();
        Answer<List<TailReport>> known = client.tail("S1", List.of(id(first), RecordId.NONE), TIMEOUT);
        assertThat(known.status()).isEqualTo(Status.OK);
        assertThat(known.value()).hasSize(1);

        // The replica goes on: the place that was ahead is reached.
        order(0, 5, 11, 41, "S1", "B");
        Answer<List<TailReport>> reached = client.tail("S1", List.of(ahead, RecordId.NONE), TIMEOUT);
        assertThat(reached.status()).isEqualTo(Status.OK);
        assertThat(reached.value()).hasSize(2);
    }

    @Test
    @DisplayName("a tail is answered only for a place that is in the replica's own history: not for a record "
            + "number that it has passed in another incarnation than the asker's, though it has read far past it; "
            + "for a record below a later fork it is; and not for a record before its first applied record")
    void aTailOnlyForAPlaceOfTheReplicasOwnHistory() {
        long abandoned = 0x9999L;
        // The replica is at record 50 of the first incarnation in shard 0.
        order(0, 5, 1, 40, "S1", "A");
        applied(to -> {
            for (int record = 2; record <= 50; record++) {
                to.alive(0, 5, 2, record);
            }
            return to;
        });

        assertThat(client.tail("S1", List.of(new RecordId(abandoned, 30), RecordId.NONE), TIMEOUT).status())
                .as("the gateway's record 30 is of another incarnation than the replica's record 30")
                .isEqualTo(Status.BEHIND);
        Answer<List<TailReport>> own = client.tail("S1", List.of(new RecordId(FIRST, 30), RecordId.NONE), TIMEOUT);
        assertThat(own.status()).isEqualTo(Status.OK);
        assertThat(own.value()).hasSize(1);

        // The log is forked at record 51: the records below it are still of the first incarnation.
        applied(to -> {
            to.incarnation(0, OTHER);
            for (int record = 51; record <= 55; record++) {
                to.alive(0, 5, 2, record);
            }
            return to;
        });
        assertThat(client.tail("S1", List.of(new RecordId(FIRST, 30), RecordId.NONE), TIMEOUT).status())
                .as("a record of the first incarnation, below the fork").isEqualTo(Status.OK);
        assertThat(client.tail("S1", List.of(new RecordId(FIRST, 50), RecordId.NONE), TIMEOUT).status())
                .isEqualTo(Status.OK);
        assertThat(client.tail("S1", List.of(new RecordId(OTHER, 51), RecordId.NONE), TIMEOUT).status())
                .as("the fork's first record").isEqualTo(Status.OK);
        assertThat(client.tail("S1", List.of(new RecordId(OTHER, 55), RecordId.NONE), TIMEOUT).status())
                .isEqualTo(Status.OK);
        assertThat(client.tail("S1", List.of(new RecordId(FIRST, 52), RecordId.NONE), TIMEOUT).status())
                .as("a record past the fork, in the incarnation that was forked from").isEqualTo(Status.BEHIND);
        assertThat(client.tail("S1", List.of(new RecordId(OTHER, 30), RecordId.NONE), TIMEOUT).status())
                .as("a record below the fork, in the fork's incarnation").isEqualTo(Status.BEHIND);
        assertThat(client.tail("S1", List.of(new RecordId(abandoned, 55), RecordId.NONE), TIMEOUT).status())
                .isEqualTo(Status.BEHIND);

        // In shard 1 the replica's first applied record is 40: it started there.
        applied(to -> {
            to.records().applied(1, new Place(FIRST, FIRST, 9, 40, 1, 40, 4_096));
            to.records().applied(1, new Place(FIRST, FIRST, 9, 41, 1, 41, 4_224));
            return to;
        });
        RecordId inZero = new RecordId(OTHER, 55);
        assertThat(client.tail("S1", List.of(inZero, new RecordId(FIRST, 39)), TIMEOUT).status())
                .as("a record before the replica's first applied record").isEqualTo(Status.BEHIND);
        assertThat(client.tail("S1", List.of(inZero, new RecordId(FIRST, 40)), TIMEOUT).status())
                .isEqualTo(Status.OK);
        assertThat(client.tail("S1", List.of(inZero, new RecordId(FIRST, 42)), TIMEOUT).status())
                .as("not reached").isEqualTo(Status.BEHIND);
        assertThat(client.tail("S1", List.of(inZero, RecordId.NONE), TIMEOUT).status()).isEqualTo(Status.OK);
    }

    @Test
    @DisplayName("a tail is given in its settled form: a report that is past the hold is not in the answer")
    void aTailIsSettledBeforeItIsAnswered() {
        applied(to -> to.logon(0, 5, 2, 1_000, 1, "S1"));
        order(0, 5, 1_010, 40, "S1", "A");
        Place kept = order(0, 5, 1_050, 41, "S1", "B");
        Place alive = applied(to -> to.alive(0, 5, 2, 1_111)); // nothing touches the tail after this entry

        Answer<List<TailReport>> answer = client.tail("S1", List.of(id(alive), RecordId.NONE), TIMEOUT);

        assertThat(answer.status()).isEqualTo(Status.OK);
        assertThat(answer.value()).extracting(report -> report.report().recordNumber())
                .containsExactly(kept.recordNumber());
    }

    // --- The protocol ---

    /// Sends one raw request, and gives the status of its answer.
    private Status raw(final int version, final int ask, final byte[] body, final int statedLength) {
        UnsafeBuffer request = new UnsafeBuffer(new byte[1024]);
        request.putInt(ReadBackProtocol.TYPE_OFFSET, ReadBackProtocol.REQUEST);
        request.putInt(ReadBackProtocol.VERSION_OFFSET, version);
        request.putLong(ReadBackProtocol.CORRELATION_OFFSET, 42L);
        request.putInt(ReadBackProtocol.ASK_OFFSET, ask);
        request.putInt(ReadBackProtocol.ANSWER_STREAM_OFFSET, 4299);
        String answerChannel = CheckpointCopy.channel("localhost:" + freePort());
        int at = ReadBackProtocol.ANSWER_CHANNEL_OFFSET
                + request.putStringAscii(ReadBackProtocol.ANSWER_CHANNEL_OFFSET, answerChannel);
        request.putInt(at, statedLength);
        request.putBytes(at + Integer.BYTES, body);
        int length = at + Integer.BYTES + body.length;
        Status[] answered = {Status.NO_ANSWER};
        boolean[] done = {false};
        try (Subscription answers = aeron.addSubscription(answerChannel, 4299);
                ExclusivePublication to = aeron.addExclusivePublication(CheckpointCopy.channel(endpoint),
                        ReadBackProtocol.STREAM_ID)) {
            long deadline = System.nanoTime() + TIMEOUT;
            // First a message that is no request: it is passed by, and the server goes on.
            while (to.offer(new UnsafeBuffer(new byte[8]), 0, 8) < 0 && System.nanoTime() < deadline) {
                LockSupport.parkNanos(1_000_000L);
            }
            while (to.offer(request, 0, length) < 0 && System.nanoTime() < deadline) {
                LockSupport.parkNanos(1_000_000L);
            }
            while (!done[0] && System.nanoTime() < deadline) {
                answers.poll((buffer, offset, answerLength, header) -> {
                    assertThat(buffer.getInt(offset + ReadBackProtocol.TYPE_OFFSET)).isEqualTo(ReadBackProtocol.ANSWER);
                    assertThat(buffer.getInt(offset + ReadBackProtocol.VERSION_OFFSET))
                            .isEqualTo(ReadBackProtocol.VERSION);
                    assertThat(buffer.getLong(offset + ReadBackProtocol.CORRELATION_OFFSET)).isEqualTo(42L);
                    assertThat(buffer.getLong(offset + ReadBackProtocol.TOTAL_OFFSET)).as("no body").isZero();
                    answered[0] = Status.of(buffer.getInt(offset + ReadBackProtocol.STATUS_OFFSET));
                    done[0] = true;
                }, 1);
            }
        }
        return answered[0];
    }

    @Test
    @DisplayName("a request of another version of the protocol is answered with that, whatever it asks")
    void anotherVersion() {
        assertThat(raw(ReadBackProtocol.VERSION + 1, ReadBackProtocol.ASK_HEADING, new byte[0], 0))
                .isEqualTo(Status.OTHER_VERSION);
        assertThat(raw(0, 77, new byte[] {1, 2, 3}, 3)).isEqualTo(Status.OTHER_VERSION);
        assertThat(ReadBackProtocol.VERSION).isEqualTo(4);
        assertThat(raw(ReadBackProtocol.VERSION - 1, ReadBackProtocol.ASK_STATE, new byte[0], 0))
                .as("version 3, before the blocks and breach states (T-0587)").isEqualTo(Status.OTHER_VERSION);
        assertThat(answered(3)).isEqualTo(3);
        assertThat(client.heading(TIMEOUT).status()).as("the server goes on").isEqualTo(Status.OK);
    }

    @Test
    @DisplayName("a request that cannot be read, or that names another number of shards than the replica reads, "
            + "is a bad request")
    void badRequests() {
        order(0, 5, 10, 40, "S1", "A");
        RecordId place = new RecordId(FIRST, 1);

        assertThat(raw(ReadBackProtocol.VERSION, ReadBackProtocol.ASK_STATE, new byte[] {0, 0}, 2))
                .as("a state's request that ends in its producer id").isEqualTo(Status.BAD_REQUEST);
        assertThat(raw(ReadBackProtocol.VERSION, ReadBackProtocol.ASK_TAIL, new byte[] {0, 9, 'S'}, 3))
                .as("a tail's request whose SenderCompID is cut").isEqualTo(Status.BAD_REQUEST);
        assertThat(raw(ReadBackProtocol.VERSION, ReadBackProtocol.ASK_HEADING, new byte[4], 400))
                .as("a body that says that it is longer than the message").isEqualTo(Status.BAD_REQUEST);
        assertThat(raw(ReadBackProtocol.VERSION, ReadBackProtocol.ASK_HEADING, new byte[0], -1))
                .isEqualTo(Status.BAD_REQUEST);
        assertThat(raw(ReadBackProtocol.VERSION, 9, new byte[0], 0)).as("nothing that a replica is asked")
                .isEqualTo(Status.BAD_REQUEST);
        byte[] manyShards = ReadBackProtocol.stateRequest(5, List.of(place));
        manyShards[Integer.BYTES + 2] = 0x7F; // the count of shards: millions
        assertThat(raw(ReadBackProtocol.VERSION, ReadBackProtocol.ASK_STATE, manyShards, manyShards.length))
                .isEqualTo(Status.BAD_REQUEST);

        assertThat(client.state(5, List.of(place, place, place), TIMEOUT).status())
                .as("a state as of three shards' fences, of a replica of two").isEqualTo(Status.BAD_REQUEST);
        assertThat(client.state(5, List.of(place), TIMEOUT).status())
                .as("a state as of one shard's fence").isEqualTo(Status.BAD_REQUEST);
        assertThat(client.state(5, List.of(), TIMEOUT).status()).as("a state as of no fence")
                .isEqualTo(Status.BAD_REQUEST);
        assertThat(client.tail("S1", List.of(place, RecordId.NONE, RecordId.NONE), TIMEOUT).status())
                .as("a tail as of three shards' places").isEqualTo(Status.BAD_REQUEST);
        assertThat(client.tail("S1", List.of(place), TIMEOUT).status()).as("a tail as of one shard's place")
                .isEqualTo(Status.BAD_REQUEST);
        assertThat(client.tail("S1", List.of(place, RecordId.NONE), TIMEOUT).status()).isEqualTo(Status.OK);
        assertThat(answered(12)).as("every answer is counted, whatever its status").isEqualTo(12);
    }

    @Test
    @DisplayName("a server whose applying thread does not run the request answers that it failed")
    void theInspectorDoesNotRun() {
        runs.set(false);

        assertThat(client.heading(TIMEOUT).status()).isEqualTo(Status.FAILED);
        assertThat(client.state(5, List.of(RecordId.NONE, RecordId.NONE), TIMEOUT).status())
                .isEqualTo(Status.FAILED);
        assertThat(client.tail("S1", List.of(RecordId.NONE, RecordId.NONE), TIMEOUT).status())
                .isEqualTo(Status.FAILED);
        assertThat(client.heading(TIMEOUT).value()).isNull();

        runs.set(true);
        assertThat(client.heading(TIMEOUT).status()).isEqualTo(Status.OK);
        assertThat(answered(5)).isEqualTo(5);
    }

    @Test
    @DisplayName("with no server at the endpoint, a request has no answer after the time allowed")
    void noServer() {
        try (ReadBackClient nowhere = new ReadBackClient(aeron, "localhost:" + freePort(), "localhost")) {
            long before = System.nanoTime();

            Answer<Heading> answer = nowhere.heading(Duration.ofMillis(300).toNanos());

            assertThat(answer.status()).isEqualTo(Status.NO_ANSWER);
            assertThat(answer.value()).isNull();
            assertThat(System.nanoTime() - before).isGreaterThanOrEqualTo(Duration.ofMillis(300).toNanos())
                    .isLessThan(TIMEOUT);
            assertThat(nowhere.tail("S1", List.of(RecordId.NONE), Duration.ofMillis(100).toNanos()).status())
                    .isEqualTo(Status.NO_ANSWER);
        }
        assertThat(server.answered()).isZero();
    }
}
