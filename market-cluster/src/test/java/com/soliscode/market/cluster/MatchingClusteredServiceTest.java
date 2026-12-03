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

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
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
        command(member, 1, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.command).isEqualTo(1L);
        assertThat(session.request).isEqualTo(1L);
        assertThat(member.service.commandNumber()).isEqualTo(1L);
        assertThat(member.newAcks()).as("the order's acknowledgement").hasSize(1);
        assertThat(session.event).as("the ack names the last event").isEqualTo(member.service.eventNumber());

        command(member, 1, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.DUPLICATE);
        assertThat(session.command).isZero();
        assertThat(member.service.commandNumber()).isEqualTo(1L);
        assertThat(member.newAcks()).as("not applied again").hasSize(1);
    }

    @Test
    @DisplayName("a request of an older epoch, and one beyond the next, are refused and not applied")
    void aStaleEpochAndAGapAreRefused() {
        Member member = new Member(new int[] {MOVING});
        command(member, 2, 1, order(MOVING, 0, 100));
        command(member, 1, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.STALE_EPOCH);
        command(member, 1, 2, order(MOVING, 0, 100));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.STALE_EPOCH);
        command(member, 2, 5, order(MOVING, 0, 100));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.GAP);
        assertThat(member.service.commandNumber()).isEqualTo(1L);
        assertThat(member.newAcks()).hasSize(1);
    }

    @Test
    @DisplayName("a fence and a collar change are numbered as commands and change no book")
    void aFenceAndACollarAreNumberedAsCommands() {
        Member member = new Member(new int[] {MOVING});
        long events = member.service.eventNumber();
        member.send(ClusterProtocol.FENCE, 1, 1, 0);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.command).isEqualTo(1L);
        ingress.putInt(ClusterProtocol.HEADER_LENGTH, 1);
        ingress.putInt(ClusterProtocol.HEADER_LENGTH + 4, 250);
        ingress.putInt(ClusterProtocol.HEADER_LENGTH + 8, 0);
        member.send(ClusterProtocol.COLLAR, 1, 2, 12);
        assertThat(session.command).isEqualTo(2L);
        assertThat(member.service.eventNumber()).isEqualTo(events);

        Member restored = new Member(new int[] {MOVING});
        restored.service.restoreState(member.service.snapshotState(), restored.venue);
        assertThat(digest(restored)).as("the collar is part of the state").isEqualTo(digest(member));
        Member withoutCollar = new Member(new int[] {MOVING});
        withoutCollar.send(ClusterProtocol.FENCE, 1, 1, 0);
        withoutCollar.send(ClusterProtocol.FENCE, 1, 2, 0);
        assertThat(digest(withoutCollar)).isNotEqualTo(digest(member));
    }

    @Test
    @DisplayName("an acknowledgement the session does not take is offered three times, then left to the resend")
    void anAcknowledgementIsOfferedThreeTimes() {
        Member member = new Member(new int[] {MOVING});
        session.result = Publication.BACK_PRESSURED;
        member.send(ClusterProtocol.FENCE, 1, 1, 0);
        assertThat(session.offers).isEqualTo(3);
        session.result = 64L;
        member.send(ClusterProtocol.FENCE, 1, 2, 0);
        assertThat(session.offers).isEqualTo(4);
    }

    @Test
    @DisplayName("requests outside the outbox get no acknowledgement, and only one that writes output takes a number")
    void requestsOutsideTheOutboxAreNotAcknowledged() {
        Member member = new Member(new int[] {MOVING});
        command(member, 1, 1, order(MOVING, 0, 100));
        int offers = session.offers;
        long events = member.service.eventNumber();

        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 77L);
        member.send(ClusterProtocol.BOOK_REFRESH, 0, 0, 8);
        assertThat(member.service.eventNumber()).as("at least the end of the refresh").isGreaterThan(events);
        assertThat(member.service.commandNumber()).as("T-0511: a refresh writes records, so it takes a number")
                .isEqualTo(2L);
        events = member.service.eventNumber();

        member.send(99, 0, 0, 0);
        assertThat(member.service.eventNumber()).as("an unknown kind is ignored").isEqualTo(events);

        assertThat(member.service.stateDigest()).isZero();
        member.send(MatchingClusteredService.DIGEST, 0, 0, 0);
        assertThat(member.service.stateDigest()).isNotZero();
        assertThat(member.service.canonicalDigest()).isNotZero();
        assertThat(member.service.digestCommandNumber()).isEqualTo(2L);

        assertThat(member.service.commandNumber()).as("an unknown kind and a digest take none").isEqualTo(2L);
        assertThat(session.offers).as("none acknowledged").isEqualTo(offers);
    }

    @Test
    @DisplayName("a replay request is served outside the log: no command number, no acknowledgement")
    void aReplayRequestIsServedOutsideTheLog() {
        Member member = new Member(new int[] {MOVING});
        member.service.onRoleChange(Cluster.Role.LEADER);
        assertThat(member.service.role()).isEqualTo(Cluster.Role.LEADER);
        command(member, 1, 1, order(MOVING, 0, 100));
        int offers = session.offers;
        long events = member.service.eventNumber();

        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 1L);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH + 8, Long.MAX_VALUE);
        member.send(ClusterProtocol.REPLAY, 0, 0, 16);
        assertThat(member.service.doBackgroundWork(0L)).as("no publication to replay to").isZero();
        assertThat(member.service.outputOfferFailures()).as("nothing to offer to is no failure").isZero();
        assertThat(member.service.commandNumber()).isEqualTo(1L);
        assertThat(member.service.eventNumber()).isEqualTo(events);
        assertThat(session.offers).isEqualTo(offers);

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
        command(member, 1, 1, order(MOVING, 0, 100));
        command(member, 1, 2, order(STAYING, 1, 105));
        addDestination(member, "aeron:udp?endpoint=b:2");
        member.migrate(ClusterProtocol.MIGRATE_BEGIN, 1, 3, MOVING, 0);
        loadChunk(member, 1, 4, STAYING + 10, 5L, 900, 0, new byte[400]);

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
        assertThat(restored.service.commandNumber()).isEqualTo(4L);
        assertThat(restored.service.eventNumber()).isEqualTo(member.service.eventNumber());
        assertThat(restored.service.startDestinations()).containsExactly("aeron:udp?endpoint=b:2");
        assertThat(digest(restored)).isEqualTo(digest(member));
        assertThat(restored.service.canonicalDigest()).isEqualTo(member.service.canonicalDigest());

        command(restored, 1, 4, order(MOVING, 0, 100));
        assertThat(session.outcome).as("the marks came back").isEqualTo(ClusterProtocol.DUPLICATE);
        long events = restored.service.eventNumber();
        loadChunk(restored, 1, 5, STAYING + 10, 5L, 900, 400, new byte[400]);
        assertThat(restored.service.eventNumber()).as("the arrival came back: its next chunk is taken")
                .isEqualTo(events);
        long before = restored.service.eventNumber();
        int acks = restored.newAcks().size();
        command(restored, 1, 6, order(MOVING, 0, 101));
        assertThat(restored.newAcks()).hasSize(acks + 1);
        assertThat(restored.service.eventNumber() - before).as("the tap came back: one tap record more")
                .isEqualTo(eventsOf(restored, acks) + 1);
    }

    @Test
    @DisplayName("a snapshot of a version before the log incarnation is refused, never read")
    void aSnapshotOfAnEarlierVersionIsRefused() {
        Member source = new Member(new int[] {MOVING});
        command(source, 1, 1, order(MOVING, 0, 100));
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
                .hasMessageContaining("version 2").hasMessageContaining("reads version 5 only");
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
        new UnsafeBuffer(newer).putInt(4, 6);
        byte[] older = good.clone();
        new UnsafeBuffer(older).putInt(4, 3); // the version before T-0511
        byte[] beforeRecording = good.clone();
        new UnsafeBuffer(beforeRecording).putInt(4, 4); // T-0511's: no fork record numbers (T-0533)
        byte[] laterCommand = good.clone();
        new UnsafeBuffer(laterCommand).putLong(8, 5L);
        for (final byte[] bytes : List.of(wrongMagic, newer, older, beforeRecording)) {
            Member member = new Member(new int[] {MOVING});
            assertThatThrownBy(() -> member.service.restoreState(bytes, member.venue))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("atching service snapshot");
        }
        Member member = new Member(new int[] {MOVING});
        assertThatThrownBy(() -> member.service.restoreState(laterCommand, member.venue))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("venue at command 0");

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
        command(source, 1, 1, order(MOVING, 0, 100));

        long events = source.service.eventNumber();
        source.migrate(ClusterProtocol.MIGRATE_BEGIN, 1, 2, 9, 0);
        assertThat(source.service.eventNumber() - events).as("an instrument not on the shard: refused").isOne();

        events = source.service.eventNumber();
        source.migrate(ClusterProtocol.MIGRATE_BEGIN, 1, 3, MOVING, 0);
        assertThat(source.service.eventNumber() - events).as("the copy, in chunks").isPositive();
        events = source.service.eventNumber();
        source.migrate(ClusterProtocol.MIGRATE_BEGIN, 1, 4, MOVING, 0);
        assertThat(source.service.eventNumber() - events).as("already moving: refused").isOne();

        int acks = source.newAcks().size();
        events = source.service.eventNumber();
        command(source, 1, 5, order(STAYING, 0, 100));
        assertThat(source.service.eventNumber() - events).as("another instrument: not tapped")
                .isEqualTo(eventsOf(source, acks));
        acks = source.newAcks().size();
        events = source.service.eventNumber();
        command(source, 1, 6, order(MOVING, 0, 100));
        assertThat(source.service.eventNumber() - events).as("the moving instrument: tapped")
                .isEqualTo(eventsOf(source, acks) + 1);

        events = source.service.eventNumber();
        source.migrate(ClusterProtocol.MIGRATE_FENCE, 1, 7, MOVING, 0);
        assertThat(source.service.eventNumber() - events).as("the fence record").isOne();
        assertThat(source.venue.instruments().isRetired(MOVING)).isTrue();
        events = source.service.eventNumber();
        source.migrate(ClusterProtocol.MIGRATE_FENCE, 1, 8, MOVING, 0);
        assertThat(source.service.eventNumber() - events).as("not being copied: refused").isOne();
    }

    @Test
    @DisplayName("a cancelled move stops the source's tap")
    void aCancelledMoveStopsTheTap() {
        Member source = new Member(new int[] {MOVING});
        source.migrate(ClusterProtocol.MIGRATE_BEGIN, 1, 1, MOVING, 0);
        long events = source.service.eventNumber();
        source.migrate(ClusterProtocol.MIGRATE_CANCEL, 1, 2, MOVING, 0);
        assertThat(source.service.eventNumber()).as("no record").isEqualTo(events);
        int acks = source.newAcks().size();
        command(source, 1, 3, order(MOVING, 0, 100));
        assertThat(source.service.eventNumber() - events).as("not tapped").isEqualTo(eventsOf(source, acks));
        assertThat(source.venue.instruments().isRetired(MOVING)).isFalse();
    }

    @Test
    @DisplayName("the target restores the copy as a shadow, applies the source's commands muted, and takes it over")
    void theTargetRestoresAppliesAndActivates() {
        Member origin = new Member(new int[] {MOVING});
        command(origin, 1, 1, order(MOVING, 0, 100));
        byte[] copy = new InstrumentBookSnapshots(origin.venue.instruments()).snapshot(MOVING).body();
        long copiedAt = 1L;
        Member target = new Member(new int[] {TARGET_OWN});
        long request = 0;

        long events = target.service.eventNumber();
        loadChunk(target, 1, ++request, MOVING, copiedAt, copy.length, ClusterProtocol.MIG_CHUNK, new byte[10]);
        assertThat(target.service.eventNumber() - events).as("a chunk before the first: refused").isOne();
        applyTap(target, ++request, MOVING, 2L, order(MOVING, 0, 99));
        assertThat(target.service.eventNumber() - events).as("a command before the copy: refused").isEqualTo(2);

        events = target.service.eventNumber();
        loadCopy(target, request, MOVING, copiedAt, copy);
        request += chunks(copy);
        assertThat(target.service.eventNumber() - events).as("the loaded record").isOne();
        assertThat(target.venue.instruments().isShadow(MOVING)).isTrue();

        events = target.service.eventNumber();
        loadChunk(target, 1, ++request, MOVING, copiedAt, copy.length, 0, slice(copy, 0));
        loadChunk(target, 1, ++request, MOVING, copiedAt, copy.length, ClusterProtocol.MIG_CHUNK, new byte[10]);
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
        command(target, 1, ++request, sell);
        assertThat(target.fills()).as("the sell fills against the bid applied while catching up")
                .contains(sell.orderId(), resting.orderId());

        events = target.service.eventNumber();
        target.migrate(ClusterProtocol.MIGRATE_ACTIVATE, 1, ++request, MOVING, 0);
        assertThat(target.service.eventNumber() - events).as("nothing arriving: refused").isOne();
    }

    @Test
    @DisplayName("a chunk of another copy, past the next, or beyond the copy's length is refused; a new copy restarts")
    void aChunkOutOfOrderIsRefused() {
        Member target = new Member(new int[] {TARGET_OWN});
        loadChunk(target, 1, 1, MOVING, 5L, 600, 0, new byte[400]);
        long events = target.service.eventNumber();
        loadChunk(target, 1, 2, MOVING, 6L, 600, 400, new byte[100]);
        assertThat(target.service.eventNumber() - events).as("another copy's chunk").isOne();
        loadChunk(target, 1, 3, MOVING, 5L, 600, 500, new byte[50]);
        assertThat(target.service.eventNumber() - events).as("a chunk past the next").isEqualTo(2);
        loadChunk(target, 1, 4, MOVING, 5L, 600, 400, new byte[300]);
        assertThat(target.service.eventNumber() - events).as("beyond the copy's length").isEqualTo(3);
        loadChunk(target, 1, 5, MOVING, 5L, 600, 400, new byte[100]);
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
        target.migrate(ClusterProtocol.MIGRATE_BEGIN, 1, ++request, MOVING, 0);
        assertThat(target.service.eventNumber() - events).as("a shadow cannot move on").isOne();

        events = target.service.eventNumber();
        target.migrate(ClusterProtocol.MIGRATE_CANCEL, 1, ++request, MOVING, 0);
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

        command(member, 1, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).isEqualTo(ClusterProtocol.NO_INCARNATION);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 77L);
        member.send(ClusterProtocol.BOOK_REFRESH, 0, 0, 8);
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

        command(member, 1, 1, order(MOVING, 0, 100));
        assertThat(session.outcome).as("the request sent again").isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.command).isEqualTo(2L);
    }

    @Test
    @DisplayName("every record carries its identity and its entry's position, and two members make the same records")
    void everyRecordCarriesItsIdentityAndTwoMembersMakeTheSameRecords() {
        Member first = new Member(new int[] {MOVING});
        Member second = new Member(new int[] {MOVING});
        for (final Member member : List.of(first, second)) {
            nextOrderId = 500;
            member.service.shard(3);
            command(member, 1, 1, order(MOVING, 0, 100));
            command(member, 1, 2, order(MOVING, 1, 100)); // crosses: fills on both orders
            ingress.putLong(ClusterProtocol.HEADER_LENGTH, 77L);
            member.send(ClusterProtocol.BOOK_REFRESH, 0, 0, 8);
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
            if (one.getLong(ClusterProtocol.OUT_COMMAND_OFFSET) == 0L) {
                continue; // the harness starts the venue outside any entry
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
        assertThat(command).as("the refresh took the third command number").isEqualTo(3L);
        assertThat(records).as("the two orders' and the refresh's records").isGreaterThan(4);
    }

    @Test
    @DisplayName("a fork starts a new incarnation with its restore boundary; a repeat, 0 and a clash change nothing")
    void aForkStartsANewIncarnation() {
        Member member = new Member(new int[] {MOVING});
        command(member, 1, 1, order(MOVING, 0, 100));
        propose(member, 0x1L);
        assertThat(session.replyBoundary).as("the last entry that wrote output").isEqualTo(header.position());
        long events = member.service.eventNumber();

        fork(member, 2, 0x7777L, 4_096L);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(member.service.incarnation()).isEqualTo(0x7777L);
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        member.service.outputRecord(events + 1, record);
        assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                .isEqualTo(ClusterProtocol.OUT_INCARNATION);
        assertThat(record.getLong(ClusterProtocol.OUT_INCARNATION_OFFSET)).as("under the new one").isEqualTo(0x7777L);
        int body = ClusterProtocol.OUT_BODY_OFFSET;
        assertThat(record.getLong(body)).as("its parent").isEqualTo(INCARNATION);
        assertThat(record.getLong(body + 8)).as("its first command").isEqualTo(2L);
        assertThat(record.getLong(body + 16)).as("the fork entry's position").isEqualTo(header.position());
        assertThat(record.getLong(body + 24)).as("the restore boundary it named").isEqualTo(4_096L);

        fork(member, 2, 0x8888L, 0L);
        assertThat(session.outcome).as("the same request again").isEqualTo(ClusterProtocol.DUPLICATE);
        fork(member, 3, 0L, 0L);
        assertThat(session.outcome).as("0 is never an incarnation").isEqualTo(ClusterProtocol.REFUSED);
        fork(member, 4, -1L, 0L);
        assertThat(session.outcome).as("nor -1, FIXP's null").isEqualTo(ClusterProtocol.REFUSED);
        fork(member, 5, 0x7777L | (1L << 61), 0L);
        assertThat(session.outcome).as("the low 60 bits of one the log has had").isEqualTo(ClusterProtocol.REFUSED);
        fork(member, 6, INCARNATION, 0L);
        assertThat(session.outcome).as("the parent's number").isEqualTo(ClusterProtocol.REFUSED);
        assertThat(member.service.incarnation()).isEqualTo(0x7777L);

        command(member, 1, 7, order(MOVING, 0, 101));
        member.service.outputRecord(member.service.eventNumber(), record);
        assertThat(record.getLong(ClusterProtocol.OUT_INCARNATION_OFFSET)).as("a later record").isEqualTo(0x7777L);

        Member restored = new Member(new int[] {MOVING}, MANUAL, List.of(), false);
        restored.service.restoreState(member.service.snapshotState(), restored.venue);
        assertThat(restored.service.incarnation()).as("the incarnation is in the snapshot").isEqualTo(0x7777L);
        fork(restored, 8, INCARNATION | (1L << 62), 0L);
        assertThat(session.outcome).as("and so is the list of those before").isEqualTo(ClusterProtocol.REFUSED);
        propose(restored, 0x1L);
        assertThat(session.replyBoundary).as("and the last output's position").isEqualTo(header.position());
    }

    @Test
    @DisplayName("a request of another format version is refused, counted, and changes nothing")
    void aRequestOfAnotherFormatVersionIsRefused() {
        Member member = new Member(new int[] {MOVING});
        command(member, 1, 1, order(MOVING, 0, 100));
        long canonical = canonicalDigest(member);
        long events = member.service.eventNumber();

        int length = codec.encode(order(MOVING, 1, 100), encodeBuffer, 0);
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH, encodeView, 0, length);
        member.sendRaw(ClusterProtocol.COMMAND, 1, 2, length);
        assertThat(session.outcome).as("version 0, as a release before T-0511 writes").isEqualTo(
                ClusterProtocol.WRONG_VERSION);
        assertThat(session.request).isEqualTo(2L);
        assertThat(member.service.otherVersionRequests()).isEqualTo(1L);
        assertThat(member.service.commandNumber()).isEqualTo(1L);
        assertThat(member.service.eventNumber()).isEqualTo(events);
        assertThat(canonicalDigest(member)).as("the venue is unchanged").isEqualTo(canonical);

        command(member, 1, 2, order(MOVING, 0, 101));
        assertThat(session.outcome).as("the producer's mark did not move").isEqualTo(ClusterProtocol.APPLIED);
    }

    @Test
    @DisplayName("past the fill id's range nothing reaches the engine, and orders and cancels are answered")
    void pastTheFillIdsRangeNothingReachesTheEngine() {
        Member member = new Member(new int[] {MOVING});
        MutableMatchingCommand resting = order(MOVING, 0, 100);
        command(member, 1, 1, resting);
        long restingOrder = resting.orderId();
        member.service.commandNumberForTest(ClusterProtocol.FILL_ID_COMMAND_LIMIT);
        assertThat(member.service.commandRangeUsed()).isEqualTo(1.0);
        byte[] venueBefore = venueBytes(member);
        int fillsBefore = member.fills().size();

        MutableMatchingCommand crossing = order(MOVING, 1, 100).clOrdId("C-CROSS");
        command(member, 1, 2, crossing);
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
        command(member, 1, 3, cancel);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        MatchingEvent refusal = lastEvent(member);
        assertThat(refusal.orderId()).isEqualTo(restingOrder);
        assertThat(refusal.isRequestRefusal()).as("the refusal of the cancel, not of the order").isTrue();
        assertThat(refusal.refusedCommandType()).isEqualTo(CommandType.CANCEL.wireValue());
        assertThat(refusal.refusalReason()).isEqualTo(RefusalReason.COMMAND_RANGE.wireValue());

        MutableMatchingCommand replace = new MutableMatchingCommand()
                .commandType(CommandType.CANCEL_REPLACE.wireValue()).sessionId(1).instrumentId(MOVING)
                .orderId(restingOrder).orderType(OrderType.LIMIT.wireValue()).price(99).quantity(5).clOrdId("");
        command(member, 1, 4, replace);
        assertThat(lastEvent(member).refusedCommandType()).isEqualTo(CommandType.CANCEL_REPLACE.wireValue());

        long events = member.service.eventNumber();
        command(member, 1, 5, new MutableMatchingCommand().commandType(CommandType.CANCEL_ALL_DAY.wireValue())
                .clOrdId(""));
        assertThat(session.outcome).as("a command no client sent has no such answer").isEqualTo(
                ClusterProtocol.EXHAUSTED);
        assertThat(member.service.eventNumber()).isEqualTo(events);

        assertThat(venueBytes(member)).as("the books and the bust index are unchanged").isEqualTo(venueBefore);
        command(member, 1, 5, order(MOVING, 0, 100));
        assertThat(session.outcome).as("each advanced the producer's mark: none is sent again for ever")
                .isEqualTo(ClusterProtocol.DUPLICATE);

        member.send(ClusterProtocol.FENCE, 2, 1, 0);
        assertThat(session.outcome).as("a fence goes on").isEqualTo(ClusterProtocol.APPLIED);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, 0x4242L);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH + 8, 0L);
        member.send(ClusterProtocol.FORK, 2, 2, 16);
        assertThat(member.service.incarnation()).as("and a fork").isEqualTo(0x4242L);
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
            commandWithBlock(member, 1, 1, order(MOVING, 0, 100).clOrdId("REST"), block, blockLength);
            commandWithBlock(member, 1, 2, order(MOVING, 1, 100).clOrdId("CROSS"), block, blockLength);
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
        source.migrate(ClusterProtocol.MIGRATE_BEGIN, 1, 1, MOVING, 0);
        MutableMatchingCommand order = order(MOVING, 0, 100).clOrdId("TAPPED");
        commandWithBlock(source, 1, 2, order, block(ClientBlock.TYPE_ORDER, ClientBlock.MAX_LENGTH),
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
        command(member, 1, 1, order(MOVING, 0, 100));
        byte[] venueBefore = venueBytes(member);
        int venueEvents = member.events.size();
        long events = member.service.eventNumber();
        byte[] block = block(ClientBlock.TYPE_SUSPENDED, ClientBlock.MIN_LENGTH + 40);

        suspended(member, 1, 2, block, block.length);

        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.command).as("it takes a command number").isEqualTo(2L);
        assertThat(member.service.eventNumber()).as("one record").isEqualTo(events + 1);
        assertThat(session.event).as("the ack names it").isEqualTo(events + 1);
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = member.service.outputRecord(events + 1, record);
        assertThat(length).as("the header alone").isEqualTo(ClusterProtocol.OUT_BODY_OFFSET);
        assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                .as("the record's kind says that the order is suspended").isEqualTo(ClusterProtocol.OUT_SUSPENDED);
        assertThat(record.getLong(ClusterProtocol.OUT_COMMAND_OFFSET)).isEqualTo(2L);
        assertThat(record.getInt(ClusterProtocol.OUT_COUNT_OFFSET)).isEqualTo(1);
        assertThat(record.getLong(ClusterProtocol.OUT_POSITION_OFFSET)).isEqualTo(header.position());
        assertThat(OutputRecording.isRecord(record, 0, length)).isTrue();
        assertThat(member.events).as("no processor saw it").hasSize(venueEvents);
        assertThat(venueBytes(member)).as("no book changed").isEqualTo(venueBefore);

        suspended(member, 1, 2, block, block.length);
        assertThat(session.outcome).as("a resend").isEqualTo(ClusterProtocol.DUPLICATE);
        assertThat(member.service.eventNumber()).isEqualTo(events + 1);

        member.service.commandNumberForTest(ClusterProtocol.FILL_ID_COMMAND_LIMIT);
        suspended(member, 1, 3, block, block.length);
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
            {ClusterProtocol.FORK, 15},
            {ClusterProtocol.MIGRATE_BEGIN, 3},
            {ClusterProtocol.MIGRATE_FENCE, 3},
            {ClusterProtocol.MIGRATE_CANCEL, 3},
            {ClusterProtocol.MIGRATE_ACTIVATE, 11},
            {ClusterProtocol.MIGRATE_LOAD, 19},
            {ClusterProtocol.MIGRATE_APPLY, 20 + ClusterProtocol.COMMAND_LENGTH - 1},
        };
        Member first = new Member(new int[] {MOVING});
        Member second = new Member(new int[] {MOVING});
        ingress.setMemory(0, ingress.capacity(), (byte) 0x7F); // what a read past the body would find
        for (final Member member : List.of(first, second)) {
            long request = 0;
            for (final int[] entry : shortBodies) {
                long events = member.service.eventNumber();
                member.send(entry[0], 1, ++request, entry[1]);
                assertThat(session.outcome).as("kind %d with a body of %d bytes", entry[0], entry[1])
                        .isEqualTo(ClusterProtocol.REFUSED);
                assertThat(session.command).as("it takes its number: every member does the same")
                        .isEqualTo(request);
                assertThat(member.service.eventNumber()).as("and writes no record").isEqualTo(events);
            }
            assertThat(member.service.malformedRequests()).isEqualTo(shortBodies.length);
            assertThat(member.events).as("nothing reached a processor").isEmpty();
            assertThat(member.service.incarnation()).as("the short fork changed nothing").isEqualTo(INCARNATION);
            member.send(ClusterProtocol.FENCE, 1, ++request, 0);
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
        command(member, 1, 1, order(MOVING, 0, 100));
        long canonical = canonicalDigest(member);
        long events = member.service.eventNumber();
        int offers = session.offers;

        for (int length = 0; length < ClusterProtocol.HEADER_LENGTH; length++) {
            member.service.onSessionMessage(session, 5L, ingress, 0, length, header);
        }
        int[][] unnumbered = {
            {ClusterProtocol.REPLAY, 15}, {ClusterProtocol.BOOK_REFRESH, 7}, {ClusterProtocol.INCARNATION, 7},
            {ClusterProtocol.ADD_OUTPUT_DESTINATION, 3},
        };
        for (final int[] entry : unnumbered) {
            member.send(entry[0], 0, 0, entry[1]);
        }
        ingress.putInt(ClusterProtocol.HEADER_LENGTH, 40); // an endpoint of 40 bytes, in a body of 4 + 10
        member.send(ClusterProtocol.ADD_OUTPUT_DESTINATION, 0, 0, 14);
        ingress.putInt(ClusterProtocol.HEADER_LENGTH, -1);
        member.send(ClusterProtocol.ADD_OUTPUT_DESTINATION, 0, 0, 14);

        assertThat(member.service.malformedRequests())
                .isEqualTo(ClusterProtocol.HEADER_LENGTH + unnumbered.length + 2);
        assertThat(session.offers).as("none is acknowledged").isEqualTo(offers);
        assertThat(member.service.commandNumber()).as("none takes a number").isEqualTo(1L);
        assertThat(member.service.eventNumber()).isEqualTo(events);
        assertThat(canonicalDigest(member)).isEqualTo(canonical);

        UnsafeBuffer longer = new UnsafeBuffer(new byte[ClusterProtocol.MAX_MESSAGE_LENGTH + 1]);
        int commandLength = codec.encode(order(MOVING, 1, 100), encodeBuffer, 0);
        longer.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.COMMAND));
        longer.putInt(ClusterProtocol.PRODUCER_OFFSET, PRODUCER);
        longer.putInt(ClusterProtocol.EPOCH_OFFSET, 1);
        longer.putLong(ClusterProtocol.REQUEST_OFFSET, 2L);
        longer.putBytes(ClusterProtocol.HEADER_LENGTH, encodeView, 0, commandLength);
        member.service.onSessionMessage(session, 6L, longer, 0, longer.capacity(), header);
        assertThat(session.outcome).as("an entry longer than the limit is refused, not copied").isEqualTo(
                ClusterProtocol.REFUSED);
        assertThat(member.fills()).as("its order never crossed").isEmpty();

        commandWithBlock(member, 1, 3, order(MOVING, 1, 100), block(ClientBlock.TYPE_ORDER,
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
        assertThat(ClusterProtocol.FORMAT_VERSION).as("T-0520's formats").isEqualTo(2);
        assertThat(ClusterProtocol.wholeEntry(ClusterProtocol.FENCE, ingress, 0, ClusterProtocol.HEADER_LENGTH))
                .isTrue();
        assertThat(ClusterProtocol.wholeEntry(MatchingClusteredService.DIGEST, ingress, 0,
                ClusterProtocol.HEADER_LENGTH)).isTrue();
        assertThat(ClusterProtocol.wholeEntry(99, ingress, 0, ClusterProtocol.HEADER_LENGTH))
                .as("an unknown kind is left to the service, which ignores it").isTrue();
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
    private void commandWithBlock(final Member member, final int epoch, final long requestNumber,
            final MutableMatchingCommand command, final byte[] block, final int blockLength) {
        int length = codec.encode(command, encodeBuffer, 0);
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH, encodeView, 0, length);
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH + length, block, 0, blockLength);
        member.send(ClusterProtocol.COMMAND, epoch, requestNumber, length + blockLength);
    }

    private void suspended(final Member member, final int epoch, final long requestNumber, final byte[] block,
            final int blockLength) {
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH, block, 0, blockLength);
        member.send(ClusterProtocol.SUSPENDED, epoch, requestNumber, blockLength);
    }


    private void propose(final Member member, final long incarnation) {
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, incarnation);
        member.send(ClusterProtocol.INCARNATION, 0, 0, 8);
    }

    private void fork(final Member member, final long requestNumber, final long incarnation, final long boundary) {
        ingress.putLong(ClusterProtocol.HEADER_LENGTH, incarnation);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH + 8, boundary);
        member.send(ClusterProtocol.FORK, 1, requestNumber, 16);
    }

    private long canonicalDigest(final Member member) {
        member.send(MatchingClusteredService.DIGEST, 0, 0, 0);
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
        member.send(ClusterProtocol.ADD_OUTPUT_DESTINATION, 0, 0, length);
    }

    private void command(final Member member, final int epoch, final long requestNumber,
            final MutableMatchingCommand command) {
        int length = codec.encode(command, encodeBuffer, 0);
        ingress.putBytes(ClusterProtocol.HEADER_LENGTH, encodeView, 0, length);
        member.send(ClusterProtocol.COMMAND, epoch, requestNumber, length);
    }

    /// A migration request whose body is the instrument and a long.
    private void request(final Member member, final int kind, final long requestNumber, final int instrumentId,
            final long value) {
        ingress.putInt(ClusterProtocol.HEADER_LENGTH, instrumentId);
        ingress.putLong(ClusterProtocol.HEADER_LENGTH + 4, value);
        member.send(kind, 1, requestNumber, 12);
    }

    private void applyTap(final Member member, final long requestNumber, final int instrumentId,
            final long sourceCommand, final MutableMatchingCommand command) {
        int length = codec.encode(command, encodeBuffer, 0);
        int at = ClusterProtocol.HEADER_LENGTH;
        ingress.putInt(at, instrumentId);
        ingress.putLong(at + 4, sourceCommand);
        ingress.putLong(at + 12, 1_000L);
        ingress.putBytes(at + 20, encodeView, 0, length);
        member.send(ClusterProtocol.MIGRATE_APPLY, 1, requestNumber, 20 + length);
    }

    private void loadChunk(final Member member, final int epoch, final long requestNumber, final int instrumentId,
            final long copiedAt, final int total, final int offset, final byte[] chunk) {
        int at = ClusterProtocol.HEADER_LENGTH;
        ingress.putInt(at, instrumentId);
        ingress.putLong(at + 4, copiedAt);
        ingress.putInt(at + 12, total);
        ingress.putInt(at + 16, offset);
        ingress.putBytes(at + 20, chunk);
        member.send(ClusterProtocol.MIGRATE_LOAD, epoch, requestNumber, 20 + chunk.length);
    }

    /// Loads a whole copy, as requests `after + 1` onwards.
    private void loadCopy(final Member member, final long after, final int instrumentId, final long copiedAt,
            final byte[] copy) {
        long requestNumber = after;
        for (int offset = 0; offset < copy.length; offset += ClusterProtocol.MIG_CHUNK) {
            loadChunk(member, 1, ++requestNumber, instrumentId, copiedAt, copy.length, offset, slice(copy, offset));
        }
    }

    private static int chunks(final byte[] copy) {
        return (copy.length + ClusterProtocol.MIG_CHUNK - 1) / ClusterProtocol.MIG_CHUNK;
    }

    private static byte[] slice(final byte[] copy, final int offset) {
        return Arrays.copyOfRange(copy, offset, Math.min(copy.length, offset + ClusterProtocol.MIG_CHUNK));
    }

    private long digest(final Member member) {
        member.send(MatchingClusteredService.DIGEST, 0, 0, 0);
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
        }

        void send(final int kind, final int epoch, final long requestNumber, final int bodyLength) {
            sendKindField(ClusterProtocol.versioned(kind), epoch, requestNumber, bodyLength);
        }

        /// A message as a release before T-0511 writes it: no format version in its kind.
        void sendRaw(final int kind, final int epoch, final long requestNumber, final int bodyLength) {
            sendKindField(kind, epoch, requestNumber, bodyLength);
        }

        private void sendKindField(final int kindField, final int epoch, final long requestNumber,
                final int bodyLength) {
            ingress.putInt(ClusterProtocol.KIND_OFFSET, kindField);
            ingress.putInt(ClusterProtocol.PRODUCER_OFFSET, PRODUCER);
            ingress.putInt(ClusterProtocol.EPOCH_OFFSET, epoch);
            ingress.putLong(ClusterProtocol.REQUEST_OFFSET, requestNumber);
            service.onSessionMessage(session, 1_000_000L * requestNumber, ingress, 0,
                    ClusterProtocol.HEADER_LENGTH + bodyLength, header);
        }

        void migrate(final int kind, final int epoch, final long requestNumber, final int instrumentId,
                final long value) {
            ingress.putInt(ClusterProtocol.HEADER_LENGTH, instrumentId);
            ingress.putLong(ClusterProtocol.HEADER_LENGTH + 4, value);
            send(kind, epoch, requestNumber, 12);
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

        @Override
        public long offer(final DirectBuffer buffer, final int offset, final int length) {
            if (ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.KIND_OFFSET))
                    == ClusterProtocol.INCARNATION_REPLY) {
                replyIncarnation = buffer.getLong(offset + ClusterProtocol.REPLY_INCARNATION_OFFSET);
                replyBoundary = buffer.getLong(offset + ClusterProtocol.REPLY_BOUNDARY_OFFSET);
                return result;
            }
            offers++;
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
