/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.Transport;
import com.soliscode.market.matching.InstrumentBookSnapshots;
import com.soliscode.market.matching.SnapshotBuffer;
import com.soliscode.market.matching.VenueSnapshots;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.aeron.DirectBufferVector;
import io.aeron.Publication;
import io.aeron.cluster.service.ClientSession;
import io.aeron.cluster.service.Cluster;
import io.aeron.logbuffer.BufferClaim;
import io.aeron.logbuffer.Header;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// ADR 041 — the matching service's handling of its log, outside a cluster: each request is given
/// to [MatchingClusteredService#onSessionMessage] as the cluster would, on one member that is not
/// started (no publication), and the venue's events, the output stream's numbering, the
/// acknowledgements and the snapshot show what it did.
@Tag("unit")
class MatchingClusteredServiceTest {

    private static final int PRODUCER = 7;
    /// T-0543: the producer of the operator's fork tool, which opens no epoch.
    private static final int FORKER = 9;
    /// T-0511: the log incarnation the harness gives each member, without a proposal.
    private static final long INCARNATION = 0x1234_5678_9ABC_DEF1L;
    private static final int MOVING = 1;
    private static final int STAYING = 2;
    private static final int TARGET_OWN = 3;
    private static final String MANUAL = "aeron:udp?control-mode=manual";

    private final UnsafeBuffer ingress = new UnsafeBuffer(BufferUtil.allocateDirectAligned(
            ClusterProtocol.MAX_MESSAGE_LENGTH, 64));
    private final ByteBuffer encodeBuffer = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_MESSAGE_LENGTH, 64);
    private final UnsafeBuffer encodeView = new UnsafeBuffer(encodeBuffer);
    private final SbeCodec codec = new SbeCodec();
    private final Header header = new Header(0, 16).buffer(new UnsafeBuffer(new byte[64])).offset(0);
    private final RecordingSession session = new RecordingSession();
    private long nextOrderId = 100;

    @Test
    @DisplayName("a producer's next request is applied and acknowledged, and its resend refused as a duplicate")
    void aProducersNextRequestIsAppliedAndItsResendRefusedAsADuplicate() {
        Member member = new Member(new int[] {MOVING});
        command(member, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.command).as("the epoch's grant took the first command number").isEqualTo(2L);
        assertThat(session.request).isEqualTo(1L);
        assertThat(session.ackEpoch).isEqualTo(member.epoch);
        assertThat(member.service.commandNumber()).isEqualTo(2L);
        assertThat(member.newAcks()).as("the order's acknowledgement").hasSize(1);
        assertThat(session.event).as("the ack names the last event").isEqualTo(member.service.eventNumber());

        command(member, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.DUPLICATE);
        assertThat(session.command).isZero();
        assertThat(member.service.commandNumber()).isEqualTo(2L);
        assertThat(member.newAcks()).as("not applied again").hasSize(1);
    }

    @Test
    @DisplayName("a request of another epoch than the one given, and one beyond the next, are refused")
    void aStaleEpochAndAGapAreRefused() {
        Member member = new Member(new int[] {MOVING});
        int first = member.epoch;
        int second = member.open();
        assertThat(second).as("each grant is higher").isGreaterThan(first);
        command(member, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        commandIn(member, first, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).as("the epoch before the grant").isEqualTo(ClusterProtocol.STALE_EPOCH);
        commandIn(member, first, 2, order(MOVING, 0, 100));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.STALE_EPOCH);
        commandIn(member, second + 1, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).as("an epoch that the shard never gave").isEqualTo(ClusterProtocol.STALE_EPOCH);
        commandIn(member, 0, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).as("no epoch at all").isEqualTo(ClusterProtocol.STALE_EPOCH);
        command(member, 5, order(MOVING, 0, 100));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.GAP);
        assertThat(member.service.commandNumber()).as("two grants and one order").isEqualTo(3L);
        assertThat(member.newAcks()).hasSize(1);
    }

    @Test
    @DisplayName("a collar change is numbered as a command, writes no record and is part of the state")
    void aCollarIsNumberedAsACommand() {
        Member member = new Member(new int[] {MOVING});
        long events = member.service.eventNumber();
        ingress.putInt(ClusterProtocol.HEADER_LENGTH, 1);
        ingress.putInt(ClusterProtocol.HEADER_LENGTH + 4, 250);
        ingress.putInt(ClusterProtocol.HEADER_LENGTH + 8, 0);
        member.send(ClusterProtocol.COLLAR, 1, 12);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.command).isEqualTo(2L);
        assertThat(member.service.eventNumber()).isEqualTo(events);

        Member restored = new Member(new int[] {MOVING});
        restored.service.restoreState(member.service.snapshotState(), restored.venue);
        assertThat(digest(restored)).as("the collar is part of the state").isEqualTo(digest(member));
        // The same number of commands and records, and no collar: a cancel of a move that is not on.
        Member withoutCollar = new Member(new int[] {MOVING});
        withoutCollar.migrate(ClusterProtocol.MIGRATE_CANCEL, 1, MOVING, 0);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(withoutCollar.service.commandNumber()).isEqualTo(member.service.commandNumber());
        assertThat(withoutCollar.service.eventNumber()).isEqualTo(member.service.eventNumber());
        assertThat(digest(withoutCollar)).isNotEqualTo(digest(member));
    }

    @Test
    @DisplayName("an acknowledgement the session does not take is offered three times, then left to the resend")
    void anAcknowledgementIsOfferedThreeTimes() {
        Member member = new Member(new int[] {MOVING});
        session.result = Publication.BACK_PRESSURED;
        member.send(ClusterProtocol.ALIVE, 1, 0);
        assertThat(session.offers).isEqualTo(3);
        session.result = 64L;
        member.send(ClusterProtocol.ALIVE, 2, 0);
        assertThat(session.offers).isEqualTo(4);
    }

    @Test
    @DisplayName("requests outside the outbox get no acknowledgement, and only one that writes output takes a number")
    void requestsOutsideTheOutboxAreNotAcknowledged() {
        Member member = new Member(new int[] {MOVING});
        command(member, 1, order(MOVING, 0, 100));
        int offers = session.offers;
        long events = member.service.eventNumber();

        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 77L);
        member.control(ClusterProtocol.BOOK_REFRESH, 8);
        assertThat(member.service.eventNumber()).as("at least the end of the refresh").isGreaterThan(events);
        assertThat(member.service.commandNumber()).as("T-0511: a refresh writes records, so it takes a number")
                .isEqualTo(3L);
        events = member.service.eventNumber();

        member.control(99, 0);
        assertThat(member.service.eventNumber()).as("an unknown kind is ignored").isEqualTo(events);

        assertThat(member.service.stateDigest()).isZero();
        member.control(MatchingClusteredService.DIGEST, 0);
        assertThat(member.service.stateDigest()).isNotZero();
        assertThat(member.service.canonicalDigest()).isNotZero();
        assertThat(member.service.digestCommandNumber()).isEqualTo(3L);

        assertThat(member.service.commandNumber()).as("an unknown kind and a digest take none").isEqualTo(3L);
        assertThat(session.offers).as("none acknowledged").isEqualTo(offers);
    }

    @Test
    @DisplayName("a replay request is served outside the log: no command number, no acknowledgement")
    void aReplayRequestIsServedOutsideTheLog() {
        Member member = new Member(new int[] {MOVING});
        member.service.onRoleChange(Cluster.Role.LEADER);
        assertThat(member.service.role()).isEqualTo(Cluster.Role.LEADER);
        command(member, 1, order(MOVING, 0, 100));
        int offers = session.offers;
        long events = member.service.eventNumber();

        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 1L);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH + 8, Long.MAX_VALUE);
        member.control(ClusterProtocol.REPLAY, 16);
        assertThat(member.service.doBackgroundWork(0L)).as("no publication to replay to").isZero();
        assertThat(member.service.outputOfferFailures()).as("nothing to offer to is no failure").isZero();
        assertThat(member.service.commandNumber()).isEqualTo(2L);
        assertThat(member.service.eventNumber()).isEqualTo(events);
        assertThat(session.offers).isEqualTo(offers);
        assertThat(session.refusals).as("the ring holds the first record: not refused").isZero();
        assertThat(member.service.replayRefusals()).isZero();

        member.service.onRoleChange(Cluster.Role.FOLLOWER);
        assertThat(member.service.role()).isEqualTo(Cluster.Role.FOLLOWER);
        assertThat(member.service.doBackgroundWork(0L)).as("a follower drops the replay").isZero();
    }

    @Test
    @DisplayName("a consumer added through the log joins the destinations the output starts with, once")
    void aConsumerAddedThroughTheLogJoinsTheStartingDestinations() {
        Member member = new Member(new int[] {MOVING}, MANUAL, List.of("aeron:udp?endpoint=a:1"));
        addDestination(member, "aeron:udp?endpoint=a:1");
        addDestination(member, "aeron:udp?endpoint=b:2");
        addDestination(member, "aeron:udp?endpoint=b:2");
        assertThat(member.service.startDestinations()).containsExactly("aeron:udp?endpoint=a:1",
                "aeron:udp?endpoint=b:2");

        Member restored = new Member(new int[] {MOVING}, MANUAL, List.of("aeron:udp?endpoint=b:2"));
        restored.service.restoreState(member.service.snapshotState(), restored.venue);
        assertThat(restored.service.startDestinations()).as("from the snapshot, once")
                .containsExactly("aeron:udp?endpoint=b:2");

        Member single = new Member(new int[] {MOVING}, "aeron:udp?endpoint=c:3", List.of());
        addDestination(single, "aeron:udp?endpoint=b:2");
        assertThat(single.service.startDestinations()).as("a channel naming its one consumer").isEmpty();
    }

    @Test
    @DisplayName("a snapshot restores the commands, events, marks, collar, destinations, moves and books")
    void aSnapshotRestoresTheState() {
        Member member = new Member(new int[] {MOVING, STAYING}, MANUAL, List.of());
        command(member, 1, order(MOVING, 0, 100));
        command(member, 2, order(STAYING, 1, 105));
        addDestination(member, "aeron:udp?endpoint=b:2");
        member.migrate(ClusterProtocol.MIGRATE_BEGIN, 3, MOVING, 0);
        loadChunk(member, 4, STAYING + 10, 5L, 900, 0, new byte[400]);

        List<UnsafeBuffer> fragments = new ArrayList<>();
        MatchingClusteredService.writeSnapshot((buffer, offset, length) -> {
            UnsafeBuffer copy = new UnsafeBuffer(new byte[length]);
            copy.putBytes(0, buffer, offset, length);
            fragments.add(copy);
            return 64L;
        }, member.service.snapshotState());
        MatchingClusteredService.SnapshotAssembler assembler = new MatchingClusteredService.SnapshotAssembler();
        for (final UnsafeBuffer fragment : fragments) {
            assertThat(assembler.complete()).isFalse();
            assembler.onFragment(fragment, 0, fragment.capacity(), header);
        }
        assertThat(assembler.complete()).isTrue();

        Member restored = new Member(new int[] {MOVING, STAYING}, MANUAL, List.of());
        restored.service.restoreState(assembler.bytes(), restored.venue);
        restored.epoch = member.epoch; // the marks of the snapshot hold the source's epoch
        assertThat(restored.service.commandNumber()).as("the grant and four requests").isEqualTo(5L);
        assertThat(restored.service.eventNumber()).isEqualTo(member.service.eventNumber());
        assertThat(restored.service.startDestinations()).containsExactly("aeron:udp?endpoint=b:2");
        assertThat(digest(restored)).isEqualTo(digest(member));
        assertThat(restored.service.canonicalDigest()).isEqualTo(member.service.canonicalDigest());

        command(restored, 4, order(MOVING, 0, 100));
        assertThat(session.outcome).as("the marks came back").isEqualTo(ClusterProtocol.DUPLICATE);
        long events = restored.service.eventNumber();
        loadChunk(restored, 5, STAYING + 10, 5L, 900, 400, new byte[400]);
        assertThat(restored.service.eventNumber()).as("the arrival came back: its next chunk is taken")
                .isEqualTo(events);
        long before = restored.service.eventNumber();
        int acks = restored.newAcks().size();
        command(restored, 6, order(MOVING, 0, 101));
        assertThat(restored.newAcks()).hasSize(acks + 1);
        assertThat(restored.service.eventNumber() - before).as("the tap came back: one tap record more")
                .isEqualTo(eventsOf(restored, acks) + 1);
    }

    @Test
    @DisplayName("a snapshot of a version before the log incarnation is refused, never read")
    void aSnapshotOfAnEarlierVersionIsRefused() {
        Member source = new Member(new int[] {MOVING});
        command(source, 1, order(MOVING, 0, 100));
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(false);
        out.putInt(MatchingClusteredService.SNAPSHOT_MAGIC).putInt(2).putLong(1L).putLong(41L);
        out.putBoolean(false).putInt(0).putInt(0).putInt(0);
        new ProducerMarks().write(out);
        out.putInt(0).putInt(0).putInt(0).putInt(0);
        VenueSnapshots.write(out, 1L, source.venue.instruments(), source.venue.admin());

        Member restored = new Member(new int[] {MOVING});
        long commandsBefore = restored.service.commandNumber();
        long eventsBefore = restored.service.eventNumber();
        assertThatThrownBy(() -> restored.service.restoreState(out.toByteArray(), restored.venue))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version 2").hasMessageContaining("reads version 8 only");
        assertThat(restored.service.commandNumber()).as("nothing of it was read").isEqualTo(commandsBefore);
        assertThat(restored.service.eventNumber()).isEqualTo(eventsBefore);
    }

    @Test
    @DisplayName("a snapshot of another kind, version or command is refused")
    void anUnsupportedSnapshotIsRefused() {
        Member source = new Member(new int[] {MOVING});
        byte[] good = source.service.snapshotState();
        byte[] wrongMagic = good.clone();
        wrongMagic[0] ^= 1;
        byte[] newer = good.clone();
        new UnsafeBuffer(newer).putInt(4, 9);
        byte[] beforeTokens = good.clone();
        new UnsafeBuffer(beforeTokens).putInt(4, 7); // T-0522's: no lease tokens in its marks (T-0588)
        byte[] beforeSessions = good.clone();
        new UnsafeBuffer(beforeSessions).putInt(4, 6); // T-0543's: no sessions in its book entries (T-0522)
        byte[] beforeGivenEpochs = good.clone();
        new UnsafeBuffer(beforeGivenEpochs).putInt(4, 5); // T-0539's: its marks hold producers' own epochs (T-0543)
        byte[] older = good.clone();
        new UnsafeBuffer(older).putInt(4, 3); // the version before T-0511
        byte[] beforeRecording = good.clone();
        new UnsafeBuffer(beforeRecording).putInt(4, 4); // T-0511's: no fork record numbers (T-0533)
        byte[] laterCommand = good.clone();
        new UnsafeBuffer(laterCommand).putLong(8, 5L);
        for (final byte[] bytes : List.of(wrongMagic, newer, beforeTokens, beforeSessions, beforeGivenEpochs, older,
                beforeRecording)) {
            Member member = new Member(new int[] {MOVING});
            assertThatThrownBy(() -> member.service.restoreState(bytes, member.venue))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("atching service snapshot");
        }
        Member previous = new Member(new int[] {MOVING});
        assertThatThrownBy(() -> previous.service.restoreState(beforeGivenEpochs, previous.venue))
                .as("T-0543: a snapshot of version 5, whose marks hold the producers' own epochs")
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("version 5")
                .hasMessageContaining("reads version 8 only");
        Member member = new Member(new int[] {MOVING});
        assertThatThrownBy(() -> member.service.restoreState(laterCommand, member.venue))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("venue at command 1, service at 5");

        UnsafeBuffer notASnapshot = new UnsafeBuffer(new byte[8]);
        assertThatThrownBy(() -> new MatchingClusteredService.SnapshotAssembler().onFragment(notASnapshot, 0, 8,
                header)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a snapshot part is offered until the publication takes it, and refused if it is closed or full")
    void aSnapshotPartIsOfferedUntilTaken() {
        UnsafeBuffer part = new UnsafeBuffer(new byte[8]);
        long[] results = {Publication.BACK_PRESSURED, Publication.ADMIN_ACTION, 64L};
        int[] offers = {0};
        MatchingClusteredService.offerFully((buffer, offset, length) -> results[offers[0]++], part, 0, 8);
        assertThat(offers[0]).isEqualTo(3);
        assertThatThrownBy(() -> MatchingClusteredService.offerFully((buffer, offset, length) -> Publication.CLOSED,
                part, 0, 8)).isInstanceOf(IllegalStateException.class).hasMessageContaining("refused");
        assertThatThrownBy(() -> MatchingClusteredService.offerFully(
                (buffer, offset, length) -> Publication.MAX_POSITION_EXCEEDED, part, 0, 8))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("the source copies an instrument, taps its commands only, fences it once and refuses the rest")
    void theSourceCopiesTapsAndFences() {
        Member source = new Member(new int[] {MOVING, STAYING});
        command(source, 1, order(MOVING, 0, 100));

        long events = source.service.eventNumber();
        source.migrate(ClusterProtocol.MIGRATE_BEGIN, 2, 9, 0);
        assertThat(source.service.eventNumber() - events).as("an instrument not on the shard: refused").isOne();

        events = source.service.eventNumber();
        source.migrate(ClusterProtocol.MIGRATE_BEGIN, 3, MOVING, 0);
        assertThat(source.service.eventNumber() - events).as("the copy, in chunks").isPositive();
        events = source.service.eventNumber();
        source.migrate(ClusterProtocol.MIGRATE_BEGIN, 4, MOVING, 0);
        assertThat(source.service.eventNumber() - events).as("already moving: refused").isOne();

        int acks = source.newAcks().size();
        events = source.service.eventNumber();
        command(source, 5, order(STAYING, 0, 100));
        assertThat(source.service.eventNumber() - events).as("another instrument: not tapped")
                .isEqualTo(eventsOf(source, acks));
        acks = source.newAcks().size();
        events = source.service.eventNumber();
        command(source, 6, order(MOVING, 0, 100));
        assertThat(source.service.eventNumber() - events).as("the moving instrument: tapped")
                .isEqualTo(eventsOf(source, acks) + 1);

        events = source.service.eventNumber();
        source.migrate(ClusterProtocol.MIGRATE_FENCE, 7, MOVING, 0);
        assertThat(source.service.eventNumber() - events).as("the fence record").isOne();
        assertThat(source.venue.instruments().isRetired(MOVING)).isTrue();
        events = source.service.eventNumber();
        source.migrate(ClusterProtocol.MIGRATE_FENCE, 8, MOVING, 0);
        assertThat(source.service.eventNumber() - events).as("not being copied: refused").isOne();
    }

    @Test
    @DisplayName("a cancelled move stops the source's tap")
    void aCancelledMoveStopsTheTap() {
        Member source = new Member(new int[] {MOVING});
        source.migrate(ClusterProtocol.MIGRATE_BEGIN, 1, MOVING, 0);
        long events = source.service.eventNumber();
        source.migrate(ClusterProtocol.MIGRATE_CANCEL, 2, MOVING, 0);
        assertThat(source.service.eventNumber()).as("no record").isEqualTo(events);
        int acks = source.newAcks().size();
        command(source, 3, order(MOVING, 0, 100));
        assertThat(source.service.eventNumber() - events).as("not tapped").isEqualTo(eventsOf(source, acks));
        assertThat(source.venue.instruments().isRetired(MOVING)).isFalse();
    }

    @Test
    @DisplayName("the target restores the copy as a shadow, applies the source's commands muted, and takes it over")
    void theTargetRestoresAppliesAndActivates() {
        Member origin = new Member(new int[] {MOVING});
        command(origin, 1, order(MOVING, 0, 100));
        byte[] copy = new InstrumentBookSnapshots(origin.venue.instruments()).snapshot(MOVING).body();
        long copiedAt = 1L;
        Member target = new Member(new int[] {TARGET_OWN});
        long request = 0;

        long events = target.service.eventNumber();
        loadChunk(target, ++request, MOVING, copiedAt, copy.length, ClusterProtocol.MIG_CHUNK, new byte[10]);
        assertThat(target.service.eventNumber() - events).as("a chunk before the first: refused").isOne();
        applyTap(target, ++request, MOVING, 2L, order(MOVING, 0, 99));
        assertThat(target.service.eventNumber() - events).as("a command before the copy: refused").isEqualTo(2);

        events = target.service.eventNumber();
        loadCopy(target, request, MOVING, copiedAt, copy);
        request += chunks(copy);
        assertThat(target.service.eventNumber() - events).as("the loaded record").isOne();
        assertThat(target.venue.instruments().isShadow(MOVING)).isTrue();

        events = target.service.eventNumber();
        loadChunk(target, ++request, MOVING, copiedAt, copy.length, 0, slice(copy, 0));
        loadChunk(target, ++request, MOVING, copiedAt, copy.length, ClusterProtocol.MIG_CHUNK, new byte[10]);
        assertThat(target.service.eventNumber() - events).as("already arrived: both refused").isEqualTo(2);

        events = target.service.eventNumber();
        MutableMatchingCommand resting = order(MOVING, 0, 101);
        applyTap(target, ++request, MOVING, copiedAt, order(MOVING, 0, 98));
        applyTap(target, ++request, MOVING, 2L, resting);
        applyTap(target, ++request, MOVING, 2L, order(MOVING, 0, 97));
        assertThat(target.service.eventNumber()).as("muted, and a resend ignored").isEqualTo(events);
        assertThat(target.newAcks()).as("only the source's new command applied")
                .containsExactly(resting.orderId());

        request(target, ClusterProtocol.MIGRATE_ACTIVATE, ++request, MOVING, 1L);
        assertThat(target.service.eventNumber() - events).as("behind the source: refused").isOne();
        assertThat(target.venue.instruments().isShadow(MOVING)).isTrue();
        events = target.service.eventNumber();
        request(target, ClusterProtocol.MIGRATE_ACTIVATE, ++request, MOVING, 2L);
        assertThat(target.service.eventNumber() - events).as("the activated record").isOne();
        assertThat(target.venue.instruments().isShadow(MOVING)).isFalse();

        MutableMatchingCommand sell = order(MOVING, 1, 101);
        command(target, ++request, sell);
        assertThat(target.fills()).as("the sell fills against the bid applied while catching up")
                .contains(sell.orderId(), resting.orderId());

        events = target.service.eventNumber();
        target.migrate(ClusterProtocol.MIGRATE_ACTIVATE, ++request, MOVING, 0);
        assertThat(target.service.eventNumber() - events).as("nothing arriving: refused").isOne();
    }

    @Test
    @DisplayName("a chunk of another copy, past the next, or beyond the copy's length is refused; a new copy restarts")
    void aChunkOutOfOrderIsRefused() {
        Member target = new Member(new int[] {TARGET_OWN});
        loadChunk(target, 1, MOVING, 5L, 600, 0, new byte[400]);
        long events = target.service.eventNumber();
        loadChunk(target, 2, MOVING, 6L, 600, 400, new byte[100]);
        assertThat(target.service.eventNumber() - events).as("another copy's chunk").isOne();
        loadChunk(target, 3, MOVING, 5L, 600, 500, new byte[50]);
        assertThat(target.service.eventNumber() - events).as("a chunk past the next").isEqualTo(2);
        loadChunk(target, 4, MOVING, 5L, 600, 400, new byte[300]);
        assertThat(target.service.eventNumber() - events).as("beyond the copy's length").isEqualTo(3);
        loadChunk(target, 5, MOVING, 5L, 600, 400, new byte[100]);
        assertThat(target.service.eventNumber() - events).as("the next chunk is still taken").isEqualTo(3);

        Member origin = new Member(new int[] {MOVING});
        byte[] copy = new InstrumentBookSnapshots(origin.venue.instruments()).snapshot(MOVING).body();
        loadCopy(target, 5, MOVING, 7L, copy);
        assertThat(target.service.eventNumber() - events).as("a new copy restarts the arrival, and arrives")
                .isEqualTo(4);
        assertThat(target.venue.instruments().isShadow(MOVING)).isTrue();
    }

    @Test
    @DisplayName("a copy of an instrument the target holds, or a shadow asked to move on, is refused")
    void aCopyOfAnInstrumentTheTargetHoldsIsRefused() {
        Member origin = new Member(new int[] {TARGET_OWN, MOVING});
        byte[] own = new InstrumentBookSnapshots(origin.venue.instruments()).snapshot(TARGET_OWN).body();
        byte[] moving = new InstrumentBookSnapshots(origin.venue.instruments()).snapshot(MOVING).body();
        Member target = new Member(new int[] {TARGET_OWN});
        long events = target.service.eventNumber();
        loadCopy(target, 0, TARGET_OWN, 1L, own);
        long request = chunks(own);
        assertThat(target.service.eventNumber() - events).as("already on the shard: refused").isOne();
        events = target.service.eventNumber();
        loadCopy(target, request, TARGET_OWN, 1L, own);
        request += chunks(own);
        assertThat(target.service.eventNumber() - events).as("and again: the failed arrival was dropped")
                .isOne();

        loadCopy(target, request, MOVING, 1L, moving);
        request += chunks(moving);
        events = target.service.eventNumber();
        target.migrate(ClusterProtocol.MIGRATE_BEGIN, ++request, MOVING, 0);
        assertThat(target.service.eventNumber() - events).as("a shadow cannot move on").isOne();

        events = target.service.eventNumber();
        target.migrate(ClusterProtocol.MIGRATE_CANCEL, ++request, MOVING, 0);
        assertThat(target.service.eventNumber()).isEqualTo(events);
        assertThat(target.venue.instruments().shadowInstruments()).as("the copy dropped").doesNotContain(MOVING);
        applyTap(target, ++request, MOVING, 2L, order(MOVING, 0, 99));
        assertThat(target.service.eventNumber() - events).as("nothing arriving any more: refused").isOne();
    }

    // ---- T-0511: the log incarnation, the record's identity, the format version, the fill id's range ----

    @Test
    @DisplayName("a request before the log has an incarnation is refused, and the first proposal sets it")
    void aRequestBeforeTheIncarnationIsRefusedAndTheFirstProposalSetsIt() {
        Member member = new Member(new int[] {MOVING}, MANUAL, List.of(), false);
        long events = member.service.eventNumber();

        command(member, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.NO_INCARNATION);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 77L);
        member.control(ClusterProtocol.BOOK_REFRESH, 8);
        assertThat(member.service.commandNumber()).as("neither took a command number").isZero();
        assertThat(member.service.eventNumber()).as("no record without an incarnation").isEqualTo(events);
        assertThat(member.newAcks()).isEmpty();

        propose(member, 0L);
        propose(member, -1L);
        assertThat(member.service.incarnation()).as("0 and -1 are never incarnations").isZero();
        propose(member, 0xABCDEFL);
        assertThat(member.service.incarnation()).isEqualTo(0xABCDEFL);
        assertThat(session.replyIncarnation).as("the proposer is told").isEqualTo(0xABCDEFL);
        assertThat(member.service.commandNumber()).as("the incarnation's record has a command number").isEqualTo(1L);
        assertThat(member.service.eventNumber()).as("its record").isEqualTo(events + 1);
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        member.service.outputRecord(events + 1, record);
        assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                .isEqualTo(ClusterProtocol.OUT_INCARNATION);
        assertThat(record.getLong(ClusterProtocol.OUT_INCARNATION_OFFSET)).isEqualTo(0xABCDEFL);
        assertThat(record.getLong(ClusterProtocol.OUT_BODY_OFFSET)).as("no parent").isZero();
        assertThat(record.getLong(ClusterProtocol.OUT_BODY_OFFSET + 8)).as("its first command").isEqualTo(1L);

        propose(member, 0x999L);
        assertThat(member.service.incarnation()).as("a later proposal changes nothing").isEqualTo(0xABCDEFL);
        assertThat(session.replyIncarnation).as("and is told the one the shard has").isEqualTo(0xABCDEFL);
        assertThat(member.service.commandNumber()).isEqualTo(1L);

        member.open();
        command(member, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).as("the request sent again").isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.command).as("after the incarnation's record and the epoch's grant").isEqualTo(3L);
    }

    @Test
    @DisplayName("every record carries its identity and its entry's position, and two members make the same records")
    void everyRecordCarriesItsIdentityAndTwoMembersMakeTheSameRecords() {
        Member first = new Member(new int[] {MOVING});
        Member second = new Member(new int[] {MOVING});
        for (final Member member : List.of(first, second)) {
            nextOrderId = 500;
            member.service.shard(3);
            command(member, 1, order(MOVING, 0, 100));
            command(member, 2, order(MOVING, 1, 100)); // crosses: fills on both orders
            ingress.putLong(ClusterProtocol.HEADER_LENGTH, 77L);
            member.control(ClusterProtocol.BOOK_REFRESH, 8);
        }
        long last = first.service.eventNumber();
        assertThat(second.service.eventNumber()).isEqualTo(last);
        UnsafeBuffer one = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        UnsafeBuffer two = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        long command = 0;
        int count = 0;
        int records = 0;
        for (long number = 1; number <= last; number++) {
            int length = first.service.outputRecord(number, one);
            assertThat(second.service.outputRecord(number, two)).isEqualTo(length);
            assertThat(two.byteArray()).as("record %d on the second member", number).startsWith(
                    Arrays.copyOf(one.byteArray(), length));
            if (one.getLong(ClusterProtocol.OUT_COMMAND_OFFSET) <= 1L) {
                // The harness starts the venue outside any entry (command 0), and the producer's epoch
                // was given (command 1) before the test set the member's shard.
                continue;
            }
            records++;
            assertThat(one.getLong(ClusterProtocol.OUT_EVENT_OFFSET)).isEqualTo(number);
            assertThat(one.getLong(ClusterProtocol.OUT_INCARNATION_OFFSET)).isEqualTo(INCARNATION);
            assertThat(one.getInt(ClusterProtocol.OUT_SHARD_OFFSET)).isEqualTo(3);
            assertThat(one.getLong(ClusterProtocol.OUT_POSITION_OFFSET)).isEqualTo(header.position());
            long recordCommand = one.getLong(ClusterProtocol.OUT_COMMAND_OFFSET);
            count = recordCommand == command ? count + 1 : 1;
            command = recordCommand;
            assertThat(one.getInt(ClusterProtocol.OUT_COUNT_OFFSET)).as("record %d's count in command %d", number,
                    command).isEqualTo(count);
        }
        assertThat(command).as("the refresh took the fourth command number, after the grant and two orders")
                .isEqualTo(4L);
        assertThat(records).as("the two orders' and the refresh's records").isGreaterThan(4);
    }

    @Test
    @DisplayName("a fork starts a new incarnation with its restore boundary; a repeat, 0 and a clash change nothing")
    void aForkStartsANewIncarnation() {
        Member member = new Member(new int[] {MOVING});
        command(member, 1, order(MOVING, 0, 100));
        propose(member, 0x1L);
        assertThat(session.replyBoundary).as("the last entry that wrote output").isEqualTo(header.position());
        long events = member.service.eventNumber();
        int grantOffers = session.grantOffers;

        fork(member, 0x7777L, 4_096L);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.request).as("T-0543: a fork is not numbered: its outcome is of request 0").isZero();
        assertThat(session.ackEpoch).as("and of no epoch").isZero();
        assertThat(session.command).as("the grant, the order, the fork").isEqualTo(3L);
        assertThat(session.grantOffers).as("the fork's sender was given no epoch").isEqualTo(grantOffers);
        assertThat(member.service.incarnation()).isEqualTo(0x7777L);
        assertThat(member.service.eventNumber()).as("one record: no fence record before the fork's")
                .isEqualTo(events + 1);
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        member.service.outputRecord(events + 1, record);
        assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                .isEqualTo(ClusterProtocol.OUT_INCARNATION);
        assertThat(record.getLong(ClusterProtocol.OUT_INCARNATION_OFFSET)).as("under the new one").isEqualTo(0x7777L);
        int body = ClusterProtocol.OUT_BODY_OFFSET;
        assertThat(record.getLong(body)).as("its parent").isEqualTo(INCARNATION);
        assertThat(record.getLong(body + 8)).as("its first command").isEqualTo(3L);
        assertThat(record.getLong(body + 16)).as("the fork entry's position").isEqualTo(header.position());
        assertThat(record.getLong(body + 24)).as("the restore boundary it named").isEqualTo(4_096L);

        // T-0543: the same fork again (its answer was lost) is a repeat of one that was applied.
        fork(member, 0x7777L, 0L);
        assertThat(session.outcome).as("a fork to the incarnation that the log is in").isEqualTo(
                ClusterProtocol.DUPLICATE);
        assertThat(session.command).as("it takes no command number").isZero();
        assertThat(member.service.commandNumber()).isEqualTo(3L);
        assertThat(member.service.eventNumber()).as("and writes nothing").isEqualTo(events + 1);

        // A refused fork takes one command number, as every member's does, and writes nothing.
        long[] refused = {0L, -1L, 0x7777L | (1L << 61), INCARNATION};
        String[] why = {"0 is never an incarnation", "nor -1, FIXP's null",
            "the low 60 bits of one the log has had", "the parent's number"};
        for (int i = 0; i < refused.length; i++) {
            fork(member, refused[i], 0L);
            assertThat(session.outcome).as(why[i]).isEqualTo(ClusterProtocol.REFUSED);
            assertThat(session.command).as("it takes a command number").isEqualTo(4L + i);
            assertThat(member.service.eventNumber()).as("and writes no record").isEqualTo(events + 1);
        }
        assertThat(member.service.incarnation()).isEqualTo(0x7777L);

        // The fork's sender has no epoch: a numbered request of it is refused, and no fence record is its.
        member.sendAs(FORKER, ClusterProtocol.ALIVE, 0, 1L, 0);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.STALE_EPOCH);
        for (long number = 1; number <= member.service.eventNumber(); number++) {
            member.service.outputRecord(number, record);
            boolean fence = ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET))
                    == ClusterProtocol.OUT_FENCE;
            assertThat(fence && record.getInt(body) == FORKER).as("record %d is a fence record of the fork's sender",
                    number).isFalse();
        }

        command(member, 2, order(MOVING, 0, 101));
        assertThat(session.outcome).as("the producer's requests go on: the forks took none of its numbers")
                .isEqualTo(ClusterProtocol.APPLIED);
        member.service.outputRecord(member.service.eventNumber(), record);
        assertThat(record.getLong(ClusterProtocol.OUT_INCARNATION_OFFSET)).as("a later record").isEqualTo(0x7777L);

        Member restored = new Member(new int[] {MOVING}, MANUAL, List.of(), false);
        restored.service.restoreState(member.service.snapshotState(), restored.venue);
        assertThat(restored.service.incarnation()).as("the incarnation is in the snapshot").isEqualTo(0x7777L);
        fork(restored, INCARNATION | (1L << 62), 0L);
        assertThat(session.outcome).as("and so is the list of those before").isEqualTo(ClusterProtocol.REFUSED);
        fork(restored, 0x7777L, 0L);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.DUPLICATE);
        propose(restored, 0x1L);
        assertThat(session.replyBoundary).as("and the last output's position").isEqualTo(header.position());
    }

    @Test
    @DisplayName("T-0543: a fork of a log with no incarnation is answered so, and one of a wrong length is dropped")
    void aForkOfALogWithNoIncarnationIsAnsweredSo() {
        Member member = new Member(new int[] {MOVING}, MANUAL, List.of(), false);
        long events = member.service.eventNumber();

        fork(member, 0x7777L, 0L);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.NO_INCARNATION);
        assertThat(session.request).isZero();
        assertThat(session.command).isZero();
        assertThat(member.service.incarnation()).isZero();
        assertThat(member.service.commandNumber()).as("nothing is written without an incarnation").isZero();
        assertThat(member.service.eventNumber()).isEqualTo(events);

        member.service.incarnationForTest(INCARNATION);
        int offers = session.offers;
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 0x7777L);
        member.controlAs(FORKER, ClusterProtocol.FORK, 15);
        assertThat(session.offers).as("a fork too short to hold its numbers is dropped, not answered")
                .isEqualTo(offers);
        assertThat(member.service.malformedRequests()).isEqualTo(1L);
        assertThat(member.service.incarnation()).isEqualTo(INCARNATION);
        assertThat(member.service.commandNumber()).isZero();
    }

    @Test
    @DisplayName("a request of another format version is refused, counted, and changes nothing")
    void aRequestOfAnotherFormatVersionIsRefused() {
        Member member = new Member(new int[] {MOVING});
        command(member, 1, order(MOVING, 0, 100));
        long canonical = canonicalDigest(member);
        long events = member.service.eventNumber();

        int length = codec.encode(order(MOVING, 1, 100), encodeBuffer, 0);
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH, encodeView, 0, length);
        member.sendRaw(ClusterProtocol.COMMAND, 2, length);
        assertThat(session.outcome).as("version 0, as a release before T-0511 writes").isEqualTo(
                ClusterProtocol.WRONG_VERSION);
        assertThat(session.request).isEqualTo(2L);
        assertThat(member.service.otherVersionRequests()).isEqualTo(1L);
        assertThat(member.service.commandNumber()).isEqualTo(2L);
        assertThat(member.service.eventNumber()).isEqualTo(events);
        assertThat(canonicalDigest(member)).as("the venue is unchanged").isEqualTo(canonical);

        // T-0543: and so is a request of format 2, the release before (a header of 20 bytes).
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH, encodeView, 0, length);
        member.sendRaw(2 << 24 | ClusterProtocol.COMMAND, 2, length);
        assertThat(session.outcome).as("version 2, T-0520's").isEqualTo(ClusterProtocol.WRONG_VERSION);
        assertThat(member.service.otherVersionRequests()).isEqualTo(2L);
        assertThat(member.service.commandNumber()).isEqualTo(2L);
        assertThat(member.service.eventNumber()).isEqualTo(events);
        assertThat(canonicalDigest(member)).isEqualTo(canonical);

        command(member, 2, order(MOVING, 0, 101));
        assertThat(session.outcome).as("the producer's mark did not move").isEqualTo(ClusterProtocol.APPLIED);
    }

    @Test
    @DisplayName("past the fill id's range nothing reaches the engine, and orders and cancels are answered")
    void pastTheFillIdsRangeNothingReachesTheEngine() {
        Member member = new Member(new int[] {MOVING});
        MutableMatchingCommand resting = order(MOVING, 0, 100);
        command(member, 1, resting);
        long restingOrder = resting.orderId();
        member.service.commandNumberForTest(ClusterProtocol.FILL_ID_COMMAND_LIMIT);
        assertThat(member.service.commandRangeUsed()).isEqualTo(1.0);
        byte[] venueBefore = venueBytes(member);
        int fillsBefore = member.fills().size();

        MutableMatchingCommand crossing = order(MOVING, 1, 100).clOrdId("C-CROSS");
        command(member, 2, crossing);
        assertThat(session.outcome).as("a done request").isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.command).isEqualTo(ClusterProtocol.FILL_ID_COMMAND_LIMIT + 1);
        MatchingEvent reject = lastEvent(member);
        assertThat(reject.orderId()).isEqualTo(crossing.orderId());
        assertThat(reject.clOrdId()).as("the command's ClOrdID, copied from its bytes").isEqualTo("C-CROSS");
        assertThat(reject.execType()).isEqualTo(ExecType.REJECTED.wireValue());
        assertThat(reject.leavesQuantity()).isEqualTo(10L);
        assertThat(reject.isRequestRefusal()).as("a new order's reject").isFalse();
        assertThat(reject.refusalReason()).isEqualTo(RefusalReason.COMMAND_RANGE.wireValue());
        assertThat(member.fills()).as("no fill: the engine never saw it").hasSize(fillsBefore);

        MutableMatchingCommand cancel = new MutableMatchingCommand().commandType(CommandType.CANCEL.wireValue())
                .sessionId(1).instrumentId(MOVING).orderId(restingOrder).clOrdId("");
        command(member, 3, cancel);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        MatchingEvent refusal = lastEvent(member);
        assertThat(refusal.orderId()).isEqualTo(restingOrder);
        assertThat(refusal.isRequestRefusal()).as("the refusal of the cancel, not of the order").isTrue();
        assertThat(refusal.refusedCommandType()).isEqualTo(CommandType.CANCEL.wireValue());
        assertThat(refusal.refusalReason()).isEqualTo(RefusalReason.COMMAND_RANGE.wireValue());

        MutableMatchingCommand replace = new MutableMatchingCommand()
                .commandType(CommandType.CANCEL_REPLACE.wireValue()).sessionId(1).instrumentId(MOVING)
                .orderId(restingOrder).orderType(OrderType.LIMIT.wireValue()).price(99).quantity(5).clOrdId("");
        command(member, 4, replace);
        assertThat(lastEvent(member).refusedCommandType()).isEqualTo(CommandType.CANCEL_REPLACE.wireValue());

        long events = member.service.eventNumber();
        command(member, 5, new MutableMatchingCommand().commandType(CommandType.CANCEL_ALL_DAY.wireValue())
                .clOrdId(""));
        assertThat(session.outcome).as("a command no client sent has no such answer").isEqualTo(
                ClusterProtocol.EXHAUSTED);
        assertThat(member.service.eventNumber()).isEqualTo(events);

        assertThat(venueBytes(member)).as("the books and the bust index are unchanged").isEqualTo(venueBefore);
        command(member, 5, order(MOVING, 0, 100));
        assertThat(session.outcome).as("each advanced the producer's mark: none is sent again for ever")
                .isEqualTo(ClusterProtocol.DUPLICATE);

        int before = member.epoch;
        assertThat(member.open()).as("an epoch is still given").isGreaterThan(before);
        member.send(ClusterProtocol.ALIVE, 1, 0);
        assertThat(session.outcome).as("an alive entry goes on").isEqualTo(ClusterProtocol.APPLIED);
        fork(member, 0x4242L, 0L);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(member.service.incarnation()).as("and a fork").isEqualTo(0x4242L);
    }

    @Test
    @DisplayName("T-0587: a cancelling breach level cancels the firm everywhere and writes one ack to the output")
    void aBreachLevelWritesOneAckToTheOutput() {
        Member member = new Member(new int[] {MOVING, STAYING});
        command(member, 1, order(MOVING, 0, 100));
        command(member, 2, order(STAYING, 0, 100));

        command(member, 3, breachLevel(BreachAction.HALT).clOrdId("NOT-ECHOED"));

        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(member.events).as("each instrument cancelled the firm's order")
                .filteredOn(e -> e[1] == ExecType.CANCELLED.wireValue()).hasSize(2);
        long breachCommand = session.command;
        MatchingEvent ack = lastEvent(member);
        assertThat(ack.eventType()).isEqualTo(EventType.BREACH_LEVEL_ACK.wireValue());
        assertThat(ack.sessionId()).as("kept by every gateway").isZero();
        assertThat(ack.orderId()).as("firm").isEqualTo(1L);
        assertThat(ack.execType()).as("limit").isEqualTo(BreachLimit.FIRM_OPEN_EXPOSURE.wireValue());
        assertThat(ack.fillPrice()).as("action").isEqualTo(BreachAction.HALT.wireValue());
        assertThat(ack.fillQuantity()).as("bit set").isEqualTo(0b11L);
        assertThat(ack.leavesQuantity()).as("command number").isEqualTo(breachCommand);
        assertThat(ack.cumulativeQuantity()).as("gap").isEqualTo(500_000_000L);
        assertThat(ack.receiptTimestampNs()).as("highest operator limit").isEqualTo(1_000L);
        assertThat(ack.fillId()).as("digest").isEqualTo(0xD16E57L);
        assertThat(ack.clOrdId()).as("no ClOrdID echo").isEmpty();
        assertThat(ack.eventSeqNo()).isZero();

        long events = member.service.eventNumber();
        command(member, 4, breachLevel(BreachAction.REJECT_NEW));
        assertThat(member.service.eventNumber()).as("one record: the ack, no cancel").isEqualTo(events + 1);
        assertThat(lastEvent(member).fillPrice()).isEqualTo(BreachAction.REJECT_NEW.wireValue());
    }

    @Test
    @DisplayName("T-0587: a kill switch and its release each write one KILL_SWITCH_ACK to the output")
    void aKillSwitchAndItsReleaseWriteOneAckEach() {
        Member member = new Member(new int[] {MOVING, STAYING});

        command(member, 1, new MutableMatchingCommand().commandType(CommandType.KILL_SWITCH_ACCOUNT.wireValue())
                .instrumentId(-1).accountId(42).clOrdId(""));
        long killCommand = session.command;
        MatchingEvent block = lastEvent(member);
        assertThat(block.eventType()).isEqualTo(EventType.KILL_SWITCH_ACK.wireValue());
        assertThat(block.sessionId()).isZero();
        assertThat(block.orderId()).isEqualTo(42L);
        assertThat(block.execType()).isEqualTo(KillSwitchScope.ACCOUNT.wireValue());
        assertThat(block.fillPrice()).as("a block").isEqualTo(1L);
        assertThat(block.leavesQuantity()).isEqualTo(killCommand);

        long events = member.service.eventNumber();
        command(member, 2, new MutableMatchingCommand().commandType(CommandType.KILL_SWITCH_RELEASE.wireValue())
                .instrumentId(-1).quantity(KillSwitchScope.SESSION.wireValue()).sessionId(5).clOrdId(""));
        assertThat(member.service.eventNumber()).isEqualTo(events + 1);
        MatchingEvent release = lastEvent(member);
        assertThat(release.eventType()).isEqualTo(EventType.KILL_SWITCH_ACK.wireValue());
        assertThat(release.orderId()).isEqualTo(5L);
        assertThat(release.execType()).isEqualTo(KillSwitchScope.SESSION.wireValue());
        assertThat(release.fillPrice()).as("a release").isZero();

        events = member.service.eventNumber();
        command(member, 3, new MutableMatchingCommand().commandType(CommandType.KILL_SWITCH_RELEASE.wireValue())
                .instrumentId(-1).quantity(99).sessionId(5).clOrdId(""));
        assertThat(member.service.eventNumber()).as("a release without a valid scope: no ack").isEqualTo(events);
        command(member, 4, new MutableMatchingCommand().commandType(CommandType.CANCEL_ALL_DAY.wireValue())
                .clOrdId(""));
        assertThat(member.service.eventNumber()).as("any other command: no ack").isEqualTo(events);
    }

    private static MutableMatchingCommand breachLevel(final BreachAction action) {
        return new MutableMatchingCommand().commandType(CommandType.BREACH_LEVEL.wireValue()).instrumentId(-1)
                .firmId(1).side(BreachLimit.FIRM_OPEN_EXPOSURE.wireValue()).quantity(0b11L)
                .orderType(action.wireValue()).minQuantity(0xD16E57L).stopPrice(500_000_000L).price(1_000L)
                .clOrdId("");
    }

    @Test
    @DisplayName("T-0520: a new order with a client block is applied exactly as one without")
    void aCommandWithAClientBlockIsAppliedAsOneWithout() {
        Member plain = new Member(new int[] {MOVING});
        Member blocked = new Member(new int[] {MOVING});
        byte[] block = block(ClientBlock.TYPE_ORDER, ClientBlock.MAX_LENGTH);
        for (final Member member : List.of(plain, blocked)) {
            nextOrderId = 700;
            int blockLength = member == blocked ? block.length : 0;
            commandWithBlock(member, 1, order(MOVING, 0, 100).clOrdId("REST"), block, blockLength);
            commandWithBlock(member, 2, order(MOVING, 1, 100).clOrdId("CROSS"), block, blockLength);
            assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        }
        long last = plain.service.eventNumber();
        assertThat(blocked.service.eventNumber()).isEqualTo(last);
        UnsafeBuffer one = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        UnsafeBuffer two = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        for (long number = 1; number <= last; number++) {
            int length = plain.service.outputRecord(number, one);
            assertThat(blocked.service.outputRecord(number, two)).as("record %d's length", number).isEqualTo(length);
            assertThat(Arrays.copyOf(two.byteArray(), length)).as("record %d", number)
                    .isEqualTo(Arrays.copyOf(one.byteArray(), length));
        }
        assertThat(blocked.fills()).as("the orders crossed").isNotEmpty().isEqualTo(plain.fills());
        assertThat(digest(blocked)).as("the same state, block or no block").isEqualTo(digest(plain));
        assertThat(blocked.service.malformedRequests()).isZero();
    }

    @Test
    @DisplayName("T-0520: the tap of a move holds the command alone, whatever the order's block")
    void theTapHoldsTheCommandAlone() {
        Member source = new Member(new int[] {MOVING});
        source.migrate(ClusterProtocol.MIGRATE_BEGIN, 1, MOVING, 0);
        MutableMatchingCommand order = order(MOVING, 0, 100).clOrdId("TAPPED");
        commandWithBlock(source, 2, order, block(ClientBlock.TYPE_ORDER, ClientBlock.MAX_LENGTH),
                ClientBlock.MAX_LENGTH);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);

        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = source.service.outputRecord(source.service.eventNumber(), record);
        int body = ClusterProtocol.OUT_BODY_OFFSET;
        assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                .isEqualTo(ClusterProtocol.OUT_MIGRATION);
        assertThat(record.getInt(body)).isEqualTo(ClusterProtocol.MIG_TAP);
        assertThat(length).as("subtype, instrument, command number, time, and the command: no block")
                .isEqualTo(body + 8 + 16 + ClusterProtocol.COMMAND_LENGTH);
        int commandLength = codec.encode(order, encodeBuffer, 0);
        byte[] tapped = new byte[commandLength];
        record.getBytes(body + 8 + 16, tapped);
        byte[] sent = new byte[commandLength];
        encodeView.getBytes(0, sent);
        assertThat(tapped).as("the command's own bytes").isEqualTo(sent);

        Member target = new Member(new int[] {TARGET_OWN});
        byte[] copy = new InstrumentBookSnapshots(new Member(new int[] {MOVING}).venue.instruments())
                .snapshot(MOVING).body();
        loadCopy(target, 0, MOVING, 1L, copy);
        applyTap(target, chunks(copy) + 1, MOVING, 2L, order);
        assertThat(session.outcome).as("the target applies a tapped command of 184 bytes").isEqualTo(
                ClusterProtocol.APPLIED);
    }

    @Test
    @DisplayName("T-0520: a suspended order's entry reaches no book, takes a number and writes one header-only record")
    void aSuspendedOrderIsPassedByAndWritesOneRecord() {
        Member member = new Member(new int[] {MOVING});
        command(member, 1, order(MOVING, 0, 100));
        byte[] venueBefore = venueBytes(member);
        int venueEvents = member.events.size();
        long events = member.service.eventNumber();
        byte[] block = block(ClientBlock.TYPE_SUSPENDED, ClientBlock.MIN_LENGTH + 40);

        suspended(member, 2, block, block.length);

        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.command).as("it takes a command number").isEqualTo(3L);
        assertThat(member.service.eventNumber()).as("one record").isEqualTo(events + 1);
        assertThat(session.event).as("the ack names it").isEqualTo(events + 1);
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = member.service.outputRecord(events + 1, record);
        assertThat(length).as("the header alone").isEqualTo(ClusterProtocol.OUT_BODY_OFFSET);
        assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                .as("the record's kind says that the order is suspended").isEqualTo(ClusterProtocol.OUT_SUSPENDED);
        assertThat(record.getLong(ClusterProtocol.OUT_COMMAND_OFFSET)).isEqualTo(3L);
        assertThat(record.getInt(ClusterProtocol.OUT_COUNT_OFFSET)).isEqualTo(1);
        assertThat(record.getLong(ClusterProtocol.OUT_POSITION_OFFSET)).isEqualTo(header.position());
        assertThat(OutputRecording.isRecord(record, 0, length)).isTrue();
        assertThat(member.events).as("no processor saw it").hasSize(venueEvents);
        assertThat(venueBytes(member)).as("no book changed").isEqualTo(venueBefore);

        suspended(member, 2, block, block.length);
        assertThat(session.outcome).as("a resend").isEqualTo(ClusterProtocol.DUPLICATE);
        assertThat(member.service.eventNumber()).isEqualTo(events + 1);

        member.service.commandNumberForTest(ClusterProtocol.FILL_ID_COMMAND_LIMIT);
        suspended(member, 3, block, block.length);
        assertThat(session.outcome).as("past the fill id's range it is written all the same").isEqualTo(
                ClusterProtocol.APPLIED);
        assertThat(member.service.eventNumber()).isEqualTo(events + 2);
        member.service.outputRecord(events + 2, record);
        assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                .isEqualTo(ClusterProtocol.OUT_SUSPENDED);
    }

    @Test
    @DisplayName("T-0520: a numbered request of a length its kind cannot have is refused unread, on every member")
    void aNumberedRequestOfAWrongLengthIsRefusedUnread() {
        int[][] shortBodies = {
            {ClusterProtocol.COMMAND, ClusterProtocol.COMMAND_LENGTH - 1},
            {ClusterProtocol.COMMAND, ClusterProtocol.COMMAND_LENGTH + 1},
            {ClusterProtocol.COMMAND, ClusterProtocol.COMMAND_LENGTH + ClientBlock.MIN_LENGTH - 1},
            {ClusterProtocol.SUSPENDED, 0},
            {ClusterProtocol.SUSPENDED, ClientBlock.MIN_LENGTH - 1},
            {ClusterProtocol.SUSPENDED, ClientBlock.MAX_LENGTH + 1},
            {ClusterProtocol.COLLAR, 11},
            {ClusterProtocol.MIGRATE_BEGIN, 3},
            {ClusterProtocol.MIGRATE_FENCE, 3},
            {ClusterProtocol.MIGRATE_CANCEL, 3},
            {ClusterProtocol.MIGRATE_ACTIVATE, 11},
            {ClusterProtocol.MIGRATE_LOAD, 19},
            {ClusterProtocol.MIGRATE_APPLY, 20 + ClusterProtocol.COMMAND_LENGTH - 1},
            // T-0543: the new entries
            {ClusterProtocol.SUSPENDED_END, 0},
            {ClusterProtocol.SUSPENDED_END, 11},
            {ClusterProtocol.SUSPENDED_END, 13},
            {ClusterProtocol.SUSPENDED_END, 14}, // a ClOrdID that says more bytes than the body has
            {ClusterProtocol.SUSPENDED_END, 20},
            {ClusterProtocol.ALIVE, 1},
            {ClusterProtocol.ALIVE, 8},
            {ClusterProtocol.SESSION_LOGON, 0},
            {ClusterProtocol.SESSION_LOGON, 5},
            {ClusterProtocol.SESSION_LOGON, 6}, // a SenderCompID that says more bytes than the body has
            {ClusterProtocol.SESSION_LOGOFF, 5},
            {ClusterProtocol.SESSION_LOGOFF, 40},
        };
        Member first = new Member(new int[] {MOVING});
        Member second = new Member(new int[] {MOVING});
        ingress.setMemory(0, ingress.capacity(), (byte) 0x7F); // what a read past the body would find
        for (final Member member : List.of(first, second)) {
            long request = 0;
            for (final int[] entry : shortBodies) {
                long events = member.service.eventNumber();
                member.send(entry[0], ++request, entry[1]);
                assertThat(session.outcome).as("kind %d with a body of %d bytes", entry[0], entry[1])
                        .isEqualTo(ClusterProtocol.REFUSED);
                assertThat(session.command).as("it takes its number: every member does the same")
                        .isEqualTo(request + 1);
                assertThat(member.service.eventNumber()).as("and writes no record").isEqualTo(events);
            }
            assertThat(member.service.malformedRequests()).isEqualTo(shortBodies.length);
            assertThat(member.events).as("nothing reached a processor").isEmpty();
            member.send(ClusterProtocol.ALIVE, ++request, 0);
            assertThat(session.outcome).as("the producer's mark moved past each").isEqualTo(ClusterProtocol.APPLIED);
        }
        assertThat(digest(second)).isEqualTo(digest(first));
        Member restored = new Member(new int[] {MOVING});
        restored.service.restoreState(first.service.snapshotState(), restored.venue);
        assertThat(digest(restored)).as("a snapshot after them restores").isEqualTo(digest(first));
    }

    @Test
    @DisplayName("T-0520: a message shorter than its header, one too long, and a short unnumbered request are dropped")
    void aMessageThatCannotBeReadIsDropped() {
        Member member = new Member(new int[] {MOVING});
        command(member, 1, order(MOVING, 0, 100));
        long canonical = canonicalDigest(member);
        long events = member.service.eventNumber();
        int offers = session.offers;
        int grantOffers = session.grantOffers;

        for (int length = 0; length < ClusterProtocol.HEADER_LENGTH; length++) {
            member.service.onSessionMessage(session, 5L, ingress, 0, length, header);
        }
        int[][] unnumbered = {
            {ClusterProtocol.REPLAY, 15}, {ClusterProtocol.BOOK_REFRESH, 7}, {ClusterProtocol.INCARNATION, 7},
            {ClusterProtocol.ADD_OUTPUT_DESTINATION, 3}, {ClusterProtocol.OPEN_EPOCH, 7},
            // T-0543: a request for an epoch has one length, and a fork is not numbered any more
            // T-0588: its body is the asker's token and the lease token, 16 bytes
            {ClusterProtocol.OPEN_EPOCH, 15}, {ClusterProtocol.OPEN_EPOCH, 17}, {ClusterProtocol.FORK, 15},
        };
        for (final int[] entry : unnumbered) {
            member.control(entry[0], entry[1]);
        }
        ingress.putInt(ClusterProtocol.HEADER_LENGTH, 40); // an endpoint of 40 bytes, in a body of 4 + 10
        member.control(ClusterProtocol.ADD_OUTPUT_DESTINATION, 14);
        ingress.putInt(ClusterProtocol.HEADER_LENGTH, -1);
        member.control(ClusterProtocol.ADD_OUTPUT_DESTINATION, 14);

        assertThat(member.service.malformedRequests())
                .isEqualTo(ClusterProtocol.HEADER_LENGTH + unnumbered.length + 2);
        assertThat(session.offers).as("none is acknowledged").isEqualTo(offers);
        assertThat(session.grantOffers).as("a short request for an epoch gives none").isEqualTo(grantOffers);
        assertThat(member.service.commandNumber()).as("none takes a number").isEqualTo(2L);
        assertThat(member.service.eventNumber()).isEqualTo(events);
        assertThat(canonicalDigest(member)).isEqualTo(canonical);

        UnsafeBuffer longer = new UnsafeBuffer(new byte[ClusterProtocol.MAX_MESSAGE_LENGTH + 1]);
        int commandLength = codec.encode(order(MOVING, 1, 100), encodeBuffer, 0);
        longer.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.COMMAND));
        longer.putInt(ClusterProtocol.PRODUCER_OFFSET, PRODUCER);
        longer.putInt(ClusterProtocol.EPOCH_OFFSET, member.epoch);
        longer.putLong(ClusterProtocol.REQUEST_OFFSET, 2L);
        longer.putBytes(ClusterProtocol.HEADER_LENGTH, encodeView, 0, commandLength);
        member.service.onSessionMessage(session, 6L, longer, 0, longer.capacity(), header);
        assertThat(session.outcome).as("an entry longer than the limit is refused, not copied").isEqualTo(
                ClusterProtocol.REFUSED);
        assertThat(member.fills()).as("its order never crossed").isEmpty();

        commandWithBlock(member, 3, order(MOVING, 1, 100), block(ClientBlock.TYPE_ORDER,
                ClientBlock.MAX_LENGTH), ClientBlock.MAX_LENGTH);
        assertThat(session.outcome).as("an entry of exactly the limit is applied").isEqualTo(ClusterProtocol.APPLIED);
        assertThat(member.fills()).isNotEmpty();
    }

    @Test
    @DisplayName("T-0520: the limits of the protocol and of the client block are one")
    void theProtocolsLimitsAreTheBlocks() {
        assertThat(ClusterProtocol.MAX_BLOCK_LENGTH).isEqualTo(ClientBlock.MAX_LENGTH);
        assertThat(codec.encode(order(MOVING, 0, 100), encodeBuffer, 0)).as("the SBE command, with no header")
                .isEqualTo(ClusterProtocol.COMMAND_LENGTH);
        assertThat(ClusterProtocol.HEADER_LENGTH + ClusterProtocol.COMMAND_LENGTH + ClientBlock.MAX_LENGTH)
                .isEqualTo(ClusterProtocol.MAX_MESSAGE_LENGTH);
        assertThat(ClusterProtocol.FORMAT_VERSION).as("T-0588's formats").isEqualTo(5);
        assertThat(ClusterProtocol.MAX_BLOCK_LENGTH).as("the header grew by the client's sequence number")
                .isEqualTo(1856);
        assertThat(ClusterProtocol.HEADER_LENGTH).isEqualTo(28);
        assertThat(ClusterProtocol.CLIENT_SEQUENCE_OFFSET).isEqualTo(20);
        assertThat(ClusterProtocol.wholeEntry(ClusterProtocol.ALIVE, ingress, 0, ClusterProtocol.HEADER_LENGTH))
                .isTrue();
        assertThat(ClusterProtocol.wholeEntry(MatchingClusteredService.DIGEST, ingress, 0,
                ClusterProtocol.HEADER_LENGTH)).isTrue();
        assertThat(ClusterProtocol.wholeEntry(99, ingress, 0, ClusterProtocol.HEADER_LENGTH))
                .as("an unknown kind is left to the service, which ignores it").isTrue();
    }

    // ---- T-0543 (ADR 056, sections 1, 2 and 4): the given epoch, the new entries, the replay refusal ----

    @Test
    @DisplayName("T-0543: a grant takes a command number, writes the fence record and answers with its number")
    void aGrantWritesTheFenceRecordAndAnswersWithIt() {
        Member member = new Member(new int[] {MOVING}, MANUAL, List.of(), false);
        long events = member.service.eventNumber();

        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 99L);
        member.controlOpen();
        assertThat(session.grantOffers).as("a shard with no incarnation writes no record, and so gives no epoch")
                .isZero();
        assertThat(member.service.commandNumber()).isZero();
        assertThat(member.service.eventNumber()).isEqualTo(events);

        member.service.incarnationForTest(INCARNATION);
        member.service.shard(3);
        int offers = session.offers;
        int given = member.open();

        assertThat(given).as("the harness's log time is long before the epochs' origin: the first epoch")
                .isEqualTo(1);
        assertThat(session.offers).as("a grant is no acknowledgement").isEqualTo(offers);
        assertThat(member.service.commandNumber()).as("the grant took a command number").isEqualTo(1L);
        assertThat(member.service.eventNumber()).as("and wrote one record").isEqualTo(events + 1);
        assertThat(session.grantRecord).as("the answer names the fence record").isEqualTo(events + 1);
        assertThat(session.grantIncarnation).as("by its identity: the record's incarnation too").isEqualTo(INCARNATION);
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = member.service.outputRecord(events + 1, record);
        assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                .isEqualTo(ClusterProtocol.OUT_FENCE);
        assertThat(length).isEqualTo(ClusterProtocol.OUT_BODY_OFFSET + ClusterProtocol.OUT_FENCE_BODY_LENGTH);
        assertThat(record.getInt(ClusterProtocol.OUT_BODY_OFFSET)).as("the producer").isEqualTo(PRODUCER);
        assertThat(record.getInt(ClusterProtocol.OUT_BODY_OFFSET + Integer.BYTES)).as("the epoch").isEqualTo(given);
        assertThat(record.getLong(ClusterProtocol.OUT_COMMAND_OFFSET)).isEqualTo(1L);
        assertThat(record.getInt(ClusterProtocol.OUT_COUNT_OFFSET)).isEqualTo(1);
        assertThat(record.getLong(ClusterProtocol.OUT_INCARNATION_OFFSET)).isEqualTo(INCARNATION);
        assertThat(record.getInt(ClusterProtocol.OUT_SHARD_OFFSET)).isEqualTo(3);
        assertThat(record.getLong(ClusterProtocol.OUT_POSITION_OFFSET)).isEqualTo(header.position());
        assertThat(OutputRecording.isRecord(record, 0, length)).isTrue();
        assertThat(member.events).as("the venue saw nothing").isEmpty();

        command(member, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).as("the epoch's first request is number 1").isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.ackEpoch).isEqualTo(given);
    }

    @Test
    @DisplayName("T-0543: no epoch twice: two openings in one log second, a log time that stands or goes back")
    void noEpochIsGivenTwice() {
        Member member = new Member(new int[] {MOVING});
        int first = member.epoch;
        long second = ClusterProtocol.EPOCH_ORIGIN_SECONDS + 5_000L;

        member.logNanos = second * 1_000_000_000L;
        int atTime = member.open();
        assertThat(atTime).as("at least the log's seconds since the epochs' origin").isEqualTo(5_000)
                .isGreaterThan(first);
        member.logNanos = second * 1_000_000_000L + 999_999_999L;
        int sameSecond = member.open();
        assertThat(sameSecond).as("a second process of the producer in the same log second").isEqualTo(5_001);
        int timeStands = member.open();
        assertThat(timeStands).as("a log time that does not move").isEqualTo(5_002);
        assertThat(member.open(PRODUCER + 1)).as("another producer in that second has its own epochs")
                .isEqualTo(5_000);

        member.logNanos = (second - 1_000L) * 1_000_000_000L;
        int timeBack = member.open();
        assertThat(timeBack).as("a log time that goes back").isEqualTo(5_003);
        member.logNanos = 0L;
        assertThat(member.open()).as("a log time before the origin").isEqualTo(5_004);
        member.logNanos = (second + 4_000L) * 1_000_000_000L;
        assertThat(member.open()).as("and the log's seconds again once they are ahead").isEqualTo(9_000);

        // Each opening took one command number and wrote one fence record, with its epoch.
        assertThat(member.service.commandNumber()).as("eight grants").isEqualTo(8L);
        long last = member.service.eventNumber();
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        List<Integer> ownEpochs = new ArrayList<>();
        for (long number = last - 7; number <= last; number++) {
            member.service.outputRecord(number, record);
            assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                    .isEqualTo(ClusterProtocol.OUT_FENCE);
            if (record.getInt(ClusterProtocol.OUT_BODY_OFFSET) == PRODUCER) {
                ownEpochs.add(record.getInt(ClusterProtocol.OUT_BODY_OFFSET + Integer.BYTES));
            }
        }
        assertThat(ownEpochs).as("the producer's fence records: each epoch higher than the one before")
                .containsExactly(first, 5_000, 5_001, 5_002, 5_003, 5_004, 9_000);
    }

    @Test
    @DisplayName("T-0543: a producer that has the last epoch is given no other: no number, no record, no answer")
    void aProducerWithTheLastEpochIsGivenNoOther() {
        Member member = new Member(new int[] {MOVING});
        member.logNanos = (ClusterProtocol.EPOCH_ORIGIN_SECONDS + Integer.MAX_VALUE + 10L) * 1_000_000_000L;
        assertThat(member.open()).as("the log's seconds are past what an int holds").isEqualTo(Integer.MAX_VALUE);
        long commands = member.service.commandNumber();
        long events = member.service.eventNumber();
        int grantOffers = session.grantOffers;
        long canonical = canonicalDigest(member);

        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 0x3333L);
        member.controlOpen(); // does not throw on the service's thread
        member.logNanos = -1L;
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 0x4444L);
        member.controlOpen();

        assertThat(session.grantOffers).as("no answer").isEqualTo(grantOffers);
        assertThat(member.service.commandNumber()).as("no command number").isEqualTo(commands);
        assertThat(member.service.eventNumber()).as("no record").isEqualTo(events);
        assertThat(canonicalDigest(member)).as("nothing changed").isEqualTo(canonical);
        command(member, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).as("its requests in the last epoch are applied").isEqualTo(ClusterProtocol.APPLIED);

        assertThat(member.open(PRODUCER + 1)).as("another producer is still served").isEqualTo(1);
        assertThat(member.service.commandNumber()).isEqualTo(commands + 2);
        Member restored = new Member(new int[] {MOVING}, MANUAL, List.of(), false);
        restored.service.restoreState(member.service.snapshotState(), restored.venue);
        int offers = session.grantOffers;
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 0x5555L);
        restored.controlOpen();
        assertThat(session.grantOffers).as("a member restored from a snapshot refuses it alike").isEqualTo(offers);
    }

    @Test
    @DisplayName("T-0543: the grant is the fence: from it on, every request of an earlier epoch is refused")
    void theGrantIsTheFence() {
        Member member = new Member(new int[] {MOVING});
        int old = member.epoch;
        command(member, 1, order(MOVING, 0, 100));
        command(member, 2, order(MOVING, 0, 101));
        long applied = member.service.eventNumber();

        int successor = member.open(); // another process of the producer
        long fenceRecord = session.grantRecord;
        assertThat(fenceRecord).as("every record of the old process's requests is before the fence record")
                .isGreaterThan(applied);
        long events = member.service.eventNumber();
        long commands = member.service.commandNumber();
        int acks = member.newAcks().size();

        commandIn(member, old, 3, order(MOVING, 0, 102)); // the old process is still running
        assertThat(session.outcome).isEqualTo(ClusterProtocol.STALE_EPOCH);
        assertThat(session.ackEpoch).as("the refusal names the epoch it refuses").isEqualTo(old);
        commandIn(member, old, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).as("a resend of an applied request too: not a duplicate any more")
                .isEqualTo(ClusterProtocol.STALE_EPOCH);
        member.sendIn(ClusterProtocol.ALIVE, old, 3, 0);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.STALE_EPOCH);
        assertThat(member.service.commandNumber()).as("none took a command number").isEqualTo(commands);
        assertThat(member.service.eventNumber()).as("or wrote a record").isEqualTo(events);
        assertThat(member.newAcks()).hasSize(acks);

        command(member, 1, order(MOVING, 0, 103));
        assertThat(session.outcome).as("the successor's requests start again at 1").isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.ackEpoch).isEqualTo(successor);
    }

    @Test
    @DisplayName("T-0543: a lost answer is asked for again: one more grant, and the first epoch is stale")
    void aLostAnswerIsAskedForAgain() {
        Member member = new Member(new int[] {MOVING});
        int grants = session.grants;
        int offered = session.grantOffers;

        session.result = Publication.BACK_PRESSURED; // the answer does not reach the producer
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 0x1111L);
        member.controlOpen();
        assertThat(session.grantOffers).as("offered three times, then left to the producer's asking again")
                .isEqualTo(offered + 3);
        assertThat(session.grants).isEqualTo(grants);
        int lost = session.grantEpoch;
        long lostRecord = session.grantRecord;
        assertThat(session.grantToken).isEqualTo(0x1111L);

        session.result = 64L;
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 0x2222L);
        member.controlOpen();
        assertThat(session.grants).isEqualTo(grants + 1);
        assertThat(session.grantToken).as("the answer repeats the token of the request it answers").isEqualTo(0x2222L);
        assertThat(session.grantEpoch).as("one more grant: a higher epoch").isGreaterThan(lost);
        assertThat(session.grantRecord).as("and a later fence record").isGreaterThan(lostRecord);
        int latest = session.grantEpoch;

        commandIn(member, lost, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).as("the epoch of the answer that was lost").isEqualTo(ClusterProtocol.STALE_EPOCH);
        commandIn(member, latest, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).as("the latest grant's").isEqualTo(ClusterProtocol.APPLIED);
    }

    @Test
    @DisplayName("T-0543: the marks survive a snapshot with the epoch that was given, and the next grant is higher")
    void theGivenEpochSurvivesASnapshot() {
        Member member = new Member(new int[] {MOVING});
        member.logNanos = (ClusterProtocol.EPOCH_ORIGIN_SECONDS + 700L) * 1_000_000_000L;
        int old = member.open();
        int given = member.open();
        command(member, 1, order(MOVING, 0, 100));
        member.logNanos = -1L;

        Member restored = new Member(new int[] {MOVING}, MANUAL, List.of(), false);
        restored.service.restoreState(member.service.snapshotState(), restored.venue);
        commandIn(restored, given, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).as("the mark came back").isEqualTo(ClusterProtocol.DUPLICATE);
        commandIn(restored, old, 2, order(MOVING, 0, 101));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.STALE_EPOCH);
        commandIn(restored, given, 2, order(MOVING, 0, 101));
        assertThat(session.outcome).as("the epoch came back").isEqualTo(ClusterProtocol.APPLIED);
        assertThat(restored.open()).as("a grant after the restore, at an earlier log time: still higher")
                .isEqualTo(given + 1);
        assertThat(digest(restored)).isNotZero();

        Member twin = new Member(new int[] {MOVING}, MANUAL, List.of(), false);
        twin.service.restoreState(member.service.snapshotState(), twin.venue);
        assertThat(canonicalDigest(twin)).as("two members restored from it are the same").isEqualTo(
                canonicalDigest(member));
    }

    @Test
    @DisplayName("T-0543: a process that sends no numbered request is given no epoch, and writes no fence record")
    void aProcessThatSendsNoNumberedRequestOpensNoEpoch() {
        Member member = new Member(new int[] {MOVING}, MANUAL, List.of());
        member.service.onRoleChange(Cluster.Role.LEADER);
        command(member, 1, order(MOVING, 0, 100));
        int reader = 0; // the market-data processes and the replicas share producer 0
        long events = member.service.eventNumber();
        long commands = member.service.commandNumber();
        int grantOffers = session.grantOffers;

        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 1L);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH + 8, Long.MAX_VALUE);
        member.controlAs(reader, ClusterProtocol.REPLAY, 16);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 0x7777L);
        member.controlAs(reader, ClusterProtocol.INCARNATION, 8);
        int length = ingress.putStringAscii(ClusterProtocol.HEADER_LENGTH, "aeron:udp?endpoint=b:2");
        member.controlAs(reader, ClusterProtocol.ADD_OUTPUT_DESTINATION, length);
        member.controlAs(reader, MatchingClusteredService.DIGEST, 0);
        assertThat(member.service.commandNumber()).as("none took a command number").isEqualTo(commands);
        assertThat(member.service.eventNumber()).as("or wrote a record").isEqualTo(events);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 77L);
        member.controlAs(reader, ClusterProtocol.BOOK_REFRESH, 8);
        assertThat(member.service.commandNumber()).as("T-0511: a book refresh writes records, so it takes a number")
                .isEqualTo(commands + 1);

        assertThat(session.grantOffers).as("no epoch was given").isEqualTo(grantOffers);
        for (long number = events + 1; number <= member.service.eventNumber(); number++) {
            assertThat(member.kindOf(number)).as("record %d: a refresh's, never a fence record", number)
                    .isNotEqualTo(ClusterProtocol.OUT_FENCE);
        }
        member.sendAs(reader, ClusterProtocol.ALIVE, 0, 1L, 0);
        assertThat(session.outcome).as("producer 0 has no epoch: a numbered request of it is refused")
                .isEqualTo(ClusterProtocol.STALE_EPOCH);

        // Another process of producer 0 that does send (an admin tool) opens an epoch: the readers
        // send no numbered request, so nothing of theirs can be refused for it.
        int opened = member.open(reader);
        member.controlAs(reader, ClusterProtocol.REPLAY, 16);
        long refreshes = member.service.commandNumber();
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 78L);
        member.controlAs(reader, ClusterProtocol.BOOK_REFRESH, 8);
        assertThat(member.service.commandNumber()).as("a reader's request is served as before the grant")
                .isEqualTo(refreshes + 1);
        member.sendAs(reader, ClusterProtocol.ALIVE, opened, 1L, 0);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
    }

    @Test
    @DisplayName("T-0543: a session's logon and logoff, an alive entry and a suspended end each write one bare record")
    void theNewEntriesArePassedByAndWriteOneRecordEach() {
        Member member = new Member(new int[] {MOVING});
        command(member, 1, order(MOVING, 0, 100));
        byte[] venueBefore = venueBytes(member);
        int venueEvents = member.events.size();
        int[][] entries = {
            {ClusterProtocol.SESSION_LOGON, ClusterProtocol.OUT_SESSION},
            {ClusterProtocol.SESSION_LOGOFF, ClusterProtocol.OUT_SESSION},
            {ClusterProtocol.ALIVE, ClusterProtocol.OUT_ALIVE},
            {ClusterProtocol.SUSPENDED_END, ClusterProtocol.OUT_SUSPENDED_END},
        };
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        long request = 1;
        for (final int[] entry : entries) {
            long events = member.service.eventNumber();
            long commands = member.service.commandNumber();
            int bodyLength = body(entry[0]);
            member.clientSequence = 40L + request;
            member.send(entry[0], ++request, bodyLength);

            assertThat(session.outcome).as("kind %d", entry[0]).isEqualTo(ClusterProtocol.APPLIED);
            assertThat(session.command).as("it takes a command number").isEqualTo(commands + 1);
            assertThat(member.service.eventNumber()).as("exactly one record").isEqualTo(events + 1);
            assertThat(session.event).as("the ack names it").isEqualTo(events + 1);
            int length = member.service.outputRecord(events + 1, record);
            assertThat(length).as("the header alone: the entry says the rest").isEqualTo(
                    ClusterProtocol.OUT_BODY_OFFSET);
            assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET))).isEqualTo(entry[1]);
            assertThat(record.getLong(ClusterProtocol.OUT_COMMAND_OFFSET)).isEqualTo(commands + 1);
            assertThat(record.getInt(ClusterProtocol.OUT_COUNT_OFFSET)).isEqualTo(1);
            assertThat(record.getLong(ClusterProtocol.OUT_POSITION_OFFSET)).isEqualTo(header.position());
            assertThat(OutputRecording.isRecord(record, 0, length)).isTrue();

            bodyLength = body(entry[0]);
            member.send(entry[0], request, bodyLength);
            assertThat(session.outcome).as("a resend").isEqualTo(ClusterProtocol.DUPLICATE);
            assertThat(member.service.eventNumber()).isEqualTo(events + 1);
        }
        member.clientSequence = 0L;
        assertThat(member.events).as("the matching engine saw none of them").hasSize(venueEvents);
        assertThat(venueBytes(member)).as("no book changed").isEqualTo(venueBefore);
        assertThat(member.service.malformedRequests()).isZero();

        // A SenderCompID of the longest length is taken, and one byte more is refused unread.
        long events = member.service.eventNumber();
        member.send(ClusterProtocol.SESSION_LOGON, ++request,
                session(9, "S".repeat(ClusterProtocol.MAX_SENDER_LENGTH)));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        member.send(ClusterProtocol.SESSION_LOGON, ++request,
                session(9, "S".repeat(ClusterProtocol.MAX_SENDER_LENGTH + 1)));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.REFUSED);
        assertThat(member.service.malformedRequests()).isEqualTo(1L);
        assertThat(member.service.eventNumber()).as("the refused one wrote no record").isEqualTo(events + 1);

        // A suspended end with its cancel's ClOrdID: the longest is taken; one byte more, and one whose
        // stated length is not its body's, are refused unread.
        events = member.service.eventNumber();
        member.send(ClusterProtocol.SUSPENDED_END, ++request, end("C".repeat(ClusterProtocol.MAX_CLORDID_LENGTH)));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(member.kindOf(events + 1)).isEqualTo(ClusterProtocol.OUT_SUSPENDED_END);
        member.send(ClusterProtocol.SUSPENDED_END, ++request,
                end("C".repeat(ClusterProtocol.MAX_CLORDID_LENGTH + 1)));
        assertThat(session.outcome).as("a ClOrdID of 65 bytes").isEqualTo(ClusterProtocol.REFUSED);
        member.send(ClusterProtocol.SUSPENDED_END, ++request, end("CXL-1") + 1);
        assertThat(session.outcome).as("a byte more than it says").isEqualTo(ClusterProtocol.REFUSED);
        member.send(ClusterProtocol.SUSPENDED_END, ++request, end("CXL-1") - 1);
        assertThat(session.outcome).as("a byte less than it says").isEqualTo(ClusterProtocol.REFUSED);
        assertThat(member.service.malformedRequests()).isEqualTo(4L);
        assertThat(member.service.eventNumber()).as("the three refused ones wrote no record").isEqualTo(events + 1);
        assertThat(ClusterProtocol.MAX_CLORDID_LENGTH).isEqualTo(64);

        // Past the fill id's range they are written all the same: the engine has no part in them.
        member.service.commandNumberForTest(ClusterProtocol.FILL_ID_COMMAND_LIMIT);
        for (final int[] entry : entries) {
            long before = member.service.eventNumber();
            member.send(entry[0], ++request, body(entry[0]));
            assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
            assertThat(member.kindOf(before + 1)).isEqualTo(entry[1]);
        }

        Member restored = new Member(new int[] {MOVING}, MANUAL, List.of(), false);
        restored.service.restoreState(member.service.snapshotState(), restored.venue);
        assertThat(canonicalDigest(restored)).as("a snapshot after them restores").isEqualTo(canonicalDigest(member));
    }

    @Test
    @DisplayName("T-0543: a replay from before the leader's ring is refused whole, and the consumer is told")
    void aReplayFromBeforeTheRingIsRefused() {
        Member member = new Member(new int[] {MOVING});
        member.service.onRoleChange(Cluster.Role.LEADER);
        long request = 0;
        for (int i = 0; i < 1_100; i++) { // the member's ring holds 1,024 records
            member.send(ClusterProtocol.ALIVE, ++request, 0);
        }
        long last = member.service.eventNumber();
        long oldest = last - 1_023;
        int offers = session.offers;
        long commands = member.service.commandNumber();

        replay(member, 1L, Long.MAX_VALUE);
        assertThat(session.refusals).isEqualTo(1);
        assertThat(session.refusedFrom).as("the first record that was asked for").isEqualTo(1L);
        assertThat(session.refusedOldest).as("the oldest record that the ring holds").isEqualTo(oldest);
        assertThat(member.service.replayRefusals()).isEqualTo(1L);
        replay(member, oldest - 1, oldest + 5);
        assertThat(session.refusals).isEqualTo(2);
        assertThat(session.refusedFrom).isEqualTo(oldest - 1);

        replay(member, oldest, Long.MAX_VALUE);
        replay(member, last, last);
        replay(member, last + 1, Long.MAX_VALUE);
        assertThat(session.refusals).as("at or above the ring's oldest record: served as before").isEqualTo(2);
        assertThat(member.service.replayRefusals()).isEqualTo(2L);
        assertThat(session.offers).as("a replay request is not acknowledged").isEqualTo(offers);
        assertThat(member.service.commandNumber()).as("and takes no command number, refused or not")
                .isEqualTo(commands);
        assertThat(member.service.eventNumber()).isEqualTo(last);

        member.service.onRoleChange(Cluster.Role.FOLLOWER);
        replay(member, 1L, Long.MAX_VALUE);
        assertThat(session.refusals).as("a follower answers nothing: only the leader publishes").isEqualTo(2);
    }

    @Test
    @DisplayName("T-0543: a member restored from a snapshot refuses a replay from before the snapshot")
    void aRestoredMemberRefusesAReplayFromBeforeItsSnapshot() {
        Member member = new Member(new int[] {MOVING});
        command(member, 1, order(MOVING, 0, 100));
        command(member, 2, order(MOVING, 0, 101));
        long snapshotAt = member.service.eventNumber();

        Member restored = new Member(new int[] {MOVING}, MANUAL, List.of(), false);
        restored.service.restoreState(member.service.snapshotState(), restored.venue);
        restored.epoch = member.epoch;
        restored.service.onRoleChange(Cluster.Role.LEADER);
        command(restored, 3, order(MOVING, 0, 102));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);

        replay(restored, snapshotAt, Long.MAX_VALUE);
        assertThat(session.refusals).isEqualTo(1);
        assertThat(session.refusedFrom).isEqualTo(snapshotAt);
        assertThat(session.refusedOldest).as("its ring starts after the snapshot").isEqualTo(snapshotAt + 1);
        replay(restored, 1L, 2L);
        assertThat(session.refusals).isEqualTo(2);
        replay(restored, snapshotAt + 1, Long.MAX_VALUE);
        assertThat(session.refusals).as("what it made itself is served").isEqualTo(2);
        assertThat(restored.service.replayRefusals()).isEqualTo(2L);
    }

    private void replay(final Member member, final long from, final long to) {
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, from);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH + 8, to);
        member.controlAs(0, ClusterProtocol.REPLAY, 16);
    }

    /// Writes the body of one of T-0543's entries into the ingress buffer, and returns its length.
    private int body(final int kind) {
        if (kind == ClusterProtocol.SESSION_LOGON || kind == ClusterProtocol.SESSION_LOGOFF) {
            return session(5, "SENDER-1");
        }
        if (kind == ClusterProtocol.SUSPENDED_END) {
            return end("");
        }
        return 0;
    }

    /// Writes a suspended end's body into the ingress buffer, and returns its length.
    private int end(final String clOrdId) {
        int at = ClusterProtocol.HEADER_LENGTH;
        ingress.putLong(at, 4_242L);
        ingress.putInt(at + Long.BYTES, ClusterProtocol.END_CANCELLED);
        ingress.putShort(at + Long.BYTES + Integer.BYTES, (short) clOrdId.length());
        ingress.putStringWithoutLengthAscii(at + Long.BYTES + Integer.BYTES + Short.BYTES, clOrdId);
        return Long.BYTES + Integer.BYTES + Short.BYTES + clOrdId.length();
    }

    /// Writes a session entry's body into the ingress buffer, and returns its length.
    private int session(final int number, final String senderCompId) {
        int at = ClusterProtocol.HEADER_LENGTH;
        ingress.putInt(at, number);
        ingress.putShort(at + Integer.BYTES, (short) senderCompId.length());
        ingress.putStringWithoutLengthAscii(at + Integer.BYTES + Short.BYTES, senderCompId);
        return Integer.BYTES + Short.BYTES + senderCompId.length();
    }

    // ---- helpers ----

    /// A client block of a given length: an order whose ClOrdID fills what the fixed part leaves.
    private static byte[] block(final int type, final int length) {
        ClientBlock block = new ClientBlock();
        OrderContext order = new OrderContext(4_242L, "C".repeat(length - ClientBlock.MIN_LENGTH), MOVING, 1, 0, 2, 0,
                100L, 10L, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(block.encode(type, order, null, null, null)).isTrue();
        assertThat(block.length()).isEqualTo(length);
        return Arrays.copyOf(block.bytes(), block.length());
    }

    /// A command with a client block behind it; with a length of 0, the command alone.
    private void commandWithBlock(final Member member, final long requestNumber,
            final MutableMatchingCommand command, final byte[] block, final int blockLength) {
        int length = codec.encode(command, encodeBuffer, 0);
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH, encodeView, 0, length);
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH + length, block, 0, blockLength);
        member.send(ClusterProtocol.COMMAND, requestNumber, length + blockLength);
    }

    private void suspended(final Member member, final long requestNumber, final byte[] block,
            final int blockLength) {
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH, block, 0, blockLength);
        member.send(ClusterProtocol.SUSPENDED, requestNumber, blockLength);
    }


    private void propose(final Member member, final long incarnation) {
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, incarnation);
        member.control(ClusterProtocol.INCARNATION, 8);
    }

    /// A fork, as the operator's tool sends it: not numbered, from a producer with no epoch.
    private void fork(final Member member, final long incarnation, final long boundary) {
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, incarnation);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH + 8, boundary);
        member.controlAs(FORKER, ClusterProtocol.FORK, 16);
    }

    private long canonicalDigest(final Member member) {
        member.control(MatchingClusteredService.DIGEST, 0);
        return member.service.canonicalDigest();
    }

    /// The venue's books and bust index, without the service's command number (the canonical digest
    /// holds it, so it changes with every command).
    private static byte[] venueBytes(final Member member) {
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(true);
        VenueSnapshots.write(out, 0L, member.venue.instruments(), member.venue.admin());
        return out.toByteArray();
    }

    /// The matching event of the member's last output record.
    private MatchingEvent lastEvent(final Member member) {
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = member.service.outputRecord(member.service.eventNumber(), record);
        assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                .isEqualTo(ClusterProtocol.OUT_EVENT);
        ByteBuffer body = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
        new UnsafeBuffer(body).putBytes(0, record, ClusterProtocol.OUT_BODY_OFFSET,
                length - ClusterProtocol.OUT_BODY_OFFSET);
        return new SbeCodec().decode(body, 0);
    }

    private void addDestination(final Member member, final String endpoint) {
        int length = ingress.putStringAscii(ClusterProtocol.HEADER_LENGTH, endpoint);
        member.control(ClusterProtocol.ADD_OUTPUT_DESTINATION, length);
    }

    private void command(final Member member, final long requestNumber, final MutableMatchingCommand command) {
        commandIn(member, member.epoch, requestNumber, command);
    }

    /// A command in a given epoch, which may not be the one that the member last gave.
    private void commandIn(final Member member, final int epoch, final long requestNumber,
            final MutableMatchingCommand command) {
        int length = codec.encode(command, encodeBuffer, 0);
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH, encodeView, 0, length);
        member.sendIn(ClusterProtocol.COMMAND, epoch, requestNumber, length);
    }

    /// A migration request whose body is the instrument and a long.
    private void request(final Member member, final int kind, final long requestNumber, final int instrumentId,
            final long value) {
        ingress.putInt(ClusterProtocol.HEADER_LENGTH, instrumentId);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH + 4, value);
        member.send(kind, requestNumber, 12);
    }

    private void applyTap(final Member member, final long requestNumber, final int instrumentId,
            final long sourceCommand, final MutableMatchingCommand command) {
        int length = codec.encode(command, encodeBuffer, 0);
        int at = ClusterProtocol.HEADER_LENGTH;
        ingress.putInt(at, instrumentId);
        ingress.putLong(at + 4, sourceCommand);
        ingress.putLong(at + 12, 1_000L);
        ingress.putBytes(at + 20, encodeView, 0, length);
        member.send(ClusterProtocol.MIGRATE_APPLY, requestNumber, 20 + length);
    }

    private void loadChunk(final Member member, final long requestNumber, final int instrumentId,
            final long copiedAt, final int total, final int offset, final byte[] chunk) {
        int at = ClusterProtocol.HEADER_LENGTH;
        ingress.putInt(at, instrumentId);
        ingress.putLong(at + 4, copiedAt);
        ingress.putInt(at + 12, total);
        ingress.putInt(at + 16, offset);
        ingress.putBytes(at + 20, chunk);
        member.send(ClusterProtocol.MIGRATE_LOAD, requestNumber, 20 + chunk.length);
    }

    /// Loads a whole copy, as requests `after + 1` onwards.
    private void loadCopy(final Member member, final long after, final int instrumentId, final long copiedAt,
            final byte[] copy) {
        long requestNumber = after;
        for (int offset = 0; offset < copy.length; offset += ClusterProtocol.MIG_CHUNK) {
            loadChunk(member, ++requestNumber, instrumentId, copiedAt, copy.length, offset, slice(copy, offset));
        }
    }

    private static int chunks(final byte[] copy) {
        return (copy.length + ClusterProtocol.MIG_CHUNK - 1) / ClusterProtocol.MIG_CHUNK;
    }

    private static byte[] slice(final byte[] copy, final int offset) {
        return Arrays.copyOfRange(copy, offset, Math.min(copy.length, offset + ClusterProtocol.MIG_CHUNK));
    }

    private long digest(final Member member) {
        member.control(MatchingClusteredService.DIGEST, 0);
        return member.service.stateDigest();
    }

    /// The events the member sent since its `acks`-th order acknowledgement, the one that started
    /// the last command: they are all that command's.
    private static int eventsOf(final Member member, final int acks) {
        int start = member.ackIndexes.get(acks);
        return member.events.size() - start;
    }

    private MutableMatchingCommand order(final int instrumentId, final int side, final long price) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(instrumentId).orderId(nextOrderId++).side(side).orderType(OrderType.LIMIT.wireValue())
                .price(price).quantity(10).accountId(1 + side).firmId(1).clOrdId("");
    }

    /// One member, not started: its service, its venue and the events the venue sent.
    private final class Member {
        private final MatchingClusteredService service;
        private final MatchingVenue venue;
        /// Every event the processors sent, muted or not: {order, exec type, or -1 for a venue event}.
        private final List<long[]> events = new ArrayList<>();
        /// Where each order acknowledgement is in [#events].
        private final List<Integer> ackIndexes = new ArrayList<>();
        /// T-0543: the epoch that the member last gave the test's producer; 0 before the first.
        private int epoch;
        /// The log's time of the next entries, in nanoseconds; negative for the harness's own
        /// (a millisecond for each request number, long before the epochs' origin).
        private long logNanos = -1L;
        /// The client's sequence number that the next entries carry.
        private long clientSequence;
        private long tokens;

        Member(final int[] instruments) {
            this(instruments, "aeron:udp?endpoint=localhost:0", List.of());
        }

        Member(final int[] instruments, final String channel, final List<String> destinations) {
            this(instruments, channel, destinations, true);
        }

        Member(final int[] instruments, final String channel, final List<String> destinations,
                final boolean withIncarnation) {
            SpikeVenue factory = new SpikeVenue(instruments, 1 << 8, 0);
            this.service = new MatchingClusteredService(new MatchingVenue.Factory() {
                @Override
                public MatchingVenue create(final Transport<Object, Object> output) {
                    return factory.create(new Recording(output, this::record));
                }

                @Override
                public MatchingVenue create(final Transport<Object, Object> output,
                        final MarketDataOutput marketData) {
                    return factory.create(new Recording(output, this::record), marketData);
                }

                private void record(final MatchingEvent event) {
                    boolean report = EventType.isExecutionReport(event.eventType());
                    if (report && event.execType() == ExecType.NEW.wireValue()) {
                        ackIndexes.add(events.size());
                    }
                    events.add(new long[] {event.orderId(), report ? event.execType() : -1});
                }
            }, channel, destinations, ClusterProtocol.OUTPUT_STREAM_ID, 1 << 10);
            this.venue = service.createVenue();
            if (withIncarnation) {
                service.incarnationForTest(INCARNATION);
            }
            venue.instruments().start();
            events.clear();
            ackIndexes.clear();
            if (withIncarnation) {
                // T-0543: the test's producer opens its epoch, which takes the member's first command
                // number and writes its first record after the start: the fence record.
                open();
            }
        }

        /// T-0543: asks the member for an epoch for the test's producer, as a producer does before
        /// its first numbered request, and uses the one given from then on.
        ///
        /// @return the epoch given
        int open() {
            return open(PRODUCER);
        }

        /// Asks the member for an epoch for a producer; the member's own requests use the epoch
        /// that was given to the test's producer.
        int open(final int producer) {
            return open(producer, 0L);
        }

        /// T-0588: asks the member for an epoch for a producer under a lease token, which is granted.
        int open(final int producer, final long leaseToken) {
            long token = ++tokens;
            int grants = session.grants;
            ingress.putLong(ClusterProtocol.HEADER_LENGTH, token);
            ingress.putLong(ClusterProtocol.HEADER_LENGTH + Long.BYTES, leaseToken);
            sendKindField(ClusterProtocol.versioned(ClusterProtocol.OPEN_EPOCH), producer, 0, 0L, 2 * Long.BYTES);
            assertThat(session.grants).as("the request for an epoch was answered").isEqualTo(grants + 1);
            assertThat(session.grantToken).as("the answer repeats the request's token").isEqualTo(token);
            assertThat(session.grantProducer).isEqualTo(producer);
            if (producer == PRODUCER) {
                epoch = session.grantEpoch;
            }
            return session.grantEpoch;
        }

        /// A numbered request in the epoch that the member last gave the test's producer.
        void send(final int kind, final long requestNumber, final int bodyLength) {
            sendIn(kind, epoch, requestNumber, bodyLength);
        }

        /// A numbered request in a given epoch.
        void sendIn(final int kind, final int inEpoch, final long requestNumber, final int bodyLength) {
            sendKindField(ClusterProtocol.versioned(kind), PRODUCER, inEpoch, requestNumber, bodyLength);
        }

        /// A request that is not numbered: no epoch, no request number.
        /// A request for an epoch of the test's producer, with no lease (token 0), whatever is answered.
        void controlOpen() {
            ingress.putLong(ClusterProtocol.HEADER_LENGTH + Long.BYTES, 0L);
            control(ClusterProtocol.OPEN_EPOCH, 2 * Long.BYTES);
        }

        void control(final int kind, final int bodyLength) {
            sendKindField(ClusterProtocol.versioned(kind), PRODUCER, 0, 0L, bodyLength);
        }

        /// A request that is not numbered, of another producer than the test's.
        void controlAs(final int producer, final int kind, final int bodyLength) {
            sendKindField(ClusterProtocol.versioned(kind), producer, 0, 0L, bodyLength);
        }

        /// A numbered request of another producer than the test's.
        void sendAs(final int producer, final int kind, final int inEpoch, final long requestNumber,
                final int bodyLength) {
            sendKindField(ClusterProtocol.versioned(kind), producer, inEpoch, requestNumber, bodyLength);
        }

        /// A message as a release before T-0511 writes it: no format version in its kind.
        void sendRaw(final int kind, final long requestNumber, final int bodyLength) {
            sendKindField(kind, PRODUCER, epoch, requestNumber, bodyLength);
        }

        private void sendKindField(final int kindField, final int producer, final int inEpoch,
                final long requestNumber, final int bodyLength) {
            ingress.putInt(ClusterProtocol.KIND_OFFSET, kindField);
            ingress.putInt(ClusterProtocol.PRODUCER_OFFSET, producer);
            ingress.putInt(ClusterProtocol.EPOCH_OFFSET, inEpoch);
            ingress.putLong(ClusterProtocol.REQUEST_OFFSET, requestNumber);
            ingress.putLong(ClusterProtocol.CLIENT_SEQUENCE_OFFSET, clientSequence);
            service.onSessionMessage(session, logNanos >= 0L ? logNanos : 1_000_000L * requestNumber, ingress, 0,
                    ClusterProtocol.HEADER_LENGTH + bodyLength, header);
        }

        void migrate(final int kind, final long requestNumber, final int instrumentId, final long value) {
            ingress.putInt(ClusterProtocol.HEADER_LENGTH, instrumentId);
            ingress.putLong(ClusterProtocol.HEADER_LENGTH + 4, value);
            send(kind, requestNumber, 12);
        }

        /// The kind of one of the member's output records.
        int kindOf(final long recordNumber) {
            UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
            service.outputRecord(recordNumber, record);
            return ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET));
        }

        List<Long> newAcks() {
            return ackIndexes.stream().map(i -> events.get(i)[0]).toList();
        }

        List<Long> fills() {
            return events.stream().filter(e -> e[1] == ExecType.FILL.wireValue()
                    || e[1] == ExecType.PARTIAL_FILL.wireValue()).map(e -> e[0]).toList();
        }
    }

    /// Passes every message on to the output stream, and each event to a recorder.
    private record Recording(Transport<Object, Object> output, Consumer<MatchingEvent> recorder)
            implements Transport<Object, Object> {

        @Override
        public boolean send(final Object message) {
            if (message instanceof MatchingEvent event) {
                recorder.accept(event);
            }
            return output.send(message);
        }

        @Override
        public @Nullable Object poll() {
            return null;
        }

        @Override
        public int drain(final Consumer<Object> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
        }
    }

    /// The client's session: records the last acknowledgement offered, and answers with `result`.
    private static final class RecordingSession implements ClientSession {
        private long result = 64L;
        private int offers;
        private long request;
        private int outcome = -1;
        private long command;
        private long event;
        private long replyIncarnation;
        private long replyBoundary;
        private int grants;
        private int grantOffers;
        private int grantProducer;
        private int grantEpoch;
        private long grantToken;
        private long grantRecord;
        private long grantIncarnation;
        private int refusals;
        private long refusedFrom;
        private long refusedOldest;
        private int ackEpoch;

        @Override
        public long offer(final DirectBuffer buffer, final int offset, final int length) {
            int kind = ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.KIND_OFFSET));
            if (kind == ClusterProtocol.INCARNATION_REPLY) {
                replyIncarnation = buffer.getLong(offset + ClusterProtocol.REPLY_INCARNATION_OFFSET);
                replyBoundary = buffer.getLong(offset + ClusterProtocol.REPLY_BOUNDARY_OFFSET);
                return result;
            }
            if (kind == ClusterProtocol.EPOCH_GRANT) {
                assertThat(length).isEqualTo(ClusterProtocol.GRANT_LENGTH);
                grantOffers++;
                if (result > 0) {
                    grants++;
                }
                grantProducer = buffer.getInt(offset + ClusterProtocol.PRODUCER_OFFSET);
                grantEpoch = buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET);
                grantToken = buffer.getLong(offset + ClusterProtocol.REQUEST_OFFSET);
                grantRecord = buffer.getLong(offset + ClusterProtocol.GRANT_RECORD_OFFSET);
                grantIncarnation = buffer.getLong(offset + ClusterProtocol.GRANT_INCARNATION_OFFSET);
                return result;
            }
            if (kind == ClusterProtocol.REPLAY_REFUSED) {
                assertThat(length).isEqualTo(ClusterProtocol.REFUSED_LENGTH);
                refusals++;
                refusedFrom = buffer.getLong(offset + ClusterProtocol.REFUSED_FROM_OFFSET);
                refusedOldest = buffer.getLong(offset + ClusterProtocol.REFUSED_OLDEST_OFFSET);
                return result;
            }
            offers++;
            ackEpoch = buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET);
            request = buffer.getLong(offset + ClusterProtocol.REQUEST_OFFSET);
            outcome = buffer.getInt(offset + ClusterProtocol.ACK_OUTCOME_OFFSET);
            command = buffer.getLong(offset + ClusterProtocol.ACK_COMMAND_OFFSET);
            event = buffer.getLong(offset + ClusterProtocol.ACK_EVENT_OFFSET);
            return result;
        }

        @Override
        public long id() {
            return 1L;
        }

        @Override
        public int responseStreamId() {
            return 0;
        }

        @Override
        public String responseChannel() {
            return "";
        }

        @Override
        public byte[] encodedPrincipal() {
            return new byte[0];
        }

        @Override
        public void close() {
        }

        @Override
        public boolean isClosing() {
            return false;
        }

        @Override
        public long offer(final DirectBufferVector[] vectors) {
            return result;
        }

        @Override
        public long tryClaim(final int length, final BufferClaim bufferClaim) {
            return result;
        }
    }
}
