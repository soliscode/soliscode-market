/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/// T-0513 (ADR 056, section 5) — what a gateway on a matching cluster knows of the reports that
/// each session is owed: a first Logon must start at 1, a report of a session that is off is not
/// sent and the session is owed a tail, one of a session whose Logon is on its way is held, a tail
/// is sent from after the last record that the gateway itself sent and the held reports after it,
/// and a session stays owed until it has gone on.
@Tag("unit")
class WaitingReportsTest {

    private static final long INCARNATION = 0xA1L;
    private static final String FIRM = "FIRM1";

    private final WaitingReports waiting = new WaitingReports(2);
    private final List<WaitingReports.Place> places = new ArrayList<>();

    @BeforeEach
    void start() {
        assertThat(waiting.started()).isFalse();
        waiting.start(List.of(new WaitingReports.Place(INCARNATION, 100L), new WaitingReports.Place(INCARNATION, 40L)),
                new long[] {90L, 35L});
        assertThat(waiting.started()).isTrue();
        assertThat(waiting.shards()).isEqualTo(2);
    }

    @Test
    @DisplayName("a session's first Logon since the gateway started must start at 1; a later one need not")
    void theFirstLogonMustStartAtOne() {
        assertThat(waiting.logon(FIRM, false, places)).isEqualTo(WaitingReports.Logon.MUST_RESET);
        assertThat(places).as("a refused Logon is given no place").isEmpty();
        assertThat(waiting.logon(FIRM, true, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        assertThat(places).as("the tail is fetched as of the gateway's place in each shard").containsExactly(
                new WaitingReports.Place(INCARNATION, 100L), new WaitingReports.Place(INCARNATION, 40L));

        // The Logon came to nothing before the session was on: the next one is a first one too.
        waiting.off(FIRM);
        assertThat(waiting.logon(FIRM, false, places)).isEqualTo(WaitingReports.Logon.MUST_RESET);

        logOn(FIRM, List.of());
        waiting.off(FIRM);
        assertThat(waiting.logon(FIRM, false, places)).as("the numbers continue on a running gateway")
                .isEqualTo(WaitingReports.Logon.NOTHING_WAITS);
    }

    @Test
    @DisplayName("a report of a session that is off is not sent and the session is owed; one of a pending "
            + "session is held; one of a session that is on is sent")
    void whatIsDoneWithAReportNow() {
        assertThat(waiting.owed(FIRM)).isFalse();
        assertThat(waiting.now(FIRM)).as("off").isEqualTo(WaitingReports.Now.NOT_SENT);
        assertThat(waiting.notSent(FIRM)).isEqualTo(1L);
        assertThat(waiting.owed(FIRM)).isTrue();
        assertThat(waiting.now(null)).as("an order with no participant is not held back")
                .isEqualTo(WaitingReports.Now.SEND);

        waiting.logon(FIRM, true, places);
        assertThat(waiting.now(FIRM)).as("pending").isEqualTo(WaitingReports.Now.HOLD);
        assertThat(waiting.notSent(FIRM)).as("a report to hold is not one that was not sent").isEqualTo(1L);
        assertThat(waiting.isOn(FIRM)).isFalse();

        assertThat(waiting.fetched(FIRM, waiting.attempt(FIRM), List.of())).isTrue();
        assertThat(waiting.take(FIRM)).isNotNull();
        assertThat(waiting.on(FIRM)).isTrue();
        assertThat(waiting.isOn(FIRM)).isTrue();
        assertThat(waiting.isOn("OTHER")).isFalse();
        assertThat(waiting.now(FIRM)).as("on").isEqualTo(WaitingReports.Now.SEND);
        assertThat(waiting.owed(FIRM)).as("a session that has gone on is owed nothing").isFalse();
        assertThat(waiting.notSent(FIRM)).isEqualTo(1L);

        assertThat(waiting.notSent("OTHER")).isZero();
        assertThat(waiting.owed("OTHER")).isFalse();
    }

    @Test
    @DisplayName("the gateway's place moves with each event that is about to be routed")
    void thePlaceMovesWithEachEvent() {
        waiting.applied(0, 101L, INCARNATION);
        waiting.applied(1, 41L, INCARNATION + 1);
        waiting.applied(7, 999L, INCARNATION);
        waiting.applied(-1, 999L, INCARNATION);

        waiting.logon(FIRM, true, places);

        assertThat(places).containsExactly(new WaitingReports.Place(INCARNATION, 101L),
                new WaitingReports.Place(INCARNATION + 1, 41L));
    }

    @Test
    @DisplayName("what a pending session is sent: its tail, then the held reports after the place the tail was "
            + "fetched as of; a held report at or before that place is in the tail and is dropped")
    void theTailThenTheHeldReportsAfterTheCapturedPlace() {
        waiting.logon(FIRM, true, places); // as of 100 in shard 0 and 40 in shard 1
        MutableOeExecReportView atPlace = new MutableOeExecReportView();
        MutableOeExecReportView afterPlace = new MutableOeExecReportView();
        MutableOeCancelRejectView reject = new MutableOeCancelRejectView();
        waiting.hold(FIRM, 0, 100L, atPlace, 0L);
        waiting.hold(FIRM, 0, 101L, afterPlace, 77L);
        waiting.hold(FIRM, 1, 39L, new MutableOeExecReportView(), 0L);
        waiting.holdReject(FIRM, 1, 40L, new MutableOeCancelRejectView());
        waiting.holdReject(FIRM, 1, 41L, reject);
        waiting.hold(FIRM, 5, 1L, atPlace, 0L);
        waiting.fetched(FIRM, waiting.attempt(FIRM), List.of(report(0, 95L), report(1, 38L)));

        WaitingReports.Waiting waits = Objects.requireNonNull(waiting.take(FIRM));

        assertThat(waits.tail()).extracting(WaitingReports.Report::recordNumber).containsExactly(95L, 38L);
        assertThat(waits.held()).as("in the order they were held").containsExactly(
                new WaitingReports.Held(0, 101L, afterPlace, null, 77L),
                new WaitingReports.Held(1, 41L, null, reject, 0L),
                new WaitingReports.Held(5, 1L, atPlace, null, 0L));
        assertThat(waits.held().get(0).report()).as("the report that was given, not another").isSameAs(afterPlace);
        assertThat(waits.held().get(1).reject()).isSameAs(reject);

        assertThat(waiting.take(FIRM)).as("a tail is taken once: the Logon's tail is not there any more").isNull();
        assertThat(waiting.on(FIRM)).isTrue();
        assertThat(waiting.now(FIRM)).isEqualTo(WaitingReports.Now.SEND);
        assertThat(waiting.on(FIRM)).as("it is on already").isTrue();
        assertThat(waiting.take(FIRM)).as("a session that is on is not pending").isNull();
    }

    @Test
    @DisplayName("a report to hold for a session that is no longer pending is not kept: the session is owed it")
    void aReportToHoldForASessionThatIsNotPendingMakesItOwed() {
        logOn(FIRM, List.of());
        waiting.off(FIRM);
        assertThat(waiting.owed(FIRM)).isFalse();

        waiting.hold(FIRM, 0, 101L, new MutableOeExecReportView(), 0L);

        assertThat(waiting.owed(FIRM)).isTrue();
        assertThat(waiting.notSent(FIRM)).isEqualTo(1L);
        waiting.holdReject(FIRM, 0, 102L, new MutableOeCancelRejectView());
        assertThat(waiting.notSent(FIRM)).isEqualTo(2L);
        assertThat(waiting.logon(FIRM, false, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        assertThat(waiting.fetched(FIRM, waiting.attempt(FIRM), List.of())).isTrue();
        assertThat(Objects.requireNonNull(waiting.take(FIRM)).held()).as("it was not kept").isEmpty();
    }

    @Test
    @DisplayName("past the limit the held reports are dropped, the session is owed and nothing can be taken; "
            + "its next Logon fetches a tail and holds again")
    void pastTheLimitTheHeldReportsAreDropped() {
        logOn(FIRM, List.of());
        waiting.off(FIRM);
        assertThat(waiting.logon(FIRM, false, places)).isEqualTo(WaitingReports.Logon.NOTHING_WAITS);
        MutableOeExecReportView view = new MutableOeExecReportView();
        for (int i = 1; i <= WaitingReports.HELD_LIMIT; i++) {
            waiting.hold(FIRM, 0, 100L + i, view, 0L);
        }
        assertThat(waiting.owed(FIRM)).as("at the limit all are held").isFalse();
        assertThat(waiting.overflowed(FIRM)).isFalse();

        waiting.hold(FIRM, 0, 200_000L, view, 0L);

        assertThat(waiting.owed(FIRM)).isTrue();
        assertThat(waiting.overflowed(FIRM)).isTrue();
        assertThat(waiting.overflowed("OTHER")).isFalse();
        assertThat(waiting.take(FIRM)).as("more arrived than are held: the Logon has come to nothing").isNull();
        waiting.holdReject(FIRM, 0, 200_001L, new MutableOeCancelRejectView());
        assertThat(waiting.take(FIRM)).as("a later report does not start the holding again").isNull();

        // The same once more, ended by off() as the poller does.
        waiting.off(FIRM);
        waiting.logon(FIRM, false, places);
        for (int i = 0; i <= WaitingReports.HELD_LIMIT; i++) {
            waiting.hold(FIRM, 0, 300_000L + i, view, 0L);
        }
        assertThat(waiting.take(FIRM)).isNull();
        waiting.off(FIRM);
        assertThat(waiting.logon(FIRM, false, places)).as("owed").isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        assertThat(waiting.overflowed(FIRM)).as("a new Logon starts from nothing").isFalse();
        assertThat(waiting.fetched(FIRM, waiting.attempt(FIRM), List.of())).isTrue();
        waiting.hold(FIRM, 0, 500_000L, view, 0L);
        WaitingReports.Waiting waits = Objects.requireNonNull(waiting.take(FIRM));
        assertThat(waits.held()).as("the next Logon holds from nothing").hasSize(1);
    }

    @Test
    @DisplayName("a Logon that comes to nothing leaves the session owed: the next Logon fetches the tail again, "
            + "and only a session that has gone on is owed nothing")
    void aLogonThatComesToNothingLeavesTheSessionOwed() {
        logOn(FIRM, List.of());
        waiting.off(FIRM);
        assertThat(waiting.now(FIRM)).as("a report while the session is logged off")
                .isEqualTo(WaitingReports.Now.NOT_SENT);
        assertThat(waiting.logon(FIRM, false, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);

        // No replica answered: the Logon is refused.
        waiting.off(FIRM);

        assertThat(waiting.owed(FIRM)).isTrue();
        assertThat(waiting.logon(FIRM, false, places)).as("the report was not sent: it must be fetched again")
                .isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        waiting.fetched(FIRM, waiting.attempt(FIRM), List.of(report(0, 101L)));
        assertThat(Objects.requireNonNull(waiting.take(FIRM)).tail()).hasSize(1);
        waiting.sent(FIRM, 0, 101L, true);
        assertThat(waiting.on(FIRM)).isTrue();
        assertThat(waiting.owed(FIRM)).isFalse();

        waiting.off(FIRM);
        assertThat(waiting.logon(FIRM, false, places)).as("nothing new since it was on")
                .isEqualTo(WaitingReports.Logon.NOTHING_WAITS);
    }

    @Test
    @DisplayName("with no tail fetched, a report held at the very place the Logon was given is sent")
    void aReportHeldAtTheCapturedPlaceIsSentWhenNoTailIsFetched() {
        logOn(FIRM, List.of());
        waiting.off(FIRM);
        // The routing thread has taken record 101's place, and has not yet looked at its session.
        waiting.applied(0, 101L, INCARNATION);

        assertThat(waiting.logon(FIRM, false, places)).as("nothing is owed yet")
                .isEqualTo(WaitingReports.Logon.NOTHING_WAITS);
        assertThat(places.get(0).recordNumber()).isEqualTo(101L);
        assertThat(waiting.now(FIRM)).isEqualTo(WaitingReports.Now.HOLD);
        waiting.hold(FIRM, 0, 101L, new MutableOeExecReportView(), 0L);

        WaitingReports.Waiting waits = Objects.requireNonNull(waiting.take(FIRM));

        assertThat(waits.tail()).isEmpty();
        assertThat(waits.held()).as("no tail has it: it is sent from what was held")
                .extracting(WaitingReports.Held::recordNumber).containsExactly(101L);
    }

    @Test
    @DisplayName("a Logon with nothing waiting that comes to nothing leaves the session owed what was held for it")
    void aLogonWithNothingWaitingThatComesToNothingLeavesTheSessionOwed() {
        logOn(FIRM, List.of());
        waiting.off(FIRM);
        assertThat(waiting.logon(FIRM, false, places)).isEqualTo(WaitingReports.Logon.NOTHING_WAITS);
        waiting.hold(FIRM, 0, 101L, new MutableOeExecReportView(), 0L);

        waiting.off(FIRM);

        assertThat(waiting.owed(FIRM)).isTrue();
        assertThat(waiting.logon(FIRM, false, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        assertThat(waiting.fetched(FIRM, waiting.attempt(FIRM), List.of())).isTrue();
        assertThat(Objects.requireNonNull(waiting.take(FIRM)).held()).as("what was held went with the Logon")
                .isEmpty();
    }

    @Test
    @DisplayName("a session that was on and went off with nothing missed lacks nothing at its next Logon")
    void aSessionThatMissedNothingLacksNothing() {
        logOn(FIRM, List.of());
        assertThat(waiting.now(FIRM)).isEqualTo(WaitingReports.Now.SEND);
        waiting.sent(FIRM, 0, 101L, true);

        waiting.off(FIRM);

        assertThat(waiting.owed(FIRM)).isFalse();
        assertThat(waiting.logon(FIRM, false, places)).isEqualTo(WaitingReports.Logon.NOTHING_WAITS);
        waiting.hold(FIRM, 0, 102L, new MutableOeExecReportView(), 0L);
        WaitingReports.Waiting waits = Objects.requireNonNull(waiting.take(FIRM));
        assertThat(waits.tail()).as("no tail is needed, and none is waited for").isEmpty();
        assertThat(waits.held()).extracting(WaitingReports.Held::recordNumber).containsExactly(102L);
        WaitingReports.Waiting again = Objects.requireNonNull(waiting.take(FIRM));
        assertThat(again.held()).as("the held reports are taken once").isEmpty();
        assertThat(waiting.on(FIRM)).isTrue();
    }

    @Test
    @DisplayName("each Logon that makes the session pending has a number of its own; one that is refused or "
            + "changes nothing has none")
    void eachLogonThatMakesTheSessionPendingHasANumber() {
        assertThat(waiting.attempt(FIRM)).as("before any Logon").isZero();
        waiting.logon(FIRM, false, places); // must reset
        assertThat(waiting.attempt(FIRM)).isZero();

        assertThat(waiting.logon(FIRM, true, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        assertThat(waiting.attempt(FIRM)).isEqualTo(1L);
        assertThat(waiting.logon(FIRM, true, places)).isEqualTo(WaitingReports.Logon.LEFT_AS_IT_IS);
        assertThat(waiting.attempt(FIRM)).as("a Logon that changes nothing").isEqualTo(1L);

        assertThat(waiting.fetched(FIRM, 1L, List.of())).isTrue();
        assertThat(waiting.take(FIRM)).isNotNull();
        waiting.on(FIRM);
        assertThat(waiting.logon(FIRM, true, places)).isEqualTo(WaitingReports.Logon.LEFT_AS_IT_IS);
        assertThat(waiting.attempt(FIRM)).isEqualTo(1L);
        waiting.off(FIRM);
        assertThat(waiting.logon(FIRM, false, places)).isEqualTo(WaitingReports.Logon.NOTHING_WAITS);
        assertThat(waiting.attempt(FIRM)).as("a Logon with nothing waiting counts too").isEqualTo(2L);
        assertThat(waiting.attempt("OTHER")).isZero();
    }

    @Test
    @DisplayName("a session that is registered before the tail that its Logon needs is fetched is given "
            + "nothing: it stays owed, and its next Logon fetches the tail")
    void aSessionRegisteredBeforeItsTailIsFetchedIsGivenNothing() {
        assertThat(waiting.logon(FIRM, true, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        waiting.hold(FIRM, 0, 101L, new MutableOeExecReportView(), 0L);

        // The session is registered through another connection than the one whose Logon is held.
        assertThat(waiting.take(FIRM)).as("the tail goes first, and it is not there").isNull();
        assertThat(waiting.overflowed(FIRM)).as("not because there were too many").isFalse();

        waiting.off(FIRM);
        assertThat(waiting.owed(FIRM)).isTrue();
        assertThat(waiting.isOn(FIRM)).isFalse();
        assertThat(waiting.logon(FIRM, true, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        assertThat(waiting.fetched(FIRM, waiting.attempt(FIRM), List.of(report(0, 95L), report(0, 101L)))).isTrue();
        assertThat(Objects.requireNonNull(waiting.take(FIRM)).tail()).extracting(WaitingReports.Report::recordNumber)
                .containsExactly(95L, 101L);
    }

    @Test
    @DisplayName("a tail belongs to one Logon: one that was fetched for an earlier Logon is dropped and changes "
            + "nothing, and the latest Logon's is taken")
    void aTailOfAnEarlierLogonIsDropped() {
        waiting.logon(FIRM, true, places); // as of record 100 of shard 0
        long first = waiting.attempt(FIRM);
        waiting.off(FIRM);
        waiting.applied(0, 103L, INCARNATION);
        assertThat(waiting.logon(FIRM, true, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        long second = waiting.attempt(FIRM);
        assertThat(first).isEqualTo(1L);
        assertThat(second).isEqualTo(2L);

        // The first Logon's fetch was slow: its tail is as of the older place.
        assertThat(waiting.fetched(FIRM, first, List.of(report(0, 95L)))).isFalse();

        assertThat(waiting.take(FIRM)).as("the latest Logon's tail is still not fetched").isNull();
        assertThat(waiting.fetched(FIRM, second, List.of(report(0, 95L), report(0, 102L)))).isTrue();
        assertThat(waiting.fetched(FIRM, first, List.of(report(0, 95L)))).as("also after the right one").isFalse();
        assertThat(Objects.requireNonNull(waiting.take(FIRM)).tail()).extracting(WaitingReports.Report::recordNumber)
                .as("the tail as of the latest Logon's place").containsExactly(95L, 102L);
        assertThat(waiting.on(FIRM)).isTrue();
        assertThat(waiting.fetched(FIRM, second, List.of())).as("a session that is on takes no tail").isFalse();
    }

    @Test
    @DisplayName("at a later Logon the tail's reports up to the last record that the gateway sent are left out")
    void aLaterTailStartsAfterTheLastRecordSent() {
        logOn(FIRM, List.of());
        waiting.sent(FIRM, 0, 110L, true);
        waiting.sent(FIRM, 0, 105L, true);
        waiting.sent(FIRM, 9, 1L, true);
        waiting.sent(FIRM, -1, 1L, true);
        waiting.sent(null, 0, 500L, true);
        waiting.off(FIRM);
        assertThat(waiting.now(FIRM)).isEqualTo(WaitingReports.Now.NOT_SENT);
        List<WaitingReports.Report> tail = List.of(report(0, 108L), report(0, 110L), report(0, 111L), report(1, 36L),
                report(5, 1L), report(-1, 1L));

        assertThat(waiting.lacking(FIRM, tail)).extracting(WaitingReports.Report::recordNumber)
                .containsExactly(111L, 36L);
        assertThat(waiting.lacking("OTHER", tail)).as("a session that was sent nothing lacks all of it")
                .extracting(WaitingReports.Report::recordNumber).containsExactly(108L, 110L, 111L, 36L);

        assertThat(waiting.logon(FIRM, false, places)).as("a report waits").isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        waiting.fetched(FIRM, waiting.attempt(FIRM), tail);
        assertThat(Objects.requireNonNull(waiting.take(FIRM)).tail()).extracting(WaitingReports.Report::recordNumber)
                .containsExactly(111L, 36L);
    }

    @Test
    @DisplayName("a session that did not take a report is off and owed from there on, and its next tail has it")
    void aSessionThatDidNotTakeAReportIsOff() {
        logOn(FIRM, List.of());

        waiting.sent(FIRM, 0, 120L, false);

        assertThat(waiting.owed(FIRM)).isTrue();
        assertThat(waiting.notSent(FIRM)).isEqualTo(1L);
        assertThat(waiting.now(FIRM)).isEqualTo(WaitingReports.Now.NOT_SENT);
        assertThat(waiting.notSent(FIRM)).isEqualTo(2L);
        assertThat(waiting.on(FIRM)).as("not pending: it does not go on").isFalse();
        assertThat(waiting.logon(FIRM, false, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        waiting.fetched(FIRM, waiting.attempt(FIRM), List.of(report(0, 120L)));
        assertThat(Objects.requireNonNull(waiting.take(FIRM)).tail()).hasSize(1);
    }

    @Test
    @DisplayName("a pending session that does not take a report is off and owed, and what was fetched and held "
            + "for it is dropped")
    void aPendingSessionThatDidNotTakeAReportLosesItsTailAndHeldReports() {
        waiting.logon(FIRM, true, places);
        waiting.fetched(FIRM, waiting.attempt(FIRM), List.of(report(0, 95L), report(0, 96L)));
        waiting.hold(FIRM, 0, 101L, new MutableOeExecReportView(), 0L);

        waiting.sent(FIRM, 0, 95L, false);

        assertThat(waiting.take(FIRM)).as("not pending any more").isNull();
        assertThat(waiting.on(FIRM)).isFalse();
        assertThat(waiting.owed(FIRM)).isTrue();
        assertThat(waiting.logon(FIRM, true, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        assertThat(waiting.take(FIRM)).as("the tail of the Logon before is not this one's").isNull();
        assertThat(waiting.fetched(FIRM, waiting.attempt(FIRM), List.of())).isTrue();
        WaitingReports.Waiting waits = Objects.requireNonNull(waiting.take(FIRM));
        assertThat(waits.tail()).isEmpty();
        assertThat(waits.held()).isEmpty();
    }

    @Test
    @DisplayName("a tail that arrives for a session that is no longer pending is dropped")
    void aTailForASessionThatIsNotPendingIsDropped() {
        waiting.logon(FIRM, true, places);
        waiting.off(FIRM);

        assertThat(waiting.fetched(FIRM, waiting.attempt(FIRM), List.of(report(0, 95L)))).isFalse();

        assertThat(waiting.take(FIRM)).isNull();
        assertThat(waiting.logon(FIRM, true, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
        assertThat(waiting.take(FIRM)).as("the late tail was not kept").isNull();
        waiting.off("UNKNOWN");
        assertThat(waiting.owed("UNKNOWN")).isFalse();
    }

    @Test
    @DisplayName("a session that keeps its own reports is always on, also after a report that it refused")
    void aSessionThatKeepsItsOwnReportsIsAlwaysOn() {
        waiting.alwaysOn("FIXP1");

        assertThat(waiting.now("FIXP1")).isEqualTo(WaitingReports.Now.SEND);
        waiting.sent("FIXP1", 0, 200L, false);
        waiting.off("FIXP1");
        assertThat(waiting.now("FIXP1")).isEqualTo(WaitingReports.Now.SEND);
        assertThat(waiting.notSent("FIXP1")).isZero();
        assertThat(waiting.owed("FIXP1")).isFalse();
        assertThat(waiting.logon("FIXP1", false, places)).isEqualTo(WaitingReports.Logon.LEFT_AS_IT_IS);
    }

    @Test
    @DisplayName("a report at or before the gateway's fence record may have been sent by the gateway before")
    void aReportAtOrBeforeTheFenceMayHaveBeenSent() {
        assertThat(waiting.possiblySent(0, 90L)).isTrue();
        assertThat(waiting.possiblySent(0, 91L)).isFalse();
        assertThat(waiting.possiblySent(1, 35L)).isTrue();
        assertThat(waiting.possiblySent(1, 36L)).isFalse();
        assertThat(waiting.possiblySent(2, 1L)).as("no such shard").isFalse();
        assertThat(waiting.possiblySent(-1, 1L)).isFalse();
    }

    @Test
    @DisplayName("a Logon for a session that is on changes nothing of it: its reports are still sent, and no "
            + "place is given")
    void aLogonForASessionThatIsOnChangesNothing() {
        logOn(FIRM, List.of());
        List<WaitingReports.Place> untouched = new ArrayList<>(List.of(new WaitingReports.Place(7L, 7L)));

        assertThat(waiting.logon(FIRM, true, untouched)).isEqualTo(WaitingReports.Logon.LEFT_AS_IT_IS);
        assertThat(waiting.logon(FIRM, false, untouched)).isEqualTo(WaitingReports.Logon.LEFT_AS_IT_IS);

        assertThat(untouched).as("no tail is to be fetched").containsExactly(new WaitingReports.Place(7L, 7L));
        assertThat(waiting.now(FIRM)).as("the session is still on: it is not made pending")
                .isEqualTo(WaitingReports.Now.SEND);
        assertThat(waiting.notSent(FIRM)).isZero();
        assertThat(waiting.on(FIRM)).isTrue();
    }

    @Test
    @DisplayName("a Logon for a session whose Logon is on its way changes nothing of it: what was fetched and "
            + "held stays, as of the first Logon's place")
    void aLogonForASessionThatIsPendingChangesNothing() {
        waiting.logon(FIRM, true, places);
        waiting.fetched(FIRM, waiting.attempt(FIRM), List.of(report(0, 95L)));
        waiting.applied(0, 101L, INCARNATION);
        waiting.hold(FIRM, 0, 101L, new MutableOeExecReportView(), 0L);
        List<WaitingReports.Place> untouched = new ArrayList<>(List.of(new WaitingReports.Place(7L, 7L)));

        assertThat(waiting.logon(FIRM, true, untouched)).isEqualTo(WaitingReports.Logon.LEFT_AS_IT_IS);
        assertThat(waiting.logon(FIRM, false, untouched)).as("not refused either: it is not this Logon's to say")
                .isEqualTo(WaitingReports.Logon.LEFT_AS_IT_IS);

        assertThat(untouched).containsExactly(new WaitingReports.Place(7L, 7L));
        assertThat(waiting.now(FIRM)).isEqualTo(WaitingReports.Now.HOLD);
        WaitingReports.Waiting waits = Objects.requireNonNull(waiting.take(FIRM));
        assertThat(waits.tail()).extracting(WaitingReports.Report::recordNumber).containsExactly(95L);
        assertThat(waits.held()).as("101 is after the first Logon's place (100), which was not moved")
                .extracting(WaitingReports.Held::recordNumber).containsExactly(101L);
    }

    @Test
    @DisplayName("once the routing thread owns the state, a session's state is changed on that thread only; "
            + "a report on its way is never refused")
    void aSessionsStateIsChangedOnTheOwnerThreadOnly() throws InterruptedException {
        Thread other = new Thread(() -> { }, "the-routing-thread");
        waiting.ownedBy(other);
        waiting.ownedBy(other);

        assertThatThrownBy(() -> waiting.logon(FIRM, true, places)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the-routing-thread");
        assertThatThrownBy(() -> waiting.off(FIRM)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> waiting.on(FIRM)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> waiting.take(FIRM)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> waiting.fetched(FIRM, 1L, List.of())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> waiting.alwaysOn(FIRM)).isInstanceOf(IllegalStateException.class);
        assertThat(waiting.now(FIRM)).as("the routing path has no check").isEqualTo(WaitingReports.Now.NOT_SENT);

        waiting.ownedBy(Thread.currentThread());
        assertThat(waiting.logon(FIRM, true, places)).isEqualTo(WaitingReports.Logon.FETCH_TAIL);
    }

    /// Logs a session on with a tail, with nothing read meanwhile.
    private void logOn(final String compId, final List<WaitingReports.Report> tail) {
        waiting.logon(compId, true, places);
        waiting.fetched(compId, waiting.attempt(compId), tail);
        assertThat(waiting.take(compId)).isNotNull();
        assertThat(waiting.on(compId)).isTrue();
    }

    private static WaitingReports.Report report(final int shard, final long recordNumber) {
        return new WaitingReports.Report(shard, recordNumber, mock(MatchingEvent.class), null);
    }
}
