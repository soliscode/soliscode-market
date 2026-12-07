/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.cluster.ClientBlockReader;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

import static com.soliscode.market.aggregation.RecordFeed.CANCEL;
import static com.soliscode.market.aggregation.RecordFeed.REPLACE;
import static com.soliscode.market.aggregation.RecordFeed.block;
import static com.soliscode.market.aggregation.RecordFeed.bytes;
import static com.soliscode.market.aggregation.RecordFeed.command;
import static com.soliscode.market.aggregation.RecordFeed.exec;
import static com.soliscode.market.aggregation.RecordFeed.refusal;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0543 (ADR 056, section 3, "The report tail"): what a session's tail holds, and when a report
/// leaves it. The hold here is 100, in the log's time; the gateway is producer 5 in epoch 2.
@Tag("unit")
class ReportTailTest {

    private static final long HOLD = 100;
    private static final int GATEWAY = 5;
    private static final int EPOCH = 2;

    private final RecordFeed feed = new RecordFeed(new OrderRecords(2, 1_000, HOLD));

    /// A session's tail in a shard, in its settled form.
    private static List<ReadBackState.Report> tail(final RecordFeed of, final int shard, final String sender) {
        of.readBack().settle();
        ReadBackState.Session session = of.readBack().session(shard, sender);
        return session == null ? List.of() : session.tail();
    }

    private List<ReadBackState.Report> tail(final int shard, final String sender) {
        return tail(feed, shard, sender);
    }

    /// The times of the reports of S1's tail in shard 0.
    private static List<Long> times(final RecordFeed of) {
        return tail(of, 0, "S1").stream().map(ReadBackState.Report::time).toList();
    }

    /// A new order of S1 from the gateway, with its acknowledgement: one report at that time.
    private Place order(final RecordFeed to, final int shard, final long time, final long orderId,
            final String sender) {
        return to.order(shard, GATEWAY, EPOCH, time, block(ClientBlock.TYPE_ORDER, orderId, sender, "C" + orderId,
                100));
    }

    /// A fill of an order that another gateway's entry made: a report at that time.
    private static Place fill(final RecordFeed to, final int shard, final long time, final long orderId,
            final long leaves) {
        return to.event(shard, command(6, 1, time, CANCEL, null), exec(orderId, ExecType.PARTIAL_FILL, 10, 1_000,
                leaves, ""));
    }

    @Test
    @DisplayName("a report of a session's order is in the session's tail of that shard, with the record's bytes "
            + "and the order right after it: quantities, value, both ClOrdIDs and the block in force")
    void aReportIsInTheTailWithTheOrderRightAfterIt() {
        ClientBlock.Order first = block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100);
        Place acknowledged = feed.order(0, GATEWAY, EPOCH, 10, first);
        byte[] acknowledgement = feed.lastRecord();
        feed.incarnation(0, 0x7272L);
        Place filled = feed.event(0, command(6, 1, 20, CANCEL, null), exec(40, ExecType.PARTIAL_FILL, 30, 1_000, 70,
                ""));
        ClientBlock.Order replace = block(ClientBlock.TYPE_REPLACE, 40, "S1", "A2", 60);
        Place replaced = feed.event(0, command(GATEWAY, EPOCH, 30, REPLACE, replace),
                exec(40, ExecType.REPLACE, 0, 0, 30, "A2"));
        byte[] replacement = feed.lastRecord();
        feed.order(0, GATEWAY, EPOCH, 40, block(ClientBlock.TYPE_ORDER, 41, "S2", "A", 100));
        feed.order(1, GATEWAY, EPOCH, 50, block(ClientBlock.TYPE_ORDER, 42, "S1", "Z", 100));

        List<ReadBackState.Report> tail = tail(0, "S1");
        assertThat(tail).extracting(ReadBackState.Report::recordNumber).containsExactly(acknowledged.recordNumber(),
                filled.recordNumber(), replaced.recordNumber());
        assertThat(tail).extracting(ReadBackState.Report::time).containsExactly(10L, 20L, 30L);
        assertThat(tail).extracting(ReadBackState.Report::incarnation).containsExactly(RecordFeed.FIRST, 0x7272L,
                0x7272L);
        assertThat(tail.get(0).record()).isEqualTo(acknowledgement);
        assertThat(tail.get(2).record()).isEqualTo(replacement);
        ReadBackState.After afterNew = tail.get(0).after();
        assertThat(afterNew.openQuantity()).isEqualTo(100);
        assertThat(afterNew.doneQuantity()).isZero();
        assertThat(afterNew.fillValue()).isZero();
        assertThat(afterNew.clOrdId()).isEqualTo("A");
        assertThat(afterNew.previousClOrdId()).isEmpty();
        assertThat(afterNew.block()).isEqualTo(bytes(first));
        ReadBackState.After afterFill = tail.get(1).after();
        assertThat(afterFill.openQuantity()).isEqualTo(70);
        assertThat(afterFill.doneQuantity()).isEqualTo(30);
        assertThat(afterFill.fillValue()).isEqualTo(30_000);
        assertThat(afterFill.clOrdId()).as("the fill is before the replace").isEqualTo("A");
        assertThat(afterFill.block()).isEqualTo(bytes(first));
        ReadBackState.After afterReplace = tail.get(2).after();
        assertThat(afterReplace.openQuantity()).isEqualTo(30);
        assertThat(afterReplace.doneQuantity()).isEqualTo(30);
        assertThat(afterReplace.fillValue()).isEqualTo(30_000);
        assertThat(afterReplace.clOrdId()).isEqualTo("A2");
        assertThat(afterReplace.previousClOrdId()).isEqualTo("A");
        assertThat(afterReplace.block()).isEqualTo(bytes(replace));
        assertThat(tail(0, "S2")).as("another session's reports are its own").hasSize(1);
        assertThat(tail(1, "S1")).as("another shard's reports are that shard's").hasSize(1);
    }

    @Test
    @DisplayName("the engine's refusal of a client's cancel is in the tail with the order's ClOrdID at that time; "
            + "a refusal whose record has no ClOrdID is not, and a report for an order with no record is passed by")
    void refusalsInTheTail() {
        feed.order(0, GATEWAY, EPOCH, 10, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        Place refused = feed.event(0, command(GATEWAY, EPOCH, 20, CANCEL, null), refusal(40, CANCEL, "X1"));
        byte[] refusal = feed.lastRecord();
        feed.event(0, command(9, 1, 21, CANCEL, null), refusal(40, CANCEL, "")); // the venue's own cancel
        feed.event(0, command(GATEWAY, EPOCH, 22, REPLACE, block(ClientBlock.TYPE_REPLACE, 40, "S1", "A2", 60)),
                exec(40, ExecType.REPLACE, 0, 0, 60, "A2"));
        Place later = feed.event(0, command(GATEWAY, EPOCH, 23, CANCEL, null), refusal(40, CANCEL, "X2"));
        feed.event(0, command(GATEWAY, EPOCH, 24, CANCEL, null), refusal(77, CANCEL, "X3")); // no record of 77
        feed.event(0, command(6, 1, 25, CANCEL, null), exec(78, ExecType.PARTIAL_FILL, 10, 1_000, 5, ""));

        List<ReadBackState.Report> tail = tail(0, "S1");
        assertThat(tail).extracting(ReadBackState.Report::time).containsExactly(10L, 20L, 22L, 23L);
        assertThat(tail.get(1).recordNumber()).isEqualTo(refused.recordNumber());
        assertThat(tail.get(1).record()).isEqualTo(refusal);
        assertThat(tail.get(1).after().clOrdId()).isEqualTo("A");
        assertThat(tail.get(1).after().openQuantity()).as("a refusal changes nothing").isEqualTo(100);
        assertThat(tail.get(3).recordNumber()).isEqualTo(later.recordNumber());
        assertThat(tail.get(3).after().clOrdId()).as("after the replace, the reply's OrigClOrdID").isEqualTo("A2");
        assertThat(tail.get(3).after().previousClOrdId()).isEqualTo("A");
        assertThat(feed.records().reportsPassedBy(0)).isEqualTo(2);
        assertThat(feed.readBack().sessions()).as("a report with no record names no session").hasSize(1);
    }

    @Test
    @DisplayName("with the session logged on, a report leaves once an entry of its gateway in that shard is more "
            + "than the hold past it, and stays exactly at the hold")
    void aReportLeavesAfterTheHold() {
        feed.logon(0, GATEWAY, EPOCH, 1_000, 1, "S1");
        order(feed, 0, 1_010, 40, "S1");
        order(feed, 0, 1_050, 41, "S1");

        feed.alive(0, GATEWAY, EPOCH, 1_010 + HOLD);
        assertThat(times(feed)).as("exactly at the hold").containsExactly(1_010L, 1_050L);

        feed.alive(0, GATEWAY, EPOCH, 1_010 + HOLD + 1);
        assertThat(times(feed)).containsExactly(1_050L);

        feed.alive(0, GATEWAY, EPOCH, 1_050 + HOLD + 1);
        assertThat(times(feed)).isEmpty();
        assertThat(feed.readBack().session(0, "S1").loggedOn()).isTrue();
    }

    @Test
    @DisplayName("the hold is counted from the later of the report and the session's logon")
    void theHoldCountsFromTheLogonForAnEarlierReport() {
        order(feed, 0, 900, 40, "S1");
        feed.logon(0, GATEWAY, EPOCH, 1_000, 1, "S1");

        feed.alive(0, GATEWAY, EPOCH, 1_000 + HOLD);
        assertThat(times(feed)).as("more than the hold past the report, and at the hold past the logon")
                .containsExactly(900L);

        feed.alive(0, GATEWAY, EPOCH, 1_000 + HOLD + 1);
        assertThat(times(feed)).isEmpty();
    }

    @Test
    @DisplayName("an entry of another producer, or of the gateway in another shard, moves nothing out, though it "
            + "adds a report to the tail")
    void onlyTheGatewaysEntriesInThatShardCount() {
        feed.logon(0, GATEWAY, EPOCH, 1_000, 1, "S1");
        order(feed, 0, 1_010, 40, "S1");

        feed.alive(0, 6, 1, 9_000);
        feed.alive(1, GATEWAY, EPOCH, 9_000);
        fill(feed, 0, 9_500, 40, 90);

        assertThat(times(feed)).containsExactly(1_010L, 9_500L);
        assertThat(feed.readBack().producerOf(0, GATEWAY).lastEntryTime()).isEqualTo(1_010);
    }

    @Test
    @DisplayName("after a gateway's last entry nothing leaves its sessions' tails, however much later the "
            + "successor's fence is: the fence's own entry moves nothing out, and logs the session off with its "
            + "tail intact")
    void afterTheGatewaysLastEntryNothingLeaves() {
        feed.logon(0, GATEWAY, EPOCH, 1_000, 1, "S1");
        order(feed, 0, 1_010, 40, "S1");
        order(feed, 0, 1_050, 41, "S1"); // the gateway's last entry

        Place fence = feed.fence(0, GATEWAY, EPOCH + 1, 90_000);

        ReadBackState.Session session = feed.readBack().session(0, "S1");
        assertThat(session.loggedOn()).isFalse();
        assertThat(session.sinceRecord()).isEqualTo(fence.recordNumber());
        assertThat(times(feed)).containsExactly(1_010L, 1_050L);

        // The successor's entries move nothing out of a logged-off session's tail either.
        feed.alive(0, GATEWAY, EPOCH + 1, 95_000);
        fill(feed, 0, 96_000, 40, 90);
        assertThat(times(feed)).containsExactly(1_010L, 1_050L, 96_000L);
    }

    @Test
    @DisplayName("a fence's entry is not an entry of the gateway: the producer's last entry time is still the old "
            + "gateway's, and when the log's time goes back after the fence, a session that the successor logs on "
            + "at an earlier time keeps its reports until a gateway's entry is more than the hold past them")
    void theLogsTimeGoesBackAfterAFence() {
        feed.logon(0, GATEWAY, EPOCH, 1_000, 1, "S1");
        order(feed, 0, 1_010, 40, "S1"); // the old gateway's last entry

        feed.fence(0, GATEWAY, EPOCH + 1, 90_000);

        assertThat(feed.readBack().producerOf(0, GATEWAY).lastEntryTime())
                .as("the new epoch has no entry yet: neither the fence's nor the old gateway's counts").isZero();
        assertThat(feed.readBack().shardTime(0)).as("the shard's time has the fence").isEqualTo(90_000);

        // The log's time is earlier than the fence's from here on.
        feed.logon(0, GATEWAY, EPOCH + 1, 2_000, 1, "S1");
        order(feed, 0, 2_010, 41, "S1");
        assertThat(times(feed)).as("no entry of the gateway is past the hold").containsExactly(1_010L, 2_010L);
        assertThat(feed.readBack().producerOf(0, GATEWAY).lastEntryTime()).isEqualTo(2_010);

        feed.alive(0, GATEWAY, EPOCH + 1, 2_000 + HOLD);
        assertThat(times(feed)).as("at the hold past the logon").containsExactly(1_010L, 2_010L);
        feed.alive(0, GATEWAY, EPOCH + 1, 2_000 + HOLD + 1);
        assertThat(times(feed)).containsExactly(2_010L);
        feed.alive(0, GATEWAY, EPOCH + 1, 2_010 + HOLD + 1);
        assertThat(times(feed)).isEmpty();
    }

    @Test
    @DisplayName("the old gateway's entries do not count against a session of its successor: with the log's time "
            + "back before the old gateway's last entry, a session that logs on keeps its reports")
    void theOldGatewaysEntriesDoNotCountAfterItsFence() {
        feed.logon(0, GATEWAY, EPOCH, 1_000, 1, "S1");
        order(feed, 0, 1_010, 40, "S1");
        feed.logoff(0, GATEWAY, EPOCH, 1_100, 1, "S1");
        fill(feed, 0, 1_200, 40, 90); // kept: the session is logged off
        feed.alive(0, GATEWAY, EPOCH, 1_200 + 50 * HOLD); // the old gateway's last entry, far on
        assertThat(times(feed)).containsExactly(1_010L, 1_200L);

        feed.fence(0, GATEWAY, EPOCH + 1, 2_000 + 50 * HOLD);

        // The log's time is back before the old gateway's last entry.
        feed.logon(0, GATEWAY, EPOCH + 1, 2_000, 1, "S1");
        order(feed, 0, 2_010, 41, "S1");
        assertThat(times(feed)).as("the old gateway's last entry, far past the hold, moves nothing out")
                .containsExactly(1_010L, 1_200L, 2_010L);
    }

    @Test
    @DisplayName("a logged-off session's tail keeps every report since the hold before its logoff, whatever its "
            + "gateway sends afterwards; a logon again restarts the hold from the logon")
    void aLoggedOffSessionsTailKeepsEveryReport() {
        feed.logon(0, GATEWAY, EPOCH, 1_000, 1, "S1");
        order(feed, 0, 1_001, 40, "S1");
        order(feed, 0, 1_150, 41, "S1"); // more than the hold past the first report, which leaves
        feed.logoff(0, GATEWAY, EPOCH, 1_200, 1, "S1");
        fill(feed, 0, 1_300, 40, 90);
        feed.alive(0, GATEWAY, EPOCH, 5_000);
        fill(feed, 0, 6_000, 40, 80);
        feed.alive(0, GATEWAY, EPOCH, 9_000);

        assertThat(times(feed)).containsExactly(1_150L, 1_300L, 6_000L);

        feed.logon(0, GATEWAY, EPOCH, 10_000, 2, "S1");
        feed.alive(0, GATEWAY, EPOCH, 10_000 + HOLD);
        assertThat(times(feed)).as("at the hold past the logon again").containsExactly(1_150L, 1_300L, 6_000L);

        feed.alive(0, GATEWAY, EPOCH, 10_000 + HOLD + 1);
        assertThat(times(feed)).isEmpty();
    }

    @Test
    @DisplayName("a shard's day end clears the logged-off sessions' tails of that shard, and leaves the logged-on "
            + "sessions' and the other shards'")
    void aDayEndCutsTheLoggedOffTails() {
        feed.logon(0, GATEWAY, EPOCH, 1_000, 1, "S1");
        order(feed, 0, 1_010, 40, "S1");
        order(feed, 0, 1_020, 41, "S2"); // S2 never logged on in shard 0
        feed.logon(0, GATEWAY, EPOCH, 1_021, 3, "S3");
        order(feed, 0, 1_022, 43, "S3");
        feed.logoff(0, GATEWAY, EPOCH, 1_023, 3, "S3");
        order(feed, 1, 1_030, 42, "S2");
        ClientBlockReader.Entry admin = command(9, 1, 1_040, 0, null);

        Place cut = feed.event(0, admin, RecordFeed.dayEnd(DayClose.CLOSED));

        assertThat(tail(0, "S1")).as("logged on").hasSize(1);
        assertThat(tail(0, "S2")).as("logged off, in the shard of the day end").isEmpty();
        assertThat(tail(0, "S3")).isEmpty();
        assertThat(tail(1, "S2")).as("another shard's").hasSize(1);
        assertThat(feed.readBack().session(0, "S3").sinceTime()).as("the session's state stays").isEqualTo(1_023);
        assertThat(feed.records().size()).as("a day end ends no record here").isEqualTo(4);
        assertThat(feed.records().place(0)).isEqualTo(cut);

        fill(feed, 0, 1_050, 41, 90);
        assertThat(tail(0, "S2")).as("reports after the cut are kept").hasSize(1);
    }

    /// One script for three states: a session's reports and its gateway's entries, with the tail
    /// touched between them or not, and with a late report (a fill that another gateway's entry
    /// made) or without it.
    private RecordFeed lazily(final boolean touched, final boolean late) {
        RecordFeed state = new RecordFeed(new OrderRecords(2, 1_000, HOLD));
        state.logon(0, GATEWAY, EPOCH, 1_000, 1, "S1");
        order(state, 0, 1_010, 40, "S1");
        order(state, 0, 1_050, 41, "S1");
        touch(state, touched);
        state.alive(0, GATEWAY, EPOCH, 1_120); // the first report is past the hold, the second is not
        touch(state, touched);
        if (late) {
            fill(state, 0, 1_125, 40, 90);
        }
        state.alive(0, GATEWAY, EPOCH, 1_160);
        touch(state, touched);
        order(state, 1, 1_170, 50, "S1");
        state.alive(0, GATEWAY, EPOCH, 1_200);
        return state;
    }

    private static void touch(final RecordFeed state, final boolean touched) {
        if (touched) {
            assertThat(tail(state, 0, "S1")).isNotNull();
        }
    }

    @Test
    @DisplayName("the rule is applied when a tail is touched, and gives the tails of applying it at every entry: "
            + "the settled tails are the same whether or not the session was touched in between")
    void theSettledTailsDoNotDependOnWhenTheyWereTouched() {
        RecordFeed untouched = lazily(false, false);
        RecordFeed touched = lazily(true, false);
        RecordFeed withALateReport = lazily(false, true);
        RecordFeed touchedWithALateReport = lazily(true, true);

        assertThat(untouched.readBack().session(0, "S1").tail()).as("not settled yet: nothing touched the tail")
                .hasSize(2);
        assertThat(times(untouched)).isEmpty();
        assertThat(times(touched)).isEmpty();
        assertThat(times(withALateReport)).as("only the late report is left: it trimmed what an entry would have")
                .containsExactly(1_125L);
        assertThat(times(touchedWithALateReport)).containsExactly(1_125L);
        assertThat(tail(untouched, 1, "S1")).hasSize(1);
    }
}
