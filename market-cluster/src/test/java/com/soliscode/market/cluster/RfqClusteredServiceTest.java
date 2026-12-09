/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.VenueCommandIds;
import com.soliscode.market.rfq.KeyedRfqTimers;
import com.soliscode.market.rfq.SessionsCleared;

import io.aeron.DirectBufferVector;
import io.aeron.cluster.service.ClientSession;
import io.aeron.logbuffer.BufferClaim;
import io.aeron.logbuffer.Header;

import static com.soliscode.market.cluster.RfqClusterFixtures.FIRM_DEALER;
import static com.soliscode.market.cluster.RfqClusterFixtures.FIRM_REQUESTER;
import static com.soliscode.market.cluster.RfqClusterFixtures.OFFER;
import static com.soliscode.market.cluster.RfqClusterFixtures.Rec;
import static com.soliscode.market.cluster.RfqClusterFixtures.events;
import static com.soliscode.market.cluster.RfqClusterFixtures.hit;
import static com.soliscode.market.cluster.RfqClusterFixtures.logon;
import static com.soliscode.market.cluster.RfqClusterFixtures.pass;
import static com.soliscode.market.cluster.RfqClusterFixtures.quote;
import static com.soliscode.market.cluster.RfqClusterFixtures.request;
import static com.soliscode.market.cluster.RfqClusterFixtures.session;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/// T-0614 (ADR 066, box 1): the RFQ engine as a shard's service, given each entry as the cluster gives it
/// (no cluster behind it: its timers are fired here as the cluster's timer events). The requester is on
/// gateway 1 (producer 1), the dealer on gateway 2.
@Tag("unit")
class RfqClusteredServiceTest {

    private static final long INCARNATION = 0x0123_4567_89AB_CDEFL;
    private static final int GATEWAY_1 = 1;
    private static final int GATEWAY_2 = 2;
    private static final int REQUESTER = session(GATEWAY_1, 1);
    private static final int DEALER = session(GATEWAY_2, 1);
    private static final long WINDOW_MS = 30_000L;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long DATE = 20_261_209L;

    /// The timers of each engine built, in order.
    private final List<KeyedRfqTimers> timers = new ArrayList<>();

    private RfqClusteredService service(final int restartMode) {
        RfqClusteredService service = new RfqClusteredService(RfqClusterFixtures.engineFactory(timers::add),
                "aeron:udp?endpoint=localhost:0", List.of(), ClusterProtocol.OUTPUT_STREAM_ID, 1 << 10);
        service.shard(RfqProtocol.SHARD);
        return service;
    }

    /// A started service with its incarnation, both gateways' epochs, the dealer and the requester logged on.
    private Log started(final int restartMode) {
        RfqClusteredService service = service(restartMode);
        service.startDetached(null);
        Log log = new Log(service);
        log.incarnation();
        log.open(GATEWAY_1);
        log.open(GATEWAY_2);
        log.next(GATEWAY_2, logon(DEALER, "DLR-A", true, FIRM_DEALER));
        log.next(GATEWAY_1, logon(REQUESTER, "BUY-SIDE", false, FIRM_REQUESTER));
        return log;
    }

    @Test
    @DisplayName("a command is applied once, under its command number and log time; its events are records with "
            + "the identity of #511; a resend and a gap are refused")
    void aCommandIsAppliedOnceUnderItsNumber() {
        Log log = started(SessionsCleared.END);
        RfqClusteredService service = log.service;
        long before = service.eventNumber();

        log.next(GATEWAY_1, request(REQUESTER, false, WINDOW_MS));

        assertThat(log.replies.outcome).isEqualTo(ClusterProtocol.APPLIED);
        long command = log.replies.command;
        assertThat(command).isEqualTo(service.commandNumber());
        List<Rec> events = events(service, before);
        assertThat(events).as("the request's events").isNotEmpty()
                .allSatisfy(rec -> {
                    assertThat(rec.command()).isEqualTo(command);
                    assertThat(rec.incarnation()).isEqualTo(INCARNATION);
                    assertThat(rec.shard()).isEqualTo(RfqProtocol.SHARD);
                });
        assertThat(events.stream().map(Rec::count).toList()).as("numbered in the entry")
                .isEqualTo(java.util.stream.IntStream.rangeClosed(1, events.size()).boxed().toList());
        assertThat(events.stream().map(Rec::record).toList()).as("one record after another")
                .isEqualTo(java.util.stream.LongStream.rangeClosed(before + 1, service.eventNumber()).boxed()
                        .toList());
        long logMs = log.timeNanos / NANOS_PER_MILLI;
        assertThat(events).filteredOn(rec -> rec.type() == RfqEvent.REQUEST_ACCEPTED).singleElement()
                .satisfies(rec -> {
                    assertThat(rec.event().rfqId()).isEqualTo(1L);
                    assertThat(rec.event().transactTimeMs()).as("the entry's log time").isEqualTo(logMs);
                    assertThat(rec.event().expireTimeMs()).as("its window, from the log time")
                            .isEqualTo(logMs + WINDOW_MS);
                });
        assertThat(events).filteredOn(rec -> rec.type() == RfqEvent.INVITATION).as("the dealer invited")
                .singleElement().satisfies(rec -> assertThat(rec.event().targetSessionId()).isEqualTo(DEALER));
        assertThat(timers.getFirst().size()).as("the window's timer").isOne();
        byte[] digest = service.engine().stateDigest();

        long records = service.eventNumber();
        log.command(GATEWAY_1, log.lastRequest(GATEWAY_1), request(REQUESTER, false, WINDOW_MS));
        assertThat(log.replies.outcome).as("a resend").isEqualTo(ClusterProtocol.DUPLICATE);
        log.command(GATEWAY_1, log.lastRequest(GATEWAY_1) + 2, request(REQUESTER, false, WINDOW_MS));
        assertThat(log.replies.outcome).as("a request past the next").isEqualTo(ClusterProtocol.GAP);
        assertThat(service.eventNumber()).as("nothing written").isEqualTo(records);
        assertThat(service.commandNumber()).as("no number taken").isEqualTo(command);
        assertThat(service.engine().stateDigest()).as("nothing applied").isEqualTo(digest);
    }

    @Test
    @DisplayName("a command the codec cannot read is refused and counted; so is one too short to be read")
    void aMalformedCommandIsRefused() {
        Log log = started(SessionsCleared.END);
        RfqClusteredService service = log.service;
        byte[] digest = service.engine().stateDigest();
        long records = service.eventNumber();

        byte[] garbage = new byte[64];
        java.util.Arrays.fill(garbage, (byte) 0x7F);
        log.raw(GATEWAY_1, log.lastRequest(GATEWAY_1) + 1, garbage);
        assertThat(log.replies.outcome).isEqualTo(ClusterProtocol.REFUSED);
        assertThat(service.refusedCommands()).isOne();

        log.raw(GATEWAY_1, log.lastRequest(GATEWAY_1) + 1, new byte[1]);
        assertThat(log.replies.outcome).as("too short to be a command").isEqualTo(ClusterProtocol.REFUSED);
        assertThat(service.malformedRequests()).isOne();

        assertThat(service.eventNumber()).as("nothing written").isEqualTo(records);
        assertThat(service.engine().stateDigest()).as("nothing applied").isEqualTo(digest);
        log.next(GATEWAY_1, request(REQUESTER, false, WINDOW_MS));
        assertThat(log.replies.outcome).as("the producer's next request").isEqualTo(ClusterProtocol.APPLIED);
    }

    @Test
    @DisplayName("a SESSIONS_CLEARED (type 15) from a client is refused: only the service makes one")
    void sessionsClearedFromAClientIsRefused() {
        Log log = started(SessionsCleared.END);
        RfqClusteredService service = log.service;
        log.next(GATEWAY_1, request(REQUESTER, false, WINDOW_MS));
        byte[] digest = service.engine().stateDigest();
        long records = service.eventNumber();

        log.next(GATEWAY_1, RfqClusterFixtures.sessionsCleared(GATEWAY_1));

        assertThat(log.replies.outcome).isEqualTo(ClusterProtocol.REFUSED);
        assertThat(service.refusedCommands()).isOne();
        assertThat(service.eventNumber()).isEqualTo(records);
        assertThat(service.engine().stateDigest()).as("the requester's RFQ goes on").isEqualTo(digest);
    }

    @Test
    @DisplayName("a timer event is an entry: it takes a command number and applies the expiry under it; an "
            + "event of no current arming takes its number and writes nothing")
    void aTimerEventIsAnEntry() {
        Log log = started(SessionsCleared.END);
        RfqClusteredService service = log.service;
        log.next(GATEWAY_1, request(REQUESTER, true, WINDOW_MS));
        long requestedAt = log.timeNanos / NANOS_PER_MILLI;
        log.next(GATEWAY_2, quote(1L, DEALER, OFFER));
        KeyedRfqTimers keyed = timers.getFirst();
        long window = keyed.lastCorrelationId();
        assertThat(keyed.size()).isOne();

        long command = service.commandNumber();
        long records = service.eventNumber();
        log.timer(window + 99, requestedAt + 1_000L);
        assertThat(service.commandNumber()).as("an entry of its own").isEqualTo(command + 1);
        assertThat(service.eventNumber()).as("no arming of that id: nothing").isEqualTo(records);

        log.timer(window, requestedAt + WINDOW_MS);
        assertThat(service.commandNumber()).isEqualTo(command + 2);
        List<Rec> expiry = events(service, records);
        assertThat(expiry).as("the window's close").isNotEmpty()
                .allSatisfy(rec -> assertThat(rec.command()).isEqualTo(command + 2));
        assertThat(expiry).filteredOn(rec -> rec.type() == RfqEvent.QUOTE_PRESENTED).as("sealed quotes shown")
                .singleElement().satisfies(rec -> assertThat(rec.event().rfqId()).isEqualTo(1L));
        assertThat(keyed.size()).as("the key fired").isZero();

        long after = service.eventNumber();
        log.timer(window, requestedAt + WINDOW_MS + 1);
        assertThat(service.eventNumber()).as("the same id again: passed over").isEqualTo(after);

        log.next(GATEWAY_1, hit(1L, REQUESTER, 1L));
        Rec check = only(events(service, after), RfqEvent.RISK_CHECK);
        log.next(GATEWAY_1, pass(check.event().checkId()));
        assertThat(events(service, after)).filteredOn(rec -> rec.type() == RfqEvent.TRADE_EXECUTED).hasSize(2);
    }

    @Test
    @DisplayName("a snapshot restores to the same digest and bytes, with the timers' map and counter: a timer "
            + "armed before it fires after a restore, as on the member that took it")
    void aSnapshotRestoresTheEngineAndItsTimers() {
        Log log = started(SessionsCleared.END);
        RfqClusteredService service = log.service;
        log.next(GATEWAY_1, request(REQUESTER, true, WINDOW_MS));
        long requestedAt = log.timeNanos / NANOS_PER_MILLI;
        log.next(GATEWAY_2, quote(1L, DEALER, OFFER));
        KeyedRfqTimers keyed = timers.getFirst();
        byte[] snapshot = service.snapshotState();

        RfqClusteredService restored = service(SessionsCleared.END);
        restored.startDetached(snapshot);
        KeyedRfqTimers restoredTimers = timers.getLast();

        assertThat(restoredTimers).isNotSameAs(keyed);
        assertThat(restoredTimers.lastCorrelationId()).as("the counter").isEqualTo(keyed.lastCorrelationId());
        assertThat(restoredTimers.size()).as("the keys").isEqualTo(keyed.size()).isOne();
        assertThat(restoredTimers.toString()).isEqualTo(keyed.toString());
        assertThat(restored.engine().stateDigest()).isEqualTo(service.engine().stateDigest());
        assertThat(restored.snapshotState()).as("written again, the same bytes").isEqualTo(snapshot);
        assertThat(restored.commandNumber()).isEqualTo(service.commandNumber());
        assertThat(restored.eventNumber()).isEqualTo(service.eventNumber());

        Log second = log.copyFor(restored);
        long records = service.eventNumber();
        long window = keyed.lastCorrelationId();
        log.timer(window, requestedAt + WINDOW_MS);
        second.timer(window, requestedAt + WINDOW_MS);

        assertThat(only(events(restored, records), RfqEvent.QUOTE_PRESENTED)).as("fired after the restore")
                .isNotNull();
        assertThat(recordBytes(restored, records)).as("the same records").isEqualTo(recordBytes(service, records));
        assertThat(restored.engine().stateDigest()).isEqualTo(service.engine().stateDigest());
        assertThat(restoredTimers.size()).isZero();
        assertThat(restored.snapshotState()).isEqualTo(service.snapshotState());
    }

    @Test
    @DisplayName("a key armed again before its earlier arming's timer event: that event is passed over, and the "
            + "new arming expires at its own deadline")
    void aKeyArmedAgainPassesOverTheEarlierEvent() {
        Log log = started(SessionsCleared.END);
        RfqClusteredService service = log.service;
        log.next(GATEWAY_1, request(REQUESTER, false, WINDOW_MS));
        long at = log.timeNanos / NANOS_PER_MILLI;
        KeyedRfqTimers keyed = timers.getFirst();
        log.next(GATEWAY_2, quote(1L, DEALER, OFFER, at + 5_000L));
        long first = keyed.lastCorrelationId();
        log.next(GATEWAY_2, quote(1L, DEALER, OFFER - 100L, at + 10_000L));
        long second = keyed.lastCorrelationId();
        assertThat(second).as("a fresh id for the same key").isGreaterThan(first);
        assertThat(keyed.size()).as("the window and the dealer's one quote").isEqualTo(2);

        long records = service.eventNumber();
        log.timer(first, at + 5_000L);
        assertThat(service.eventNumber()).as("the earlier arming's event: passed over").isEqualTo(records);
        log.timer(second, at + 10_000L);
        List<Rec> expired = events(service, records);
        assertThat(expired).filteredOn(rec -> rec.type() == RfqEvent.QUOTE_EXPIRED)
                .as("the new arming: the dealer's live quote expires, told to both").hasSize(2)
                .allSatisfy(rec -> assertThat(rec.event().quoteId()).isEqualTo(2L));
        assertThat(only(expired, RfqEvent.RFQ_ENDED).event().text()).as("its only quote gone").isEqualTo("No quotes");
        assertThat(keyed.size()).as("the ended RFQ's window cancelled").isZero();
    }

    @Test
    @DisplayName("a halt before a snapshot still refuses a request after a restore from it, with no later state")
    void aHaltSurvivesASnapshot() {
        Log log = started(SessionsCleared.END);
        log.next(GATEWAY_1, RfqClusterFixtures.halted());
        RfqClusteredService restored = service(SessionsCleared.END);
        restored.startDetached(log.service.snapshotState());
        Log second = log.copyFor(restored);
        long records = restored.eventNumber();

        second.next(GATEWAY_1, request(REQUESTER, false, WINDOW_MS));

        assertThat(only(events(restored, records), RfqEvent.REQUEST_REJECTED).event().rfqId()).isEqualTo(1L);
        assertThat(events(restored, records)).noneMatch(rec -> rec.type() == RfqEvent.INVITATION);
    }

    @Test
    @DisplayName("END: a gateway given a new epoch has its sessions ended with the disconnect rules: its "
            + "requester's RFQ ends, told to the requester and the dealer, and its timers go")
    void endClearsTheProducersSessionsWithTheDisconnectRules() {
        Log log = started(SessionsCleared.END);
        RfqClusteredService service = log.service;
        log.next(GATEWAY_1, request(REQUESTER, false, WINDOW_MS));
        log.next(GATEWAY_2, quote(1L, DEALER, OFFER));
        long records = service.eventNumber();
        long command = service.commandNumber();

        log.open(GATEWAY_1);
        assertThat(events(service, records)).as("nothing until the gateway's start command").allSatisfy(
                rec -> assertThat(rec.type()).isNotEqualTo(RfqEvent.RFQ_ENDED));
        records = service.eventNumber();
        log.next(GATEWAY_1, RfqClusterFixtures.start(GATEWAY_1, RfqRunSettings.RESTART_END, 0L, 0L, 1d));

        assertThat(service.commandNumber()).isEqualTo(command + 2);
        List<Rec> cleared = events(service, records);
        assertThat(cleared).as("under the start command's number").isNotEmpty()
                .allSatisfy(rec -> assertThat(rec.command()).isEqualTo(command + 2));
        assertThat(cleared).filteredOn(rec -> rec.type() == RfqEvent.RFQ_ENDED && rec.event().rfqId() == 1L)
                .isNotEmpty().allSatisfy(rec -> assertThat(rec.event().text()).isEqualTo("Requester disconnected"));
        assertThat(cleared).filteredOn(rec -> rec.type() == RfqEvent.DEALER_NOTICE).as("the dealer quoting")
                .hasSize(1);
        assertThat(timers.getFirst().size()).as("the ended RFQ's timers are cancelled").isZero();

        long after = service.eventNumber();
        log.next(GATEWAY_2, quote(1L, DEALER, OFFER - 500L));
        assertThat(events(service, after)).filteredOn(rec -> rec.type() == RfqEvent.QUOTE_STATUS)
                .singleElement().satisfies(rec -> assertThat(rec.event().text()).isEqualTo("Quote window has closed"));
    }

    @Test
    @DisplayName("REBUILD: a gateway given a new epoch has its sessions cleared without the disconnect rules: "
            + "the RFQ goes on, and trades once its requester is back")
    void rebuildClearsTheProducersSessionsAndTheRfqGoesOn() {
        Log log = started(SessionsCleared.REBUILD);
        RfqClusteredService service = log.service;
        log.next(GATEWAY_1, request(REQUESTER, false, WINDOW_MS));
        log.next(GATEWAY_2, quote(1L, DEALER, OFFER));
        long records = service.eventNumber();

        log.open(GATEWAY_1);
        log.next(GATEWAY_1, RfqClusterFixtures.start(GATEWAY_1, RfqRunSettings.RESTART_REBUILD, 0L, 0L, 1d));

        assertThat(events(service, records)).as("nothing told").isEmpty();
        assertThat(timers.getFirst().size()).as("the window's timer stays").isOne();
        log.next(GATEWAY_1, logon(REQUESTER, "BUY-SIDE", false, FIRM_REQUESTER));
        long after = service.eventNumber();
        log.next(GATEWAY_1, hit(1L, REQUESTER, 1L));
        Rec check = only(events(service, after), RfqEvent.RISK_CHECK);
        log.next(GATEWAY_1, pass(check.event().checkId()));
        assertThat(events(service, after)).filteredOn(rec -> rec.type() == RfqEvent.TRADE_EXECUTED).hasSize(2);
    }

    @Test
    @DisplayName("T-0614: the log's time is read through the venue clock's mapping a start command carries; a "
            + "stopped clock holds it, and a mapping to an earlier time is the time from then on")
    void theLogsTimeIsTheVenueClocks() {
        Log log = started(SessionsCleared.END);
        RfqClusteredService service = log.service;
        long venueMs = 1_900_000_000_000L;
        log.next(GATEWAY_1, RfqClusterFixtures.start(GATEWAY_1, RfqRunSettings.RESTART_END, venueMs,
                log.timeNanos / NANOS_PER_MILLI, 0d));
        long records = service.eventNumber();

        log.next(GATEWAY_1, request(REQUESTER, false, WINDOW_MS));

        assertThat(events(service, records)).filteredOn(rec -> rec.type() == RfqEvent.REQUEST_ACCEPTED)
                .singleElement().satisfies(rec -> assertThat(rec.event().transactTimeMs())
                        .as("the venue's time, a stopped clock's").isEqualTo(venueMs));

        // A mapping to an earlier venue time (the clock moved back) is the time from then on, as a new run's clock
        // was: a new RFQ's times, and so its deadlines, are the new mapping's.
        long earlier = venueMs - 86_400_000L;
        log.next(GATEWAY_1, RfqClusterFixtures.start(GATEWAY_1, RfqRunSettings.RESTART_END, earlier,
                log.timeNanos / NANOS_PER_MILLI, 0d));
        records = service.eventNumber();
        log.next(GATEWAY_1, request(REQUESTER, false, WINDOW_MS));
        assertThat(events(service, records)).filteredOn(rec -> rec.type() == RfqEvent.REQUEST_ACCEPTED)
                .singleElement().satisfies(rec -> assertThat(rec.event().transactTimeMs()).isEqualTo(earlier));
    }

    @Test
    @DisplayName("T-0614: a start command's mapping needs an anchor and a rate of 0 or more; its restart mode is END "
            + "unless its settings say REBUILD")
    void aStartCommandsMappingAndMode() {
        assertThat(RfqClusteredService.isMapping(1L, 1d)).isTrue();
        assertThat(RfqClusteredService.isMapping(1L, 0d)).as("a stopped clock").isTrue();
        assertThat(RfqClusteredService.isMapping(0L, 1d)).as("no anchor").isFalse();
        assertThat(RfqClusteredService.isMapping(1L, -1d)).isFalse();
        assertThat(RfqClusteredService.isMapping(1L, Double.NaN)).isFalse();
        assertThat(RfqClusteredService.isMapping(1L, Double.POSITIVE_INFINITY)).isFalse();
        assertThat(RfqClusteredService.clearMode(null)).isEqualTo(SessionsCleared.END);
        assertThat(RfqClusteredService.clusterNanos(5_000L, 0L, 0L, 1d)).as("no mapping").isEqualTo(5_000_000_000L);
        assertThat(RfqClusteredService.clusterNanos(2_000L, 1_000L, 10_000L, 2d)).as("twice as fast")
                .isEqualTo(10_500_000_000L);
        long farAhead = RfqClusteredService.FAR_AHEAD_MS * NANOS_PER_MILLI;
        assertThat(RfqClusteredService.clusterNanos(2_000L, 1_000L, 10_000L, 0d)).as("stopped").isEqualTo(farAhead);
        assertThat(RfqClusteredService.clusterNanos(1_000L + 900_000L, 1_000L, 1_900_000_000_000L, 1e-7))
                .as("so slow it would overflow").isEqualTo(farAhead);
        assertThat(RfqClusteredService.clearMode(RfqClusterFixtures.start(1, RfqRunSettings.RESTART_REBUILD, 0L, 0L,
                1d).runSettings())).isEqualTo(SessionsCleared.REBUILD);
        assertThat(RfqClusteredService.clearMode(RfqClusterFixtures.start(1, RfqRunSettings.RESTART_END, 0L, 0L,
                1d).runSettings())).isEqualTo(SessionsCleared.END);
    }

    @Test
    @DisplayName("T-0617: a day cut is admitted once by its venue command id: VENUE_COMMAND_TAKEN, then its marker, "
            + "both with the id under its number; a repeat writes nothing, across a snapshot too; id 0 is never "
            + "passed over")
    void aDayCutIsAdmittedOnceByItsVenueCommandId() {
        Log log = started(SessionsCleared.END);
        RfqClusteredService service = log.service;
        long first = VenueCommandIds.of(GATEWAY_1, 5L);
        long before = service.eventNumber();

        log.next(GATEWAY_1, RfqClusterFixtures.cut(DATE, first));

        long command = service.commandNumber();
        assertThat(events(service, before)).extracting(Rec::type, rec -> rec.event().tradeId(), Rec::command)
                .containsExactly(tuple(RfqEvent.VENUE_COMMAND_TAKEN, first, command),
                        tuple(RfqEvent.EOD_CUT, first, command));
        assertThat(only(events(service, before), RfqEvent.EOD_CUT).event().price()).isEqualTo(DATE);
        long records = service.eventNumber();
        byte[] digest = service.engine().stateDigest();

        log.next(GATEWAY_1, RfqClusterFixtures.cut(DATE, first));
        log.next(GATEWAY_1, RfqClusterFixtures.cut(DATE + 1, VenueCommandIds.of(GATEWAY_1, 4L)));
        assertThat(log.replies.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(service.eventNumber()).as("a repeat, and an id below the mark: nothing written")
                .isEqualTo(records);
        assertThat(service.engine().stateDigest()).isEqualTo(digest);

        RfqClusteredService restored = service(SessionsCleared.END);
        restored.startDetached(service.snapshotState());
        Log second = log.copyFor(restored);
        second.next(GATEWAY_1, RfqClusterFixtures.cut(DATE, first));
        assertThat(restored.eventNumber()).as("the mark kept in the snapshot").isEqualTo(records);

        long other = VenueCommandIds.of(GATEWAY_2, 1L);
        second.next(GATEWAY_2, RfqClusterFixtures.cut(DATE + 1, other));
        assertThat(events(restored, records)).extracting(Rec::type)
                .as("another producer's mark is its own").containsExactly(RfqEvent.VENUE_COMMAND_TAKEN,
                        RfqEvent.EOD_CUT);
        long afterOther = restored.eventNumber();
        second.next(GATEWAY_1, RfqClusterFixtures.cut(DATE + 2, 0L));
        second.next(GATEWAY_1, RfqClusterFixtures.cut(DATE + 2, 0L));
        assertThat(events(restored, afterOther)).extracting(Rec::type, rec -> rec.event().tradeId())
                .as("id 0: applied each time, with no record of its taking")
                .containsExactly(tuple(RfqEvent.EOD_CUT, 0L), tuple(RfqEvent.EOD_CUT, 0L));
    }

    @Test
    @DisplayName("T-0617: both legs of a trade carry the notional basis its request's terms gave, across a snapshot")
    void bothLegsCarryTheRequestsNotionalBasisAcrossASnapshot() {
        Log log = started(SessionsCleared.END);
        RfqClusteredService service = log.service;
        NotionalBasis basis = new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 100L);
        log.next(GATEWAY_1, request(REQUESTER, false, WINDOW_MS, basis));
        log.next(GATEWAY_2, quote(1L, DEALER, OFFER));
        long after = service.eventNumber();
        log.next(GATEWAY_1, hit(1L, REQUESTER, 1L));
        Rec check = only(events(service, after), RfqEvent.RISK_CHECK);
        RfqClusteredService restored = service(SessionsCleared.END);
        restored.startDetached(service.snapshotState());
        assertThat(restored.engine().stateDigest()).isEqualTo(service.engine().stateDigest());
        Log second = log.copyFor(restored);
        long records = restored.eventNumber();

        second.next(GATEWAY_1, pass(check.event().checkId()));

        assertThat(events(restored, records)).filteredOn(rec -> rec.type() == RfqEvent.TRADE_EXECUTED).hasSize(2)
                .allSatisfy(rec -> {
                    assertThat(rec.event().priceBasis()).isEqualTo(PriceBasis.PERCENT_OF_PAR);
                    assertThat(rec.event().multiplier()).isEqualTo(100L);
                });
    }

    private static Rec only(final List<Rec> events, final int type) {
        List<Rec> found = events.stream().filter(rec -> rec.type() == type).toList();
        assertThat(found).as("events of type " + type + " in " + events.stream().map(Rec::type).toList())
                .hasSize(1);
        return found.getFirst();
    }

    /// The bytes of a service's records after `after`.
    private static List<String> recordBytes(final ShardService service, final long after) {
        List<String> records = new ArrayList<>();
        UnsafeBuffer record = new UnsafeBuffer(new byte[RfqProtocol.MAX_RECORD_LENGTH]);
        for (long number = after + 1; number <= service.eventNumber(); number++) {
            int length = service.outputRecord(number, record);
            byte[] bytes = new byte[length];
            record.getBytes(0, bytes);
            records.add(java.util.HexFormat.of().formatHex(bytes));
        }
        return records;
    }

    /// Writes entries to a service as the cluster gives them: each producer's requests in its epoch, each a
    /// millisecond of log time after the one before.
    private static final class Log {
        private final RfqClusteredService service;
        private final Replies replies = new Replies();
        private final UnsafeBuffer ingress = new UnsafeBuffer(new byte[RfqProtocol.MAX_REQUEST_LENGTH]);
        private final Header header = new Header(0, 16).buffer(new UnsafeBuffer(new byte[64])).offset(0);
        private final RfqCommandWriter writer = new RfqCommandWriter();
        private final Map<Integer, Integer> epochs = new HashMap<>();
        private final Map<Integer, Long> requests = new HashMap<>();
        private long timeNanos = 1_000_000_000L * (ClusterProtocol.EPOCH_ORIGIN_SECONDS + 100);

        Log(final RfqClusteredService serviceArg) {
            this.service = serviceArg;
        }

        /// The same producers, epochs, request numbers and time, for another service.
        Log copyFor(final RfqClusteredService other) {
            Log copy = new Log(other);
            copy.epochs.putAll(epochs);
            copy.requests.putAll(requests);
            copy.timeNanos = timeNanos;
            return copy;
        }

        void incarnation() {
            ingress.putLong(ClusterProtocol.HEADER_LENGTH, INCARNATION);
            send(ClusterProtocol.INCARNATION, GATEWAY_1, 0, 0L, Long.BYTES);
            assertThat(service.incarnation()).isEqualTo(INCARNATION);
        }

        void open(final int producer) {
            ingress.putLong(ClusterProtocol.HEADER_LENGTH, 77L);
            ingress.putLong(ClusterProtocol.HEADER_LENGTH + Long.BYTES, 0L);
            send(ClusterProtocol.OPEN_EPOCH, producer, 0, 0L, 2 * Long.BYTES);
            assertThat(replies.epoch).as("an epoch given").isPositive();
            epochs.put(producer, replies.epoch);
            requests.put(producer, 0L);
        }

        long lastRequest(final int producer) {
            return requests.getOrDefault(producer, 0L);
        }

        /// The producer's next request.
        void next(final int producer, final RfqCommand command) {
            long request = lastRequest(producer) + 1;
            requests.put(producer, request);
            command(producer, request, command);
            assertThat(replies.outcome).as("request " + request + " of producer " + producer).isIn(
                    ClusterProtocol.APPLIED, ClusterProtocol.REFUSED);
        }

        void command(final int producer, final long request, final RfqCommand command) {
            int length = writer.write(command, ingress, ClusterProtocol.HEADER_LENGTH);
            send(ClusterProtocol.COMMAND, producer, epochs.getOrDefault(producer, 0), request, length);
        }

        /// A command entry with a body of given bytes; the request number is the producer's next.
        void raw(final int producer, final long request, final byte[] body) {
            requests.put(producer, request);
            ingress.putBytes(ClusterProtocol.HEADER_LENGTH, body);
            send(ClusterProtocol.COMMAND, producer, epochs.getOrDefault(producer, 0), request, body.length);
        }

        /// The cluster's timer event of an id, at a log time.
        void timer(final long correlationId, final long atMs) {
            timeNanos = Math.max(timeNanos + NANOS_PER_MILLI, atMs * NANOS_PER_MILLI);
            service.onTimerEvent(correlationId, timeNanos);
        }

        private void send(final int kind, final int producer, final int epoch, final long request,
                final int bodyLength) {
            ingress.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(kind));
            ingress.putInt(ClusterProtocol.PRODUCER_OFFSET, producer);
            ingress.putInt(ClusterProtocol.EPOCH_OFFSET, epoch);
            ingress.putLong(ClusterProtocol.REQUEST_OFFSET, request);
            ingress.putLong(ClusterProtocol.CLIENT_SEQUENCE_OFFSET, 0L);
            timeNanos += NANOS_PER_MILLI;
            service.onSessionMessage(replies, timeNanos, ingress, 0, ClusterProtocol.HEADER_LENGTH + bodyLength,
                    header);
        }
    }

    /// The clients' session: keeps the last acknowledgement and the epoch given.
    private static final class Replies implements ClientSession {
        int outcome = -1;
        long command;
        int epoch;

        @Override
        public long offer(final DirectBuffer buffer, final int offset, final int length) {
            int kind = ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.KIND_OFFSET));
            if (kind == ClusterProtocol.ACK) {
                outcome = buffer.getInt(offset + ClusterProtocol.ACK_OUTCOME_OFFSET);
                command = buffer.getLong(offset + ClusterProtocol.ACK_COMMAND_OFFSET);
            } else if (kind == ClusterProtocol.EPOCH_GRANT) {
                epoch = buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET);
            }
            return 1L;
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
            return 1L;
        }

        @Override
        public long tryClaim(final int length, final BufferClaim bufferClaim) {
            return 1L;
        }
    }
}
