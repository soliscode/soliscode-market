/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.net.DatagramSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0539 (ADR 055, section 8): one replica copies another's newest checkpoint over Aeron, on a
/// media driver of the test's own. The checkpoints here have no place in any shard, so the copy's
/// trial has nothing to read and passes; the trial against real shards is `ReplicaSeededMembersTest`.
@Tag("integration")
class CheckpointCopyTest {

    @TempDir
    private Path dir;

    private MediaDriver driver;
    private Aeron aeron;
    private final List<AutoCloseable> open = new ArrayList<>();
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final List<String> waitedFor = new ArrayList<>();

    @BeforeEach
    void start() {
        driver = MediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(dir.resolve("driver").toString())
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    }

    @AfterEach
    void stop() throws Exception {
        for (final AutoCloseable closeable : open) {
            closeable.close();
        }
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

    private static OrderRecords state(final int orders) {
        OrderRecords records = new OrderRecords(1);
        for (int i = 1; i <= orders; i++) {
            records.open(new OrderRecord.Origin(0, i, 5, i, 1, 64L * i, 100 + i, 3, 9, 2), "S1", "ORD-" + i,
                    RecordFeed.paddedBlock(100 + i, "ORD-" + i, 900), false, 10);
        }
        return records;
    }

    /// A peer: a store with the given checkpoints, and a server for it.
    private String peer(final String name, final OrderRecords... checkpoints) {
        CheckpointStore store = new CheckpointStore(dir.resolve(name), Duration.ofHours(24));
        for (final OrderRecords checkpoint : checkpoints) {
            store.write(checkpoint);
        }
        String endpoint = "localhost:" + freePort();
        open.add(new CheckpointServer(aeron, endpoint, store));
        return endpoint;
    }

    private CheckpointClient client(final CheckpointStore store, final String... peers) {
        ReplicaSettings settings = new ReplicaSettings(store.directory(), List.of(new ShardSource(
                List.of("localhost"), 20_000)), Duration.ofMinutes(1), Duration.ofMillis(20), Duration.ofHours(24),
                driver.aeronDirectoryName(), "localhost:" + freePort(), "localhost:0", "localhost:0", null,
                List.of(peers), null);
        return new CheckpointClient(aeron, settings, store, shard -> LeaderWatch.UNKNOWN, reason -> {
            waitedFor.add(reason);
            stopping.set(true); // the test's replica gives up waiting at once
        }, stopping::get);
    }

    @Test
    @DisplayName("a replica copies a peer's newest checkpoint, of many chunks, and installs the same bytes")
    void copiesTheNewest() throws IOException {
        String peer = peer("peer", state(3), state(120)); // the newest is about 110 KiB: several chunks
        CheckpointStore store = new CheckpointStore(dir.resolve("mine"), Duration.ofHours(24));

        OrderRecords copied = client(store, peer).copyNewest();

        assertThat(copied).isNotNull();
        assertThat(copied.size()).isEqualTo(120);
        assertThat(store.checkpoints()).hasSize(1);
        assertThat(Files.readAllBytes(store.newest()))
                .isEqualTo(Files.readAllBytes(new CheckpointStore(dir.resolve("peer"), Duration.ofHours(24)).newest()));
        assertThat(store.copyTarget()).doesNotExist();
        assertThat(waitedFor).isEmpty();
    }

    @Test
    @DisplayName("of two peers, the one that is not incomplete is taken, though the other is further on")
    void theCompletePeerIsTaken() {
        OrderRecords incomplete = state(50);
        incomplete.incompleteFrom(0, 7);
        String first = peer("incomplete", incomplete);
        String second = peer("complete", state(4));
        CheckpointStore store = new CheckpointStore(dir.resolve("mine"), Duration.ofHours(24));

        OrderRecords copied = client(store, first, second).copyNewest();

        assertThat(copied).isNotNull();
        assertThat(copied.size()).isEqualTo(4);
        assertThat(copied.incomplete()).isEmpty();
    }

    @Test
    @DisplayName("when every peer answers that it has none, the replica is told so, and waits for nothing")
    void everyPeerHasNone() {
        String peer = peer("empty");
        CheckpointStore store = new CheckpointStore(dir.resolve("mine"), Duration.ofHours(24));

        assertThat(client(store, peer).copyNewest()).isNull();
        assertThat(waitedFor).isEmpty();
        assertThat(store.checkpoints()).isEmpty();
    }

    @Test
    @DisplayName("a peer that does not answer is waited for, and named: the replica does not start without it")
    void aSilentPeerIsWaitedFor() {
        String silent = "localhost:" + freePort(); // nothing listens there
        CheckpointStore store = new CheckpointStore(dir.resolve("mine"), Duration.ofHours(24));

        assertThat(client(store, peer("empty"), silent).copyNewest()).isNull();

        assertThat(waitedFor).hasSize(1);
        assertThat(waitedFor.get(0)).contains(silent).contains("does not answer");
        assertThat(store.checkpoints()).isEmpty();
    }

    /// A peer that the test plays: it answers each request with what `answers` gives.
    private String fakePeer(final Answers answers) {
        String endpoint = "localhost:" + freePort();
        Subscription requests = aeron.addSubscription(CheckpointCopy.channel(endpoint), CheckpointCopy.STREAM_ID);
        AtomicBoolean stopped = new AtomicBoolean();
        Thread thread = new Thread(() -> {
            FragmentAssembler assembler = new FragmentAssembler((buffer, offset, length, header) -> {
                UnsafeBuffer answer = new UnsafeBuffer(new byte[256]);
                answer.putLong(CheckpointCopy.CORRELATION_OFFSET, buffer.getLong(offset
                        + CheckpointCopy.CORRELATION_OFFSET));
                int answerLength = answers.answer(buffer.getInt(offset + CheckpointCopy.ASK_OFFSET), answer);
                try (ExclusivePublication to = aeron.addExclusivePublication(buffer.getStringAscii(offset
                        + CheckpointCopy.ANSWER_CHANNEL_OFFSET), buffer.getInt(offset
                        + CheckpointCopy.ANSWER_STREAM_OFFSET))) {
                    while (to.offer(answer, 0, answerLength) < 0 && !stopped.get()) {
                        LockSupport.parkNanos(1_000_000L);
                    }
                }
            });
            while (!stopped.get()) {
                if (requests.poll(assembler, 1) == 0) {
                    LockSupport.parkNanos(1_000_000L);
                }
            }
        }, "fake-peer");
        thread.start();
        open.add(() -> {
            stopped.set(true);
            thread.join(5_000);
            requests.close();
        });
        return endpoint;
    }

    /// What a fake peer answers.
    @FunctionalInterface
    private interface Answers {
        int answer(int asked, UnsafeBuffer answer);
    }

    @Test
    @DisplayName("a peer of another format version is passed by, and counts as a peer with none")
    void aPeerOfAnotherVersionIsPassedBy() {
        String other = fakePeer((asked, answer) -> {
            answer.putInt(CheckpointCopy.TYPE_OFFSET, CheckpointCopy.OTHER_VERSION);
            answer.putInt(CheckpointCopy.ANSWER_BODY_OFFSET, 99);
            return CheckpointCopy.ANSWER_BODY_OFFSET + Integer.BYTES;
        });
        CheckpointStore store = new CheckpointStore(dir.resolve("mine"), Duration.ofHours(24));

        assertThat(client(store, other).copyNewest()).isNull();
        assertThat(waitedFor).isEmpty();
    }

    @Test
    @DisplayName("a copy that does not arrive whole is thrown away and asked for again: the replica does not "
            + "start without it")
    void aCopyThatFailsIsAskedForAgain() throws IOException {
        CheckpointStore source = new CheckpointStore(dir.resolve("source"), Duration.ofHours(24));
        byte[] heading = CheckpointFile.headingBytes(source.write(state(2)));
        String peer = fakePeer((asked, answer) -> {
            if (asked != CheckpointCopy.ASK_HEADING) {
                answer.putInt(CheckpointCopy.TYPE_OFFSET, CheckpointCopy.NONE); // thinned away meanwhile
                return CheckpointCopy.ANSWER_BODY_OFFSET;
            }
            answer.putInt(CheckpointCopy.TYPE_OFFSET, CheckpointCopy.HEADING);
            answer.putLong(CheckpointCopy.COUNT_OFFSET, 1);
            answer.putLong(CheckpointCopy.LENGTH_OFFSET, 4_000);
            answer.putInt(CheckpointCopy.HEADING_BYTES_OFFSET, heading.length);
            answer.putBytes(CheckpointCopy.HEADING_BYTES_OFFSET + Integer.BYTES, heading);
            return CheckpointCopy.HEADING_BYTES_OFFSET + Integer.BYTES + heading.length;
        });
        CheckpointStore store = new CheckpointStore(dir.resolve("mine"), Duration.ofHours(24));

        // The test's replica stops at its first wait: a start at the recordings' first records
        // would have returned without waiting.
        assertThat(client(store, peer).copyNewest()).isNull();

        assertThat(waitedFor).hasSize(1);
        assertThat(waitedFor.get(0)).contains(peer).contains("did not arrive whole").contains("asked for again");
        assertThat(store.checkpoints()).isEmpty();
        assertThat(store.copyTarget()).doesNotExist();
    }

    @Test
    @DisplayName("a complete peer's copy that fails ends the round: an incomplete peer's checkpoint is not "
            + "taken in its place")
    void aFailedCopyDoesNotDemoteTheChoice() throws IOException {
        CheckpointStore source = new CheckpointStore(dir.resolve("source"), Duration.ofHours(24));
        byte[] heading = CheckpointFile.headingBytes(source.write(state(2)));
        String complete = fakePeer((asked, answer) -> {
            if (asked != CheckpointCopy.ASK_HEADING) {
                answer.putInt(CheckpointCopy.TYPE_OFFSET, CheckpointCopy.NONE);
                return CheckpointCopy.ANSWER_BODY_OFFSET;
            }
            answer.putInt(CheckpointCopy.TYPE_OFFSET, CheckpointCopy.HEADING);
            answer.putLong(CheckpointCopy.COUNT_OFFSET, 1);
            answer.putLong(CheckpointCopy.LENGTH_OFFSET, 4_000);
            answer.putInt(CheckpointCopy.HEADING_BYTES_OFFSET, heading.length);
            answer.putBytes(CheckpointCopy.HEADING_BYTES_OFFSET + Integer.BYTES, heading);
            return CheckpointCopy.HEADING_BYTES_OFFSET + Integer.BYTES + heading.length;
        });
        OrderRecords incomplete = state(50);
        incomplete.incompleteFrom(0, 7);
        String other = peer("incomplete", incomplete);
        CheckpointStore store = new CheckpointStore(dir.resolve("mine"), Duration.ofHours(24));

        assertThat(client(store, other, complete).copyNewest()).isNull();

        assertThat(waitedFor).hasSize(1);
        assertThat(waitedFor.get(0)).contains(complete).contains("did not arrive whole");
        assertThat(store.checkpoints()).as("the incomplete peer's checkpoint was not installed").isEmpty();
    }

    @Test
    @DisplayName("a request of another format version is answered with the server's version, and no checkpoint")
    void theServerNamesItsVersion() {
        int[] answered = ask(CheckpointFile.FORMAT_VERSION + 1, CheckpointCopy.ASK_HEADING, 0L);
        assertThat(answered[0]).isEqualTo(CheckpointCopy.OTHER_VERSION);
        assertThat(answered[1]).isEqualTo(CheckpointFile.FORMAT_VERSION);
    }

    @Test
    @DisplayName("a request for a checkpoint that the server no longer has is answered \"none\"")
    void theServerHasNoSuchCheckpoint() {
        assertThat(ask(CheckpointFile.FORMAT_VERSION, CheckpointCopy.ASK_FILE, 99L)[0])
                .isEqualTo(CheckpointCopy.NONE);
    }

    @Test
    @DisplayName("a replica set to another ClOrdID retention than the checkpoint that it copies from a peer "
            + "stops, and names both values")
    void aCopiedCheckpointOfOtherValuesStopsTheReplica() {
        String peer = peer("peer", state(3)); // made with the defaults: 10 minutes and 30 seconds
        ReplicaSettings settings = new ReplicaSettings(dir.resolve("mine"), List.of(new ShardSource(
                List.of("localhost"), 20_000)), Duration.ofMinutes(1), Duration.ofMillis(20), Duration.ofHours(24),
                driver.aeronDirectoryName(), "localhost:" + freePort(), "localhost:0", "localhost:0", null,
                List.of(peer), null, new ReplicaSettings.ReadBack(Duration.ofMinutes(5), Duration.ofSeconds(30),
                        null));
        Replica replica = new Replica(settings);
        open.add(replica);

        replica.start();

        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (replica.stoppedBecause() == null && System.nanoTime() < deadline) {
            LockSupport.parkNanos(1_000_000L);
        }
        assertThat(replica.stoppedBecause())
                .contains("a ClOrdID retention of 600000000000 ns and a report hold of 30000000000 ns")
                .contains("set to 300000000000 ns and 30000000000 ns");
        assertThat(replica.ready()).isFalse();
        assertThat(replica.openRecords()).as("nothing of the refused checkpoint is held").isZero();
    }

    /// Sends a server bytes that are no request, then one raw request, and gives its answer's type
    /// and first int.
    private int[] ask(final int version, final int what, final long wanted) {
        String peer = peer("peer", state(2));
        String answerChannel = CheckpointCopy.channel("localhost:" + freePort());
        UnsafeBuffer request = new UnsafeBuffer(new byte[256]);
        request.putInt(CheckpointCopy.TYPE_OFFSET, CheckpointCopy.REQUEST);
        request.putInt(CheckpointCopy.VERSION_OFFSET, version);
        request.putLong(CheckpointCopy.CORRELATION_OFFSET, 42L);
        request.putInt(CheckpointCopy.ASK_OFFSET, what);
        request.putLong(CheckpointCopy.WANTED_OFFSET, wanted);
        request.putInt(CheckpointCopy.ANSWER_STREAM_OFFSET, 4299);
        int length = CheckpointCopy.ANSWER_CHANNEL_OFFSET
                + request.putStringAscii(CheckpointCopy.ANSWER_CHANNEL_OFFSET, answerChannel);
        int[] answered = {0, 0};
        try (Subscription answers = aeron.addSubscription(answerChannel, 4299);
                ExclusivePublication to = aeron.addExclusivePublication(CheckpointCopy.channel(peer),
                        CheckpointCopy.STREAM_ID)) {
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            // First a message that is no request: it is passed by, and the server goes on.
            while (to.offer(new UnsafeBuffer(new byte[8]), 0, 8) < 0 && System.nanoTime() < deadline) {
                LockSupport.parkNanos(1_000_000L);
            }
            while (to.offer(request, 0, length) < 0 && System.nanoTime() < deadline) {
                LockSupport.parkNanos(1_000_000L);
            }
            while (answered[0] == 0 && System.nanoTime() < deadline) {
                answers.poll((buffer, offset, answerLength, header) -> {
                    assertThat(buffer.getLong(offset + CheckpointCopy.CORRELATION_OFFSET)).isEqualTo(42L);
                    answered[0] = buffer.getInt(offset + CheckpointCopy.TYPE_OFFSET);
                    answered[1] = buffer.getInt(offset + CheckpointCopy.ANSWER_BODY_OFFSET);
                }, 1);
            }
        }
        return answered;
    }
}
