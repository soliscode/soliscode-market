/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.agrona.IoUtil;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.VenueIds;

import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.ClusterControl;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.security.AuthenticationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0511 (ADR 054 step 1) — the log incarnation on a cluster of three members: every member has the
/// same one, after a restart from the log and after a restart from a snapshot; a log in emptied
/// directories, and a restored log that was forked, give no `ExecID` and no trade id of the log
/// before; and a client that does not speak this release's formats cannot open a session.
@Tag("cluster-spike")
class MatchingClusterIncarnationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final int COMMANDS = 600;
    private static final int RING = 1 << 12;

    @Test
    @DisplayName("every member has the same incarnation, after a restart from the log and from a snapshot")
    void everyMemberHasTheSameIncarnationAfterARestartFromTheLogAndFromASnapshot() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("incarnation-restart"), 3,
                new SpikeVenue(4, 1 << 12), "backoff", 2_000, 1 << 12)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            SpikeCluster.await(() -> client.incarnation() != 0L, TIMEOUT, work, "the proposal's answer");
            long incarnation = client.incarnation();
            run(client, work, new SpikeWorkload.RandomFlow(7, 4), COMMANDS);
            long commands = cluster.service(leader).commandNumber();
            SpikeCluster.await(() -> cluster.running().stream()
                    .allMatch(i -> cluster.service(i).commandNumber() == commands), TIMEOUT, work, "every member");
            assertThat(cluster.running().stream().map(i -> cluster.service(i).incarnation()).distinct())
                    .as("every member's incarnation").containsExactly(incarnation);

            ClusterCommandClient second = cluster.client(2, (request, outcome, command) -> { });
            SpikeCluster.await(() -> second.incarnation() != 0L, TIMEOUT, second::poll, "the second proposal");
            assertThat(second.incarnation()).as("a second client's proposal changes nothing").isEqualTo(incarnation);
            assertThat(cluster.service(leader).commandNumber()).as("and takes no command number").isEqualTo(commands);
            second.close();

            int first = (leader + 1) % 3;
            cluster.stop(first);
            cluster.restart(first);
            SpikeCluster.await(() -> cluster.member(first) != null
                    && cluster.service(first).commandNumber() == commands, TIMEOUT, work, "replay from the log");
            assertThat(cluster.service(first).incarnation()).as("after a restart from the log").isEqualTo(incarnation);
            long events = cluster.service(leader).eventNumber();
            SpikeCluster.await(() -> cluster.service(first).eventNumber() == events, TIMEOUT, work, "its records");
            assertThat(sameRecords(cluster, leader, first, Math.max(1L, events - RING + 1), events))
                    .as("the records that the replay made, compared with the leader's").isGreaterThan(COMMANDS);

            ConsensusModule.Context context = cluster.member(leader).consensusModule();
            long snapshotsBefore = context.snapshotCounter().get();
            assertThat(ClusterControl.ToggleState.SNAPSHOT.toggle(context.controlToggleCounter())).isTrue();
            SpikeCluster.await(() -> context.snapshotCounter().get() > snapshotsBefore, TIMEOUT, work, "a snapshot");
            long eventsAtSnapshot = cluster.service(leader).eventNumber();
            run(client, work, new SpikeWorkload.RandomFlow(8, 4), 50);
            long later = cluster.service(leader).commandNumber();
            int other = (leader + 2) % 3;
            cluster.stop(other);
            cluster.restart(other);
            SpikeCluster.await(() -> cluster.member(other) != null
                    && cluster.service(other).commandNumber() == later, TIMEOUT, work, "restart from the snapshot");
            assertThat(cluster.service(other).incarnation()).as("after a restart from a snapshot")
                    .isEqualTo(incarnation);
            long eventsLater = cluster.service(leader).eventNumber();
            SpikeCluster.await(() -> cluster.service(other).eventNumber() == eventsLater, TIMEOUT, work,
                    "its records after the snapshot");
            assertThat(sameRecords(cluster, leader, other, eventsAtSnapshot + 1, eventsLater))
                    .as("the records made after the snapshot, compared with the leader's").isGreaterThan(40);
            client.close();
        }
    }

    @Test
    @DisplayName("a log in emptied directories gives no ExecID and no trade id of the log before")
    void aLogInEmptiedDirectoriesGivesNoIdOfTheLogBefore() {
        Path dir = SpikeCluster.workDir("incarnation-emptied");
        Ids before = idsOfANewLog(dir);
        Ids after = idsOfANewLog(dir);

        assertThat(before.execIds).as("the first log's reports").hasSizeGreaterThan(COMMANDS / 2);
        assertThat(before.tradeIds).as("the first log's trades").isNotEmpty();
        assertThat(after.records).as("the same records again: their numbers and fill ids repeat")
                .isEqualTo(before.records);
        assertThat(after.incarnation).as("a new log, a new incarnation").isNotEqualTo(before.incarnation);
        assertThat(after.execIds).as("no ExecID of the log before").doesNotContainAnyElementsOf(before.execIds);
        assertThat(after.tradeIds).as("no trade id of the log before").doesNotContainAnyElementsOf(before.tradeIds);
    }

    @Test
    @DisplayName("a restored log that is forked gives no id of its lost end, and records the restore boundary")
    void aRestoredLogThatIsForkedGivesNoIdOfItsLostEnd() {
        Path dir = SpikeCluster.workDir("incarnation-restored");
        Path saved = dir.resolveSibling("incarnation-restored-saved");
        try (SpikeCluster cluster = new SpikeCluster(dir, 3, new SpikeVenue(4, 1 << 12), "backoff", 2_000, 1 << 14)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Ids kept = new Ids();
            OutputStreamReader<MatchingEvent> reader = reader(cluster, client, kept);
            Runnable work = () -> {
                client.poll();
                reader.poll(256);
            };
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(11, 4);
            run(client, work, flow, COMMANDS);
            awaitDelivered(cluster, leader, reader, work);
            long incarnation = cluster.service(leader).incarnation();
            long positionSaved = cluster.service(leader).logPosition();
            long commandsSaved = cluster.service(leader).commandNumber();
            long eventsSaved = cluster.service(leader).eventNumber();
            SpikeCluster.await(() -> cluster.running().stream()
                    .allMatch(i -> cluster.service(i).commandNumber() == commandsSaved), TIMEOUT, work, "every member");
            client.close();
            reader.close();

            // Save every member's directories, as a backup would, then run on: this end is lost.
            List.of(0, 1, 2).forEach(cluster::stop);
            copy(dir, saved);
            List.of(0, 1, 2).forEach(cluster::restart);
            Ids lost = tail(cluster, eventsSaved);
            assertThat(lost.incarnation).as("the same log goes on").isEqualTo(incarnation);
            assertThat(lost.execIds).isNotEmpty().doesNotContainAnyElementsOf(kept.execIds);
            // T-0520: a consumer's place in the lost end, as it saved it: the end's last record.
            long lostThrough = cluster.service(cluster.awaitLeader(TIMEOUT)).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, 0, lostThrough, () -> { });
            List<byte[]> lostEnd = MatchingClusterOutputRecordingTest.read(cluster, 0, null, lostThrough, () -> { });
            OutputRecordingScan.Place lostPlace = OutputRecordingScan.Place.of(incarnation,
                    new UnsafeBuffer(lostEnd.get(lostEnd.size() - 1)), 0);
            assertThat(lostPlace.recordNumber()).isGreaterThan(eventsSaved);

            // Restore: the saved directories on every member, the fork, and only then the gateways.
            List.of(0, 1, 2).forEach(cluster::stop);
            for (int i = 0; i < 3; i++) {
                IoUtil.delete(dir.resolve("member-" + i).toFile(), false);
            }
            copy(saved, dir);
            List.of(0, 1, 2).forEach(cluster::restart);
            int restoredLeader = cluster.awaitLeader(TIMEOUT);
            assertThat(ForkShardLogMain.run(new String[] {cluster.ingressEndpoints(),
                    "aeron:udp?endpoint=localhost:0", "9"})).as("the command line's exit status").isZero();
            long forked = cluster.service(restoredLeader).incarnation();
            assertThat(forked).as("the fork's incarnation").isNotZero().isNotEqualTo(incarnation);
            long forkEvent = cluster.service(restoredLeader).eventNumber();
            ClusterCommandClient operator = cluster.client(9, (request, outcome, command) -> { });
            assertThat(ForkShardLogMain.fork(operator, forked)).as("run again with its number: nothing more is done")
                    .isEqualTo(forked);
            assertThat(cluster.service(restoredLeader).eventNumber()).isEqualTo(forkEvent);
            UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
            cluster.service(restoredLeader).outputRecord(forkEvent, record);
            assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                    .isEqualTo(ClusterProtocol.OUT_INCARNATION);
            int body = ClusterProtocol.OUT_BODY_OFFSET;
            assertThat(record.getLong(body)).as("the fork's parent").isEqualTo(incarnation);
            long boundary = record.getLong(body + 24);
            assertThat(boundary).as("the restore boundary is inside the restored log").isPositive()
                    .isLessThanOrEqualTo(positionSaved);
            assertThat(record.getLong(body + 16)).as("the fork entry is after the restored log's end")
                    .isGreaterThan(positionSaved);
            UnsafeBuffer lastKept = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
            cluster.service(restoredLeader).outputRecord(forkEvent - 1, lastKept);
            assertThat(boundary).as("it is where the entry of the restored log's last record ends")
                    .isEqualTo(lastKept.getLong(ClusterProtocol.OUT_POSITION_OFFSET));
            // T-0543: the fork's sender opens no epoch, so no fence record of it is in the window
            // between the restore's boundary and the fork.
            assertThat(forkEvent - 1).as("the fork's record follows the restored log's last").isEqualTo(eventsSaved);
            assertThat(ClusterProtocol.kindOf(lastKept.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                    .as("the restored log's last record is none of the fork's sender")
                    .isNotEqualTo(ClusterProtocol.OUT_FENCE);
            assertThat(operator.epoch()).as("the operator's client has no epoch").isZero();
            operator.close();

            Ids again = tail(cluster, forkEvent);
            assertThat(again.incarnation).as("every member took the fork").isEqualTo(forked);
            assertThat(cluster.running().stream().map(i -> cluster.service(i).incarnation()).distinct())
                    .containsExactly(forked);
            assertThat(again.execIds).as("the reports after the fork").isNotEmpty()
                    .doesNotContainAnyElementsOf(lost.execIds).doesNotContainAnyElementsOf(kept.execIds);
            assertThat(again.tradeIds).as("no trade id of the lost end, or of the log before")
                    .doesNotContainAnyElementsOf(lost.tradeIds).doesNotContainAnyElementsOf(kept.tradeIds);
            assertThat(again.recordNumbers).as("though the lost end's record numbers are given again")
                    .containsAnyElementsOf(lost.recordNumbers);

            // T-0520: the consumer resumes from its place in the lost end. The log now holds other
            // entries at and around that position. The reader by identity stops it at the fork, and
            // the reader of blocks is never asked for a place: no block of a replaced entry is given.
            long through = cluster.service(cluster.awaitLeader(TIMEOUT)).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, 0, through, () -> { });
            assertThat(through).as("the new end reaches past the place's record").isGreaterThan(
                    lostPlace.recordNumber());
            // T-0543: a reader that holds nothing of the lost end reads through the fork: one from the
            // recording's front, and one whose place is the restored log's last record, at the boundary.
            List<byte[]> front = MatchingClusterOutputRecordingTest.read(cluster, 0, null, through, () -> { });
            assertThat(front).as("from the front, through the fork, to the end").hasSize((int) through);
            assertThat(ClusterProtocol.kindOf(new UnsafeBuffer(front.get((int) forkEvent - 1))
                    .getInt(ClusterProtocol.OUT_KIND_OFFSET))).isEqualTo(ClusterProtocol.OUT_INCARNATION);
            for (int i = 0; i < front.size(); i++) {
                UnsafeBuffer read = new UnsafeBuffer(front.get(i));
                boolean operatorsFence = ClusterProtocol.kindOf(read.getInt(ClusterProtocol.OUT_KIND_OFFSET))
                        == ClusterProtocol.OUT_FENCE && read.getInt(ClusterProtocol.OUT_BODY_OFFSET) == 9;
                assertThat(operatorsFence).as("record %d is a fence record of the fork's sender", i + 1).isFalse();
            }
            OutputRecordingScan.Place atBoundary = OutputRecordingScan.Place.of(incarnation,
                    new UnsafeBuffer(front.get((int) eventsSaved - 1)), 0);
            assertThat(atBoundary.logPosition()).isEqualTo(boundary);
            List<byte[]> fromBoundary = MatchingClusterOutputRecordingTest.read(cluster, 0, atBoundary, through,
                    () -> { });
            assertThat(fromBoundary).as("from the boundary: the fork's record and what follows")
                    .hasSize((int) (through - eventsSaved));
            assertThat(fromBoundary.get(0)).isEqualTo(front.get((int) eventsSaved));

            List<OutputRecordingScan.Place> given = new ArrayList<>();
            try (AeronArchive archive = cluster.archive(0);
                    OutputRecordingReader blocks = OutputRecordingReader.openWithBlocks(archive,
                            cluster.replayChannel(0), 4350, 4351, MatchingClusterClientBlockTest.logRecording(cluster,
                                    0), lostPlace, (place, buffer, offset, length, entry) -> given.add(place),
                                            MatchingEventReader.SHORTEST_BODY)) {
                assertThatThrownBy(() -> SpikeCluster.await(() -> {
                    blocks.poll();
                    return false;
                }, TIMEOUT, () -> { }, "the reader to stop"))
                        .isInstanceOfSatisfying(OutputRecordingException.class, e -> assertThat(e.reason())
                                .isEqualTo(OutputRecordingException.Reason.AHEAD_OF_FORK));
            }
            assertThat(given).as("nothing was delivered, and no entry read").isEmpty();
        } finally {
            IoUtil.delete(saved.toFile(), true);
        }
    }

    @Test
    @DisplayName("a client that gives no format version cannot open a session, and writes nothing to the log")
    void aClientThatGivesNoFormatVersionCannotOpenASession() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("incarnation-credentials"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", 2_000, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            SpikeCluster.await(() -> client.incarnation() != 0L, TIMEOUT, client::poll, "a client of this release");
            ConsensusModule.Context context = cluster.member(leader).consensusModule();
            long committed = context.commitPositionCounter().get();

            // As a client of a release before T-0511 connects: no credentials.
            assertThatThrownBy(() -> AeronCluster.connect(new AeronCluster.Context()
                    .aeronDirectoryName(cluster.clientAeronDirectory())
                    .ingressChannel("aeron:udp?term-length=64k")
                    .ingressEndpoints(cluster.ingressEndpoints())
                    .egressChannel("aeron:udp?endpoint=localhost:0")))
                    .isInstanceOf(AuthenticationException.class);

            SpikeCluster.pause(200);
            assertThat(context.commitPositionCounter().get()).as("nothing of it reached the log").isEqualTo(committed);
            assertThat(cluster.service(leader).otherVersionRequests()).isZero();
            client.close();
        }
    }

    @Test
    @DisplayName("a client holds its requests after a version refusal, and proposes again when told there is none")
    void aClientHoldsItsRequestsAfterAVersionRefusal() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("incarnation-client"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", 2_000, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            List<Integer> outcomes = new java.util.ArrayList<>();
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> outcomes.add(outcome));
            Runnable work = client::poll;
            SpikeCluster.await(() -> client.incarnation() != 0L, TIMEOUT, work, "the proposal's answer");
            long incarnation = client.incarnation();
            UnsafeBuffer egress = new UnsafeBuffer(new byte[ClusterProtocol.ACK_LENGTH]);

            // A message of another release's format is not read.
            egress.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.ACK);
            egress.putInt(ClusterProtocol.ACK_OUTCOME_OFFSET, ClusterProtocol.WRONG_VERSION);
            client.onEgress(egress, 0);
            assertThat(client.wrongVersion()).isFalse();
            egress.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(99));
            client.onEgress(egress, 0);
            assertThat(outcomes).as("nor is a kind it does not know").isEmpty();

            // Told that the shard has no incarnation, it proposes again and learns it.
            egress.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.ACK));
            egress.putLong(ClusterProtocol.REQUEST_OFFSET, 1L);
            egress.putInt(ClusterProtocol.ACK_OUTCOME_OFFSET, ClusterProtocol.NO_INCARNATION);
            assertThat(client.requestDigest()).as("the incarnation is known: a request outside the outbox goes")
                    .isTrue();
            client.onEgress(egress, 0);
            assertThat(client.incarnation()).isZero();
            assertThat(client.requestBookRefresh(7L)).as("no book refresh before the incarnation is known again")
                    .isFalse();
            assertThat(client.requestReplay(1L, 2L)).as("a replay request does not wait: it is made once")
                    .isTrue();
            SpikeCluster.await(() -> client.incarnation() != 0L, TIMEOUT, work, "the proposal sent again");
            assertThat(client.incarnation()).isEqualTo(incarnation);
            assertThat(cluster.service(leader).incarnation()).isEqualTo(incarnation);

            // Refused as of another format version, it reports it and sends nothing more.
            egress.putInt(ClusterProtocol.ACK_OUTCOME_OFFSET, ClusterProtocol.WRONG_VERSION);
            client.onEgress(egress, 0);
            client.onEgress(egress, 0);
            assertThat(client.wrongVersion()).isTrue();
            assertThat(outcomes).containsExactly(ClusterProtocol.WRONG_VERSION, ClusterProtocol.WRONG_VERSION);
            long commands = cluster.service(leader).commandNumber();
            assertThat(client.sendAlive()).as("kept in the outbox").isEqualTo(1L);
            for (int i = 0; i < 200; i++) {
                work.run();
            }
            assertThat(client.unacknowledged()).as("and never sent").isEqualTo(1L);
            assertThat(client.requestBookRefresh(7L)).as("nor a request outside the outbox").isFalse();
            assertThat(client.requestReplay(1L, 2L)).isFalse();
            assertThat(client.requestOutputDestination("aeron:udp?endpoint=localhost:1")).isFalse();
            assertThat(client.requestDigest()).isFalse();
            assertThat(cluster.service(leader).commandNumber()).isEqualTo(commands);
            client.close();
        }
    }

    /// Compares two members' output records, byte for byte, and checks each record's identity against
    /// the one before: a record of the same command has the next count and its entry's position, and
    /// the first record of a later command starts again at 1 with a later position.
    ///
    /// @return how many records were compared
    private static int sameRecords(final SpikeCluster cluster, final int reference, final int member,
            final long from, final long to) {
        UnsafeBuffer one = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        UnsafeBuffer two = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        long command = 0L;
        long position = 0L;
        int count = 0;
        for (long number = from; number <= to; number++) {
            int length = cluster.service(reference).outputRecord(number, one);
            assertThat(cluster.service(member).outputRecord(number, two)).as("record %d's length", number)
                    .isEqualTo(length);
            assertThat(java.util.Arrays.copyOf(two.byteArray(), length)).as("record %d on the member that replayed",
                    number).isEqualTo(java.util.Arrays.copyOf(one.byteArray(), length));
            assertThat(one.getLong(ClusterProtocol.OUT_EVENT_OFFSET)).isEqualTo(number);
            long recordCommand = one.getLong(ClusterProtocol.OUT_COMMAND_OFFSET);
            long recordPosition = one.getLong(ClusterProtocol.OUT_POSITION_OFFSET);
            if (number == from) {
                count = one.getInt(ClusterProtocol.OUT_COUNT_OFFSET);
            } else if (recordCommand == command) {
                count++;
                assertThat(recordPosition).as("record %d: the same entry's position", number).isEqualTo(position);
            } else {
                count = 1;
                assertThat(recordCommand).as("record %d: a later command", number).isGreaterThan(command);
                assertThat(recordPosition).as("record %d: a later entry's position", number).isGreaterThan(position);
            }
            assertThat(one.getInt(ClusterProtocol.OUT_COUNT_OFFSET)).as("record %d's count in its command", number)
                    .isEqualTo(count);
            command = recordCommand;
            position = recordPosition;
        }
        return (int) (to - from + 1);
    }

    /// Runs a workload on a new log in `dir` and returns its ids.
    private static Ids idsOfANewLog(final Path dir) {
        try (SpikeCluster cluster = new SpikeCluster(dir, 3, new SpikeVenue(4, 1 << 12), "backoff", 2_000, 1 << 14)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Ids ids = new Ids();
            OutputStreamReader<MatchingEvent> reader = reader(cluster, client, ids);
            Runnable work = () -> {
                client.poll();
                reader.poll(256);
            };
            run(client, work, new SpikeWorkload.RandomFlow(3, 4), COMMANDS);
            awaitDelivered(cluster, leader, reader, work);
            ids.incarnation = cluster.service(leader).incarnation();
            client.close();
            reader.close();
            return ids;
        }
    }

    /// Runs the same commands after the saved point, as a gateway that the shard gives a new epoch, and returns the
    /// ids of the records after `fromEvent`.
    private static Ids tail(final SpikeCluster cluster, final long fromEvent) {
        int leader = cluster.awaitLeader(TIMEOUT);
        ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
        Ids ids = new Ids();
        ids.fromEvent = fromEvent;
        OutputStreamReader<MatchingEvent> reader = reader(cluster, client, ids);
        Runnable work = () -> {
            client.poll();
            reader.poll(256);
        };
        run(client, work, new SpikeWorkload.RandomFlow(13, 4), COMMANDS / 2);
        awaitDelivered(cluster, cluster.awaitLeader(TIMEOUT), reader, work);
        ids.incarnation = cluster.service(leader).incarnation();
        client.close();
        reader.close();
        return ids;
    }

    private static OutputStreamReader reader(final SpikeCluster cluster, final ClusterCommandClient client,
            final Ids ids) {
        OutputStreamReader[] own = new OutputStreamReader[1];
        own[0] = new OutputStreamReader<>(cluster.clientAeron(), cluster.outputChannel(),
                SpikeCluster.OUTPUT_STREAM_ID, new MatchingEventReader(), (eventNumber, command, event) -> {
                    if (eventNumber <= ids.fromEvent) {
                        return;
                    }
                    long incarnation = own[0].recordIncarnation();
                    ids.execIds.add(VenueIds.execId(incarnation, 0, eventNumber));
                    ids.records.add(eventNumber + ":" + event.fillId());
                    ids.recordNumbers.add(eventNumber);
                    if (event.fillId() != 0L) {
                        ids.tradeIds.add(VenueIds.tradeId(incarnation, event.fillId()));
                    }
                }, client::requestReplay);
        client.onNewLeader(own[0]::onNewLeader);
        client.onRecords(own[0]::expect);
        return own[0];
    }

    private static void run(final ClusterCommandClient client, final Runnable work,
            final SpikeWorkload.RandomFlow flow, final int commands) {
        for (int i = 0; i < commands; i++) {
            MatchingClusterDeterminismTest.send(client, flow.next(), work);
        }
        SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "every request acknowledged");
    }

    private static void awaitDelivered(final SpikeCluster cluster, final int leader, final OutputStreamReader reader,
            final Runnable work) {
        long events = cluster.service(leader).eventNumber();
        SpikeCluster.await(() -> reader.lastEventNumber() == events, TIMEOUT, work, "every record delivered");
    }

    /// Copies each member's directories (its marker, cluster log and archive), not the drivers'.
    private static void copy(final Path from, final Path to) {
        for (int i = 0; i < 3; i++) {
            Path source = from.resolve("member-" + i);
            Path target = to.resolve("member-" + i);
            try (Stream<Path> paths = Files.walk(source)) {
                for (final Path path : (Iterable<Path>) paths::iterator) {
                    Path relative = source.relativize(path);
                    if (relative.startsWith("driver")) {
                        continue;
                    }
                    Path copy = target.resolve(relative);
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(copy);
                    } else {
                        Files.createDirectories(copy.getParent());
                        Files.copy(path, copy, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /// The ids of the reports of a run.
    private static final class Ids {
        private final Set<String> execIds = new HashSet<>();
        private final Set<String> tradeIds = new HashSet<>();
        private final Set<Long> recordNumbers = new HashSet<>();
        private final Set<String> records = new HashSet<>();
        private long incarnation;
        private long fromEvent;
    }
}
