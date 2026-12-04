/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.aggregation.ReadBackProtocol.RecordId;
import com.soliscode.market.aggregation.ReadBackProtocol.TailReport;
import com.soliscode.market.aggregation.ReadBackState;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.WaitingReports;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0513 (ADR 056, section 5) — a participant logs on to a gateway on a matching cluster: its
/// first Logon since the gateway started must start at 1; the reports that wait are fetched from a
/// replica off the FIX engine's thread before the Logon is answered, and with no replica the Logon
/// is refused and the session stays owed; a later Logon with nothing waiting asks no replica; a
/// Logon that comes to nothing turns the session off; a fetch whose connection has ended is not
/// made; and after the Logon the reports are sent on the poller's thread, the logon entry following
/// them, or the session is logged out when there were too many. Also how a replica's tail becomes
/// the reports that the session layer sends.
@Tag("unit")
class GatewayLogonsTest {

    private static final String FIRM = "FIRM1";
    private static final long INCARNATION = 0xA1L;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final long ORDER_ID = (3L << 48) | 21L;
    private static final long PX = 101_0000L;

    private final WaitingReports waiting = new WaitingReports(2);
    private final ArtioOutboundEventPoller poller = mock(ArtioOutboundEventPoller.class);
    private final Deque<Runnable> queued = new ArrayDeque<>();
    private final List<String> asked = new ArrayList<>();
    /// The Logons' time-outs, which the test runs when it lets a Logon's time run out.
    private final List<Runnable> timeouts = new ArrayList<>();
    private final List<String> loggedOut = new ArrayList<>();
    private final List<WaitingReports.Report> sent = new ArrayList<>();
    private final List<String> rounds = new ArrayList<>();
    private final List<Long> deadlines = new ArrayList<>();
    /// What the replica answers; `null` for no replica.
    private @Nullable List<TailReport> replicaTail = List.of();
    /// What happens while the replica is asked.
    private Runnable duringFetch = () -> { };
    /// Whether the poller finds that more reports arrived than are held.
    private boolean tooMany;
    private int entries;
    private GatewayLogons logons;

    @BeforeEach
    void setUp() {
        waiting.start(List.of(new WaitingReports.Place(INCARNATION, 100L), new WaitingReports.Place(0L, 0L)),
                new long[] {90L, 0L});
        logons = new GatewayLogons(waiting, (compId, places, deadlineNanos) -> {
            asked.add(compId + " " + places);
            deadlines.add(deadlineNanos);
            duringFetch.run();
            return replicaTail;
        }, poller, Runnable::run, queued::add, (delay, task) -> timeouts.add(task), id -> id == 1 ? "AAPL" : null,
                (compId, connectionId, text) -> loggedOut.add(compId + ": " + text), TIMEOUT);
        // The poller's thread, played at once: it takes what waits, and the session goes on, or is off.
        doAnswer(call -> {
            String compId = call.getArgument(0);
            ArtioOutboundEventPoller.AfterWaiting after = call.getArgument(2);
            if (waiting.isOn(compId)) {
                rounds.add("on already");
                after.on();
                return null;
            }
            WaitingReports.Waiting waits = tooMany ? null : waiting.take(compId);
            if (waits == null) {
                waiting.off(compId);
                rounds.add(tooMany ? "off tooMany" : "off");
                after.off(tooMany);
            } else {
                sent.addAll(waits.tail());
                assertThat(waiting.on(compId)).isTrue();
                rounds.add("on");
                after.on();
            }
            return null;
        }).when(poller).sendWaitingBetweenEvents(any(), anyLong(), any());
    }

    // ------------------------------------------------------------ the Logon

    @Test
    @DisplayName("a first Logon that does not start at 1 is refused with the text that says to reset, and no "
            + "replica is asked")
    void aFirstLogonNotAtOneIsRefused() {
        Answered answer = new Answered();

        logons.onLogon(FIRM, 57, 1L, answer);

        assertThat(answer.said).containsExactly("refuse: " + GatewayLogons.RESET_TEXT);
        assertThat(GatewayLogons.RESET_TEXT).contains("ResetSeqNumFlag(141)=Y");
        assertThat(queued).isEmpty();
        assertThat(asked).isEmpty();
        logons.connectionClosed(1L);
        assertThat(isPending()).isFalse();
    }

    @Test
    @DisplayName("a first Logon at 1 is held while its tail is fetched off the engine's thread, as of the "
            + "gateway's place in each shard, and accepted once the tail is in")
    void aFirstLogonAtOneFetchesTheTail() {
        replicaTail = List.of(tailReport(0, 95L, fill(), after(60L, 40L, 40L * PX, "CL-1", "")));
        Answered answer = new Answered();

        long before = System.nanoTime();
        logons.onLogon(FIRM, 1, 1L, answer);
        long arrived = System.nanoTime();
        assertThat(answer.said).as("held").isEmpty();
        assertThat(asked).as("not on the FIX engine's thread").isEmpty();

        // The fetch waits its turn for a while: the time allowed is still counted from the Logon's arrival.
        while (System.nanoTime() - arrived < 2_000_000L) {
            Thread.onSpinWait();
        }
        drain();
        assertThat(asked).containsExactly(FIRM + " [" + new RecordId(INCARNATION, 100L) + ", " + RecordId.NONE + "]");
        assertThat(deadlines).hasSize(1);
        assertThat(deadlines.get(0) - (before + TIMEOUT.toNanos())).as("not before the arrival plus the time allowed")
                .isGreaterThanOrEqualTo(0L);
        assertThat(deadlines.get(0) - (arrived + TIMEOUT.toNanos())).as("counted from the arrival, not from the "
                + "fetch's start").isLessThanOrEqualTo(0L);
        assertThat(answer.said).containsExactly("accept");

        logons.loggedOn(FIRM, 1L, () -> entries++);
        assertThat(sent).extracting(WaitingReports.Report::recordNumber).containsExactly(95L);
        assertThat(rounds).containsExactly("on");
        assertThat(entries).as("the logon entry follows the reports").isEqualTo(1);
        assertThat(waiting.now(FIRM)).as("on").isEqualTo(WaitingReports.Now.SEND);
        assertThat(loggedOut).isEmpty();
    }

    @Test
    @DisplayName("with no replica the Logon is refused with a text, and the session is off and owed")
    void withNoReplicaTheLogonIsRefused() {
        replicaTail = null;
        Answered answer = new Answered();

        logons.onLogon(FIRM, 1, 1L, answer);
        drain();

        assertThat(answer.said).containsExactly("refuse: " + GatewayLogons.NO_REPLICA_TEXT);
        assertThat(isPending()).isFalse();
        assertThat(waiting.owed(FIRM)).isTrue();
        assertThat(loggedOut).as("refused, not logged out").isEmpty();
        logons.connectionClosed(1L);
        assertThat(waiting.logon(FIRM, false, new ArrayList<>())).as("its next Logon is a first one too")
                .isEqualTo(WaitingReports.Logon.MUST_RESET);
    }

    @Test
    @DisplayName("a Logon that no replica answers does not lose the reports that wait: the next Logon fetches "
            + "them, and only after they are sent does a Logon ask no replica")
    void aLogonThatNoReplicaAnswersLeavesTheReportsWaiting() {
        logOn(1L);
        logons.loggedOff(FIRM, 1L);
        assertThat(waiting.now(FIRM)).as("a report while it is logged off").isEqualTo(WaitingReports.Now.NOT_SENT);
        asked.clear();

        replicaTail = null;
        Answered refused = new Answered();
        logons.onLogon(FIRM, 57, 2L, refused);
        drain();
        assertThat(refused.said).containsExactly("refuse: " + GatewayLogons.NO_REPLICA_TEXT);
        assertThat(asked).hasSize(1);

        replicaTail = List.of(tailReport(0, 101L, fill(), after(60L, 40L, 40L * PX, "CL-1", "")));
        Answered again = new Answered();
        logons.onLogon(FIRM, 58, 3L, again);
        assertThat(again.said).as("held for the tail: the report was never sent").isEmpty();
        drain();
        assertThat(asked).as("the replica is asked again").hasSize(2);
        assertThat(again.said).containsExactly("accept");
        logons.loggedOn(FIRM, 1L, () -> entries++);
        assertThat(sent).extracting(WaitingReports.Report::recordNumber).containsExactly(101L);

        logons.loggedOff(FIRM, 1L);
        Answered nothing = new Answered();
        logons.onLogon(FIRM, 80, 4L, nothing);
        assertThat(nothing.said).as("nothing new since it was on").containsExactly("accept");
        assertThat(asked).hasSize(2);
    }

    @Test
    @DisplayName("a later Logon with nothing waiting is accepted at once, with no replica asked; one of a "
            + "session that is owed reports fetches them")
    void aLaterLogonWithNothingWaiting() {
        logOn(1L);
        logons.loggedOff(FIRM, 1L);
        asked.clear();
        Answered answer = new Answered();

        logons.onLogon(FIRM, 57, 2L, answer);

        assertThat(answer.said).containsExactly("accept");
        assertThat(queued).isEmpty();
        assertThat(asked).isEmpty();
        logons.loggedOn(FIRM, 1L, () -> entries++);
        assertThat(rounds).containsExactly("on", "on");
        assertThat(entries).isEqualTo(2);

        logons.loggedOff(FIRM, 1L);
        assertThat(waiting.now(FIRM)).as("off: owed").isEqualTo(WaitingReports.Now.NOT_SENT);
        Answered counted = new Answered();
        logons.onLogon(FIRM, 80, 3L, counted);
        assertThat(counted.said).as("held for the tail").isEmpty();
        drain();
        assertThat(asked).hasSize(1);
        assertThat(counted.said).containsExactly("accept");
    }

    @Test
    @DisplayName("the end of a pending Logon's connection turns the session off; another connection's end "
            + "does nothing")
    void theEndOfAPendingLogonsConnection() {
        logons.onLogon(FIRM, 1, 1L, new Answered());
        drain();

        logons.connectionClosed(99L);
        assertThat(isPending()).as("another connection").isTrue();

        logons.connectionClosed(1L);
        assertThat(isPending()).isFalse();
        logons.connectionClosed(1L);
    }

    @Test
    @DisplayName("a Logon for a session whose Logon is on its way is accepted at once and changes nothing: no "
            + "second fetch, and the first Logon's connection stays the pending one")
    void aLogonForASessionThatIsPendingIsAccepted() {
        Answered first = new Answered();
        Answered second = new Answered();
        logons.onLogon(FIRM, 1, 1L, first);

        logons.onLogon(FIRM, 57, 2L, second);

        assertThat(second.said).as("the engine decides between the two connections").containsExactly("accept");
        assertThat(queued).as("only the first Logon's fetch").hasSize(1);
        assertThat(first.said).isEmpty();

        logons.connectionClosed(2L);
        assertThat(isPending()).as("the second connection's end changes nothing").isTrue();
        drain();
        assertThat(asked).hasSize(1);
        assertThat(first.said).containsExactly("accept");
        logons.connectionClosed(1L);
        assertThat(isPending()).as("the pending Logon's connection ended").isFalse();
    }

    @Test
    @DisplayName("a Logon whose fetch is still queued at its deadline is refused then, and its fetch asks no replica")
    void aLogonWhoseFetchIsStillQueuedIsRefusedAtItsDeadline() {
        Answered answer = new Answered();
        logons.onLogon(FIRM, 1, 1L, answer);
        assertThat(queued).as("every thread is busy: the fetch waits").hasSize(1);
        assertThat(timeouts).hasSize(1);

        timeouts.get(0).run();

        assertThat(answer.said).containsExactly("refuse: " + GatewayLogons.NO_REPLICA_TEXT);
        assertThat(waiting.owed(FIRM)).isTrue();
        assertThat(isPending()).isFalse();
        drain();
        assertThat(asked).as("the fetch of a Logon that is answered asks no replica").isEmpty();
        assertThat(answer.said).as("answered once").hasSize(1);
    }

    @Test
    @DisplayName("a Logon that is answered in time is not refused when its time runs out")
    void aLogonAnsweredInTimeIsNotRefusedLater() {
        Answered answer = new Answered();
        logons.onLogon(FIRM, 1, 1L, answer);
        drain();
        assertThat(answer.said).containsExactly("accept");

        timeouts.get(0).run();

        assertThat(answer.said).containsExactly("accept");
        assertThat(isPending()).as("still the participant's pending Logon").isTrue();
    }

    @Test
    @DisplayName("a tail that cannot be read refuses the Logon, and the session stays owed")
    void aTailThatCannotBeReadRefusesTheLogon() {
        duringFetch = () -> {
            throw new IllegalStateException("a record that cannot be decoded");
        };
        Answered answer = new Answered();
        logons.onLogon(FIRM, 1, 1L, answer);
        drain();

        assertThat(answer.said).containsExactly("refuse: " + GatewayLogons.NO_REPLICA_TEXT);
        assertThat(waiting.owed(FIRM)).isTrue();
        assertThat(isPending()).isFalse();
    }

    @Test
    @DisplayName("a fetch whose connection ended while it waited its turn is not made: no replica is asked, "
            + "the Logon is refused, and the session stays owed")
    void aFetchWhoseConnectionEndedIsSkipped() {
        Answered answer = new Answered();
        logons.onLogon(FIRM, 1, 1L, answer);
        assertThat(queued).hasSize(1);

        logons.connectionClosed(1L);
        drain();

        assertThat(asked).as("no replica is asked for a Logon that is gone").isEmpty();
        assertThat(answer.said).as("refused, which a connection that has ended does not notice")
                .containsExactly("refuse: " + GatewayLogons.NO_REPLICA_TEXT);
        assertThat(waiting.owed(FIRM)).isTrue();
        assertThat(isPending()).isFalse();
    }

    @Test
    @DisplayName("a fetch whose connection ended is skipped also when its participant has logged on again "
            + "meanwhile: only the later Logon's fetch is made")
    void aFetchThatLostToALaterLogonIsSkipped() {
        Answered first = new Answered();
        Answered second = new Answered();
        logons.onLogon(FIRM, 1, 1L, first);
        logons.connectionClosed(1L);
        logons.onLogon(FIRM, 1, 2L, second);
        assertThat(queued).hasSize(2);

        drain();

        assertThat(asked).hasSize(1);
        assertThat(first.said).containsExactly("refuse: " + GatewayLogons.NO_REPLICA_TEXT);
        assertThat(second.said).containsExactly("accept");
        assertThat(isPending()).isTrue();
    }

    @Test
    @DisplayName("once the session is registered, the end of its Logon's connection is the acceptor's to tell")
    void afterTheRegistrationTheConnectionsEndDoesNothing() {
        logOn(1L);

        logons.connectionClosed(1L);
        assertThat(waiting.now(FIRM)).as("still on").isEqualTo(WaitingReports.Now.SEND);

        logons.loggedOff(FIRM, 1L);
        assertThat(waiting.now(FIRM)).isEqualTo(WaitingReports.Now.NOT_SENT);
    }

    @Test
    @DisplayName("a Logon for a session that is on is accepted at once, and nothing of the session is touched: "
            + "no replica is asked, it stays on, and the end of that Logon's connection leaves it on")
    void aLogonForASessionThatIsOnIsAccepted() {
        logOn(1L);
        asked.clear();
        Answered answer = new Answered();

        logons.onLogon(FIRM, 1, 2L, answer);

        assertThat(answer.said).as("the engine decides between the two connections").containsExactly("accept");
        assertThat(queued).isEmpty();
        assertThat(asked).isEmpty();
        assertThat(waiting.now(FIRM)).as("still on").isEqualTo(WaitingReports.Now.SEND);
        assertThat(waiting.notSent(FIRM)).isZero();

        logons.connectionClosed(2L);
        assertThat(waiting.now(FIRM)).as("the second connection's end does not turn the session off")
                .isEqualTo(WaitingReports.Now.SEND);
    }

    @Test
    @DisplayName("a Logon that no replica answers, and whose participant has logged on again while it was "
            + "asked, is refused without turning the later Logon's session off")
    void aRefusedLogonThatLostToALaterOne() {
        Answered first = new Answered();
        Answered second = new Answered();
        logons.onLogon(FIRM, 1, 1L, first);
        // While the replica is asked for the first Logon, its connection ends and the participant logs on again.
        duringFetch = () -> {
            duringFetch = () -> { };
            logons.connectionClosed(1L);
            logons.onLogon(FIRM, 1, 2L, second);
        };

        replicaTail = null;
        Objects.requireNonNull(queued.poll()).run();
        assertThat(first.said).containsExactly("refuse: " + GatewayLogons.NO_REPLICA_TEXT);
        assertThat(isPending()).as("the later Logon's session is still pending").isTrue();

        replicaTail = List.of();
        drain();
        assertThat(second.said).containsExactly("accept");
        logons.connectionClosed(1L);
        assertThat(isPending()).as("the first connection's end changes nothing").isTrue();
        logons.connectionClosed(2L);
        assertThat(isPending()).isFalse();
    }

    // ------------------------------------------------------------ after the Logon

    @Test
    @DisplayName("more reports than are held during the Logon: the session is logged out with the text that "
            + "says so, and its logon entry is not sent")
    void tooManyReportsDuringTheLogonLogTheSessionOut() {
        logons.onLogon(FIRM, 1, 1L, new Answered());
        drain();
        tooMany = true;

        logons.loggedOn(FIRM, 1L, () -> entries++);

        assertThat(rounds).containsExactly("off tooMany");
        assertThat(loggedOut).containsExactly(FIRM + ": " + GatewayLogons.TOO_MANY_TEXT);
        assertThat(entries).isZero();
    }

    @Test
    @DisplayName("a session that did not take a report is logged out with the text that says so")
    void aSessionThatDidNotTakeAReportIsLoggedOut() {
        logons.notTaken(FIRM);
        assertThat(loggedOut).as("no session of the participant is registered").isEmpty();
        logOn(1L);

        logons.notTaken(FIRM);

        assertThat(loggedOut).containsExactly(FIRM + ": " + GatewayLogons.NOT_TAKEN_TEXT);
        assertThat(List.of(GatewayLogons.RESET_TEXT, GatewayLogons.NO_REPLICA_TEXT, GatewayLogons.TOO_MANY_TEXT,
                GatewayLogons.NOT_TAKEN_TEXT)).as("each case has a text of its own").doesNotHaveDuplicates()
                .allMatch(text -> !text.isBlank());
    }

    @Test
    @DisplayName("a session whose waiting reports were not all sent gets no logon entry, and is logged out with "
            + "a text if it is still connected: it must not stay logged on without its reports")
    void aSessionWhoseReportsWereNotAllSentIsLoggedOut() {
        logons.onLogon(FIRM, 1, 1L, new Answered());
        drain();
        waiting.off(FIRM); // as when a report of its tail is not taken

        logons.loggedOn(FIRM, 1L, () -> entries++);

        assertThat(rounds).containsExactly("off");
        assertThat(entries).isZero();
        assertThat(loggedOut).containsExactly(FIRM + ": " + GatewayLogons.NOT_ALL_SENT_TEXT);
    }

    @Test
    @DisplayName("a session that is registered through another connection while its Logon's tail is still to be "
            + "fetched is not turned on without the tail: it is logged out, stays owed, and its next Logon "
            + "fetches the tail")
    void aSessionRegisteredBeforeItsTailIsFetchedIsLoggedOut() {
        replicaTail = List.of(tailReport(0, 95L, fill(), after(60L, 40L, 40L * PX, "CL-1", "")));
        Answered first = new Answered();
        Answered second = new Answered();
        logons.onLogon(FIRM, 1, 1L, first);
        logons.onLogon(FIRM, 1, 2L, second);
        assertThat(second.said).containsExactly("accept");

        // The engine registers the session through the second connection, before the first one's fetch ran.
        logons.loggedOn(FIRM, 2L, () -> entries++);

        assertThat(rounds).containsExactly("off");
        assertThat(entries).as("not on: no logon entry").isZero();
        assertThat(sent).isEmpty();
        assertThat(loggedOut).containsExactly(FIRM + ": " + GatewayLogons.NOT_ALL_SENT_TEXT);
        assertThat(waiting.owed(FIRM)).isTrue();
        drain();
        assertThat(asked).as("the first Logon's fetch is not made any more").isEmpty();
        assertThat(first.said).as("the first Logon, still held, is refused")
                .containsExactly("refuse: " + GatewayLogons.NO_REPLICA_TEXT);

        Answered third = new Answered();
        logons.onLogon(FIRM, 1, 3L, third);
        drain();
        assertThat(third.said).containsExactly("accept");
        logons.loggedOn(FIRM, 1L, () -> entries++);
        assertThat(sent).extracting(WaitingReports.Report::recordNumber).containsExactly(95L);
        assertThat(entries).isEqualTo(1);
    }

    @Test
    @DisplayName("a tail that was fetched for a Logon whose participant has logged on again since is not taken: "
            + "that Logon is refused, and the later Logon gets its own tail")
    void aTailOfAnEarlierLogonIsNotTaken() {
        Answered first = new Answered();
        Answered second = new Answered();
        logons.onLogon(FIRM, 1, 1L, first);
        // While the replica is asked for the first Logon, its connection ends and the participant logs on again.
        duringFetch = () -> {
            duringFetch = () -> { };
            logons.connectionClosed(1L);
            logons.onLogon(FIRM, 1, 2L, second);
        };
        replicaTail = List.of(tailReport(0, 95L, fill(), after(60L, 40L, 40L * PX, "CL-1", "")));

        Objects.requireNonNull(queued.poll()).run();

        assertThat(first.said).as("its tail belongs to no Logon any more").containsExactly(
                "refuse: " + GatewayLogons.NO_REPLICA_TEXT);
        assertThat(second.said).as("still held for its own tail").isEmpty();
        assertThat(waiting.take(FIRM)).as("the first Logon's tail was not kept for the second").isNull();

        replicaTail = List.of(tailReport(0, 95L, fill(), after(60L, 40L, 40L * PX, "CL-1", "")),
                tailReport(0, 99L, fill(), after(20L, 80L, 80L * PX, "CL-1", "")));
        drain();
        assertThat(second.said).containsExactly("accept");
        // The first connection's session is registered late, after its end: it takes nothing of the second's.
        logons.loggedOn(FIRM, 1L, () -> entries++);
        assertThat(sent).isEmpty();
        assertThat(entries).isZero();
        assertThat(rounds).isEmpty();

        logons.loggedOn(FIRM, 2L, () -> entries++);
        assertThat(sent).extracting(WaitingReports.Report::recordNumber).containsExactly(95L, 99L);
        assertThat(entries).isEqualTo(1);
        assertThat(loggedOut).isEmpty();
    }

    @Test
    @DisplayName("a second connection that is registered in place of the one whose Logon is on its way keeps "
            + "its reports when that first connection ends")
    void aSecondConnectionKeepsTheSessionWhenTheFirstEnds() {
        Answered first = new Answered();
        Answered second = new Answered();
        logons.onLogon(FIRM, 1, 1L, first);
        logons.onLogon(FIRM, 1, 2L, second); // the participant's session is on its way: left as it is
        assertThat(second.said).containsExactly("accept");
        drain();
        assertThat(first.said).containsExactly("accept");

        logons.loggedOn(FIRM, 2L, () -> entries++); // the engine gives the session to the second
        assertThat(rounds).containsExactly("on");
        logons.connectionClosed(1L); // and refuses the first

        assertThat(waiting.now(FIRM)).as("the session that is on stays on").isEqualTo(WaitingReports.Now.SEND);
        assertThat(entries).isEqualTo(1);
        assertThat(loggedOut).isEmpty();
    }

    @Test
    @DisplayName("the end of a session that is not the participant's registered one changes nothing: not of a "
            + "Logon that is on its way, and not of the session that is on")
    void theEndOfAnotherSessionChangesNothing() {
        logOn(1L);
        logons.loggedOff(FIRM, 7L); // a session of another connection
        assertThat(waiting.now(FIRM)).isEqualTo(WaitingReports.Now.SEND);

        waiting.off(FIRM); // a report was not taken: the session is off, and the participant logs on again
        Answered next = new Answered();
        logons.onLogon(FIRM, 1, 2L, next);
        logons.loggedOff(FIRM, 1L); // the first session's end is known only now
        assertThat(waiting.now(FIRM)).as("the new Logon is still on its way").isEqualTo(WaitingReports.Now.HOLD);
        drain();
        assertThat(next.said).containsExactly("accept");

        logons.loggedOn(FIRM, 2L, () -> entries++);
        logons.loggedOff(FIRM, 2L);
        assertThat(waiting.now(FIRM)).as("its own end turns it off").isEqualTo(WaitingReports.Now.NOT_SENT);
    }

    @Test
    @DisplayName("a Logon that is still held when its participant's next Logon is taken is refused, and its "
            + "fetch is not made")
    void aHeldLogonIsRefusedWhenTheNextIsTaken() {
        Answered first = new Answered();
        Answered second = new Answered();
        logons.onLogon(FIRM, 1, 1L, first);
        waiting.off(FIRM); // the first Logon's session state is gone (as after its time ran out elsewhere)
        logons.onLogon(FIRM, 1, 2L, second);

        assertThat(first.said).containsExactly("refuse: " + GatewayLogons.NO_REPLICA_TEXT);
        drain();
        assertThat(asked).as("one fetch, the second Logon's").hasSize(1);
        assertThat(second.said).containsExactly("accept");
    }

    @Test
    @DisplayName("a session that is on already when it is registered again gets its logon entry, and no logout")
    void aSessionThatIsOnAlreadyIsRegisteredAgain() {
        logOn(1L);

        logons.loggedOn(FIRM, 1L, () -> entries++);

        assertThat(rounds).containsExactly("on", "on already");
        assertThat(entries).isEqualTo(2);
        assertThat(loggedOut).isEmpty();
        assertThat(waiting.now(FIRM)).isEqualTo(WaitingReports.Now.SEND);
    }

    // ------------------------------------------------------------ a replica's tail

    @Test
    @DisplayName("a place with no record is asked as none, and no replica gives no tail")
    void fetchMapsThePlaces() {
        List<WaitingReports.Report> tail = logons.fetch(FIRM, List.of(new WaitingReports.Place(INCARNATION, 0L),
                new WaitingReports.Place(INCARNATION, 7L)), 123_456L);

        assertThat(tail).isEmpty();
        assertThat(asked).containsExactly(FIRM + " [" + RecordId.NONE + ", " + new RecordId(INCARNATION, 7L) + "]");
        assertThat(deadlines).as("the deadline is the caller's").containsExactly(123_456L);

        replicaTail = null;
        assertThat(logons.fetch(FIRM, List.of(), 0L)).isNull();
    }

    @Test
    @DisplayName("a tail's report is the record's event with the record's identity, and the order right after it")
    void aTailReportIsConverted() {
        MutableMatchingEvent refusal = new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue())
                .orderId(ORDER_ID).execType(ExecType.REJECTED.wireValue()).clOrdId("CXL-9").eventSeqNo(13L)
                .refusal(CommandType.CANCEL_REPLACE.wireValue(), RefusalReason.ORDER_NOT_OPEN.wireValue());

        List<WaitingReports.Report> reports = GatewayLogons.convert(List.of(
                tailReport(1, 77L, fill(), after(60L, 40L, 40L * PX, "CL-2", "CL-1")),
                tailReport(0, 78L, refusal, after(0L, 100L, 100L * PX, "CL-2", ""))), id -> "AAPL");

        assertThat(reports).hasSize(2);
        WaitingReports.Report first = reports.get(0);
        assertThat(first.shard()).isEqualTo(1);
        assertThat(first.recordNumber()).isEqualTo(77L);
        MatchingEvent event = first.event();
        assertThat(event.streamEventId()).isEqualTo((2L << 48) | 77L);
        assertThat(event.logIncarnation()).isEqualTo(INCARNATION);
        assertThat(event.eventType()).isEqualTo(EventType.EXEC_REPORT.wireValue());
        assertThat(event.orderId()).isEqualTo(ORDER_ID);
        assertThat(event.execType()).isEqualTo(ExecType.PARTIAL_FILL.wireValue());
        assertThat(event.fillPrice()).isEqualTo(PX);
        assertThat(event.fillQuantity()).isEqualTo(40L);
        assertThat(event.leavesQuantity()).isEqualTo(60L);
        assertThat(event.cumulativeQuantity()).isEqualTo(40L);
        assertThat(event.eventSeqNo()).isEqualTo(12L);
        assertThat(event.receiptTimestampNs()).isEqualTo(1_111L);
        assertThat(event.executionTimestampNs()).isEqualTo(2_222L);
        assertThat(event.clOrdId()).isEqualTo("CL-2");
        assertThat(event.fillId()).isEqualTo(555L);
        assertThat(event.isRequestRefusal()).isFalse();
        MutableOrderContext order = first.after();
        assertThat(order).isNotNull();
        assertThat(order.orderId()).isEqualTo(ORDER_ID);
        assertThat(order.symbol()).isEqualTo("AAPL");
        assertThat(order.leavesQty()).isEqualTo(60L);
        assertThat(order.cumQty()).isEqualTo(40L);
        assertThat(order.averagePrice()).isEqualTo(PX);
        assertThat(order.clOrdId()).isEqualTo("CL-2");
        assertThat(order.prevClOrdId()).isEqualTo("CL-1");
        assertThat(order.senderCompID()).isEqualTo(FIRM);

        MatchingEvent refused = reports.get(1).event();
        assertThat(refused.streamEventId()).isEqualTo((1L << 48) | 78L);
        assertThat(refused.isRequestRefusal()).isTrue();
        assertThat(refused.refusedCommandType()).isEqualTo(CommandType.CANCEL_REPLACE.wireValue());
        assertThat(refused.refusalReason()).isEqualTo(RefusalReason.ORDER_NOT_OPEN.wireValue());
        assertThat(refused.clOrdId()).isEqualTo("CXL-9");
        MutableOrderContext closed = reports.get(1).after();
        assertThat(closed).isNotNull();
        assertThat(closed.prevClOrdId()).isNull();
        assertThat(closed.cumQty()).isEqualTo(100L);
    }

    @Test
    @DisplayName("a record with no event, or one that is too long, gives no report; a block that cannot be "
            + "read, or of an instrument that is not known, gives a report with no order")
    void whatCannotBeConverted() {
        ReadBackState.After good = after(60L, 40L, 40L * PX, "CL-1", "");
        ReadBackState.After unreadable = mock(ReadBackState.After.class);
        when(unreadable.block()).thenReturn(new byte[] {1, 2, 3});
        ReadBackState.Report headerOnly = report(new byte[ClusterProtocol.OUT_BODY_OFFSET], 70L, good);
        ReadBackState.Report tooLong = report(new byte[ClusterProtocol.MAX_RECORD_LENGTH + 1], 71L, good);

        List<WaitingReports.Report> reports = GatewayLogons.convert(List.of(new TailReport(0, headerOnly),
                new TailReport(0, tooLong), tailReport(0, 72L, fill(), unreadable),
                tailReport(0, 73L, fill(), good), tailReport(0, 74L, fill(), good)), id -> null);

        assertThat(reports).extracting(WaitingReports.Report::recordNumber).containsExactly(72L, 73L, 74L);
        assertThat(reports).extracting(WaitingReports.Report::after).containsOnlyNulls();
    }

    // ------------------------------------------------------------ helpers

    /// The session's first Logon, through to on.
    private void logOn(final long connection) {
        Answered answer = new Answered();
        logons.onLogon(FIRM, 1, connection, answer);
        drain();
        assertThat(answer.said).containsExactly("accept");
        logons.loggedOn(FIRM, connection, () -> entries++);
        assertThat(waiting.now(FIRM)).isEqualTo(WaitingReports.Now.SEND);
    }

    private void drain() {
        Runnable next;
        while ((next = queued.poll()) != null) {
            next.run();
        }
    }

    /// Whether the session is pending: only then is a tail of its latest Logon taken.
    private boolean isPending() {
        return waiting.fetched(FIRM, waiting.attempt(FIRM), List.of());
    }

    private static MutableMatchingEvent fill() {
        return new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue()).orderId(ORDER_ID)
                .execType(ExecType.PARTIAL_FILL.wireValue()).fillPrice(PX).fillQuantity(40L).leavesQuantity(60L)
                .cumulativeQuantity(40L).eventSeqNo(12L).receiptTimestampNs(1_111L).executionTimestampNs(2_222L)
                .clOrdId("CL-2").fillId(555L);
    }

    private static TailReport tailReport(final int shard, final long recordNumber, final MatchingEvent event,
            final ReadBackState.After after) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(ClusterProtocol.MAX_RECORD_LENGTH);
        int length = new SbeCodec().encodeEvent(event, buffer, 0);
        byte[] record = new byte[ClusterProtocol.OUT_BODY_OFFSET + length];
        buffer.get(0, record, ClusterProtocol.OUT_BODY_OFFSET, length);
        return new TailReport(shard, report(record, recordNumber, after));
    }

    private static ReadBackState.Report report(final byte[] record, final long recordNumber,
            final ReadBackState.After after) {
        ReadBackState.Report report = mock(ReadBackState.Report.class);
        when(report.record()).thenReturn(record);
        when(report.recordNumber()).thenReturn(recordNumber);
        when(report.incarnation()).thenReturn(INCARNATION);
        when(report.after()).thenReturn(after);
        return report;
    }

    private static ReadBackState.After after(final long open, final long done, final long fillValue,
            final String clOrdId, final String previous) {
        ClientBlock block = new ClientBlock();
        assertThat(block.encode(ClientBlock.TYPE_ORDER, new OrderContext(ORDER_ID, "CL-1", 1, 3, 1, 2, 0, PX, 100L,
                0L, 0L, 1, 7, 0L, 5L, null, 0L, (byte) 0, 0, 0L, 0), "ACC-1", FIRM, null)).isTrue();
        byte[] bytes = new byte[block.length()];
        System.arraycopy(block.bytes(), 0, bytes, 0, bytes.length);
        ReadBackState.After after = mock(ReadBackState.After.class);
        when(after.block()).thenReturn(bytes);
        when(after.openQuantity()).thenReturn(open);
        when(after.doneQuantity()).thenReturn(done);
        when(after.fillValue()).thenReturn(fillValue);
        when(after.clOrdId()).thenReturn(clOrdId);
        when(after.previousClOrdId()).thenReturn(previous);
        return after;
    }

    /// What a Logon was answered with.
    private static final class Answered implements GatewayLogons.Answer {
        private final List<String> said = new ArrayList<>();

        @Override
        public void accept() {
            said.add("accept");
        }

        @Override
        public void refuse(final String text) {
            said.add("refuse: " + text);
        }
    }
}
