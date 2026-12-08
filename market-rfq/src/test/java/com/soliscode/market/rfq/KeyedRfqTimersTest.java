/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 066 (T-0614, section 2): the cluster's timers, keyed by what they are for, each arming a fresh correlation
/// id, a re-arming cancelling the previous one, an RFQ's end cancelling its keys, a stale id passed over.
@Tag("unit")
class KeyedRfqTimersTest {

    /// The port's calls, in order: "s<id>@<deadline>" and "c<id>".
    private final List<String> calls = new ArrayList<>();
    private final KeyedRfqTimers timers = new KeyedRfqTimers(new KeyedRfqTimers.TimerPort() {
        @Override public void schedule(final long correlationId, final long deadlineMs) {
            calls.add("s" + correlationId + "@" + deadlineMs);
        }
        @Override public void cancel(final long correlationId) {
            calls.add("c" + correlationId);
        }
    });

    @Test
    @DisplayName("revisions of one dealer's quote hold one live id each revision cancelling the previous")
    void revisionsOfOneDealersQuoteHoldOneLiveId() {
        timers.scheduleQuoteExpiry(1L, 10L, 7, 1_000L);
        timers.scheduleQuoteExpiry(1L, 11L, 7, 2_000L);
        timers.scheduleQuoteExpiry(1L, 12L, 7, 3_000L);

        assertThat(calls).containsExactly("s1@1000", "c1", "s2@2000", "c2", "s3@3000");
        assertThat(timers.size()).isOne();
        RfqCommand fired = timers.timerFired(3L);
        assertThat(fired).isNotNull();
        assertThat(fired.commandType()).isEqualTo(5);
        assertThat(fired.rfqId()).isEqualTo(1L);
        assertThat(fired.quoteId()).as("the latest revision").isEqualTo(12L);
        assertThat(fired.timerType()).isEqualTo(RfqTimers.QUOTE_EXPIRY);
        assertThat(fired.expireTimeMs()).isEqualTo(3_000L);
        assertThat(timers.size()).as("the key is removed").isZero();
    }

    @Test
    @DisplayName("an earlier arming's id fired after a re-arm is passed over and the new arming fires")
    void anEarlierArmingsIdFiredAfterAReArmIsPassedOver() {
        timers.scheduleRiskTimeout(1L, 1_000L, 77L);
        timers.scheduleSelectionTimeout(1L, 1_500L, 1L);
        timers.scheduleRiskTimeout(1L, 2_000L, 78L);
        timers.scheduleSelectionTimeout(1L, 2_500L, 2L);

        assertThat(timers.timerFired(1L)).as("the first risk arming").isNull();
        assertThat(timers.timerFired(2L)).as("the first selection arming").isNull();
        RfqCommand risk = timers.timerFired(3L);
        assertThat(risk).isNotNull();
        assertThat(risk.quoteId()).isEqualTo(78L);
        assertThat(risk.expireTimeMs()).isEqualTo(2_000L);
        RfqCommand selection = timers.timerFired(4L);
        assertThat(selection).isNotNull();
        assertThat(selection.quoteId()).isEqualTo(2L);
        assertThat(selection.timerType()).isEqualTo(RfqTimers.SELECTION);
    }

    @Test
    @DisplayName("an ended RFQ's keys are cancelled and removed and its ids are then passed over")
    void anEndedRfqsKeysAreCancelledAndRemoved() {
        timers.scheduleWindowExpiry(1L, 1_000L);
        timers.scheduleQuoteExpiry(1L, 10L, 7, 1_000L);
        timers.scheduleQuoteExpiry(1L, 11L, 8, 1_000L);
        timers.scheduleNegotiationTimeout(1L, 1_000L, 10L);
        timers.scheduleWindowExpiry(2L, 5_000L);
        calls.clear();

        timers.rfqEnded(1L);

        assertThat(calls).containsExactlyInAnyOrder("c1", "c2", "c3", "c4");
        assertThat(timers.size()).as("RFQ 2's window").isOne();
        assertThat(timers.timerFired(2L)).isNull();
        assertThat(timers.timerFired(5L)).isNotNull();
    }

    @Test
    @DisplayName("a correlation id never armed is passed over")
    void aStaleCorrelationIdIsPassedOver() {
        timers.scheduleWindowExpiry(1L, 1_000L);

        assertThat(timers.timerFired(99L)).isNull();
        assertThat(timers.timerFired(1L)).isNotNull();
        assertThat(timers.timerFired(1L)).as("fired once").isNull();
    }

    @Test
    @DisplayName("the counter and the keys round-trip through the snapshot without calling the port")
    void theCounterAndTheKeysRoundTripWithoutCallingThePort() {
        timers.scheduleWindowExpiry(1L, 1_000L);
        timers.scheduleQuoteExpiry(1L, 10L, 7, 2_000L);
        timers.scheduleRiskTimeout(2L, 3_000L, 5L);
        SnapshotOut out = new SnapshotOut();
        timers.write(out);
        List<String> restoredCalls = new ArrayList<>();
        KeyedRfqTimers restored = new KeyedRfqTimers(new KeyedRfqTimers.TimerPort() {
            @Override public void schedule(final long correlationId, final long deadlineMs) {
                restoredCalls.add("s" + correlationId);
            }
            @Override public void cancel(final long correlationId) {
                restoredCalls.add("c" + correlationId);
            }
        });

        restored.read(new SnapshotIn(out.toBytes()));

        assertThat(restoredCalls).isEmpty();
        assertThat(restored.toString()).isEqualTo(timers.toString());
        assertThat(restored.lastCorrelationId()).isEqualTo(3L);
        RfqCommand fired = restored.timerFired(2L);
        assertThat(fired).isNotNull();
        assertThat(fired.quoteId()).isEqualTo(10L);
        restored.scheduleWindowExpiry(3L, 4_000L);
        assertThat(restoredCalls).as("the counter goes on").containsExactly("s4");
    }

    @Test
    @DisplayName("T-0614: rearming every key takes a fresh id for each, cancels the previous, and keeps its payload")
    void rearmingEveryKeyTakesFreshIds() {
        List<String> seen = new ArrayList<>();
        KeyedRfqTimers keyed = new KeyedRfqTimers(new KeyedRfqTimers.TimerPort() {
            @Override
            public void schedule(final long correlationId, final long deadlineMs) {
                seen.add("schedule " + correlationId + " " + deadlineMs);
            }

            @Override
            public void cancel(final long correlationId) {
                seen.add("cancel " + correlationId);
            }
        });
        keyed.scheduleWindowExpiry(7L, 1_000L);
        keyed.scheduleRiskTimeout(7L, 2_000L, 9L);
        seen.clear();

        keyed.rearmAll();

        assertThat(seen).containsExactly("cancel 1", "schedule 3 1000", "cancel 2", "schedule 4 2000");
        assertThat(keyed.timerFired(1L)).as("the earlier id").isNull();
        assertThat(keyed.timerFired(4L)).isNotNull();
    }
}
