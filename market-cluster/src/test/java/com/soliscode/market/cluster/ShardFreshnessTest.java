/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0584 (ADR 058, section 5) — a gateway's evidence that a shard was past a published place: by
/// record arrival and by its own acknowledged entries, each kept in millisecond slots, with what
/// leaves the window making the copy stale. Time is given explicitly, in nanoseconds.
@Tag("unit")
class ShardFreshnessTest {

    private static final long MILLI = 1_000_000L;

    private final ShardFreshness evidence = new ShardFreshness();

    private static long ms(final long milli) {
        return milli * MILLI;
    }

    @Test
    @DisplayName("with no record read and nothing sent there is no evidence: an idle shard is fresh")
    void noEvidence() {
        assertThat(evidence.evidenceAfter(0L, ms(10_000))).isEqualTo(ShardFreshness.NONE);
        assertThat(evidence.evidenceAfter(1_000L, ms(10_000))).isEqualTo(ShardFreshness.NONE);
    }

    @Test
    @DisplayName("arrival: the evidence is the start of the first slot whose highest record is after the place")
    void arrivalEvidenceIsTheFirstSlotPastThePlace() {
        evidence.arrived(5L, ms(10_100));
        evidence.arrived(8L, ms(10_100) + 500_000L);
        evidence.arrived(12L, ms(10_101) + 250_000L);
        evidence.arrived(20L, ms(10_103));

        long now = ms(10_110);
        assertThat(evidence.evidenceAfter(4L, now)).isEqualTo(ms(10_100));
        assertThat(evidence.evidenceAfter(7L, now)).as("the slot's highest record, 8, is after 7")
                .isEqualTo(ms(10_100));
        assertThat(evidence.evidenceAfter(8L, now)).as("the slot's start, not the arrival's time")
                .isEqualTo(ms(10_101));
        assertThat(evidence.evidenceAfter(12L, now)).isEqualTo(ms(10_103));
        assertThat(evidence.evidenceAfter(20L, now)).as("nothing after the place has arrived")
                .isEqualTo(ShardFreshness.NONE);
        assertThat(evidence.evidenceAfter(99L, now)).isEqualTo(ShardFreshness.NONE);
    }

    @Test
    @DisplayName("arrival: a place before the highest record of a slot that left the window is stale")
    void aPlaceBeforeADepartedArrivalSlotIsStale() {
        evidence.arrived(5L, ms(10_000));
        evidence.arrived(9L, ms(10_000 + ShardFreshness.SLOTS)); // the same slot, one window later

        long now = ms(10_000 + ShardFreshness.SLOTS + 1);
        assertThat(evidence.evidenceAfter(4L, now)).isEqualTo(ShardFreshness.STALE);
        assertThat(evidence.evidenceAfter(0L, now)).isEqualTo(ShardFreshness.STALE);
        assertThat(evidence.evidenceAfter(5L, now)).as("at the departed record, the slot in the window counts")
                .isEqualTo(ms(10_000 + ShardFreshness.SLOTS));
        assertThat(evidence.evidenceAfter(9L, now)).isEqualTo(ShardFreshness.NONE);
    }

    @Test
    @DisplayName("own entries: a request not yet acknowledged ages the copy from its slot, whatever the place")
    void anUnacknowledgedRequestIsEvidence() {
        evidence.sent(1L, ms(20_000) + 700_000L);

        assertThat(evidence.evidenceAfter(100L, ms(20_010))).isEqualTo(ms(20_000));
        assertThat(evidence.evidenceAfter(Long.MAX_VALUE / 2, ms(20_010))).isEqualTo(ms(20_000));
    }

    @Test
    @DisplayName("own entries: an ack naming a record at or before the place clears the evidence; after it keeps it")
    void anAcknowledgementClearsOrKeepsTheEvidenceByItsRecord() {
        evidence.sent(1L, ms(20_000));
        evidence.sent(2L, ms(20_001));
        evidence.acknowledged(2L, 50L);

        long now = ms(20_010);
        assertThat(evidence.evidenceAfter(50L, now)).isEqualTo(ShardFreshness.NONE);
        assertThat(evidence.evidenceAfter(70L, now)).isEqualTo(ShardFreshness.NONE);
        assertThat(evidence.evidenceAfter(49L, now)).as("the shard had gone past the place when it answered")
                .isEqualTo(ms(20_000));
    }

    @Test
    @DisplayName("own entries: a partial ack covers the slots it reaches; the later slot is evidence until its own ack")
    void aPartialAcknowledgementCoversOnlyItsSlots() {
        evidence.sent(1L, ms(20_000));
        evidence.sent(2L, ms(20_003));
        evidence.acknowledged(1L, 10L);

        long now = ms(20_010);
        assertThat(evidence.evidenceAfter(10L, now)).as("request 2 is not answered").isEqualTo(ms(20_003));

        evidence.acknowledged(2L, 30L);
        assertThat(evidence.evidenceAfter(10L, now)).as("request 2 answered past the place").isEqualTo(ms(20_003));
        assertThat(evidence.evidenceAfter(9L, now)).isEqualTo(ms(20_000));
        assertThat(evidence.evidenceAfter(30L, now)).isEqualTo(ShardFreshness.NONE);
    }

    @Test
    @DisplayName("a reader that catches up does not make fresh a copy whose entry was acknowledged past its place")
    void aReaderThatCatchesUpDoesNotRemoveEvidence() {
        evidence.sent(1L, ms(30_000));
        evidence.acknowledged(1L, 50L);
        long place = 40L;
        assertThat(evidence.evidenceAfter(place, ms(30_010))).isEqualTo(ms(30_000));

        evidence.arrived(45L, ms(30_005));
        evidence.arrived(50L, ms(30_006));
        evidence.arrived(80L, ms(30_009));

        assertThat(evidence.evidenceAfter(place, ms(30_010))).as("arrival only adds evidence")
                .isEqualTo(ms(30_000));
        assertThat(evidence.evidenceAfter(50L, ms(30_010))).as("the place that covers the ack's record: arrival only")
                .isEqualTo(ms(30_009));
    }

    @Test
    @DisplayName("a send slot that leaves the window unacknowledged is stale until covered and the place reaches it")
    void aSendSlotThatLeavesTheWindowUnacknowledgedIsStale() {
        evidence.sent(1L, ms(40_000));
        long later = ms(40_000 + ShardFreshness.SLOTS); // the same slot, one window later
        evidence.sent(2L, later);

        assertThat(evidence.evidenceAfter(Long.MAX_VALUE / 2, later)).as("request 1 left the window unanswered")
                .isEqualTo(ShardFreshness.STALE);

        evidence.acknowledged(2L, 70L);
        assertThat(evidence.evidenceAfter(69L, later)).as("covered, at a record after the place")
                .isEqualTo(ShardFreshness.STALE);
        assertThat(evidence.evidenceAfter(70L, later)).isEqualTo(ShardFreshness.NONE);
        assertThat(evidence.evidenceAfter(500L, later)).isEqualTo(ShardFreshness.NONE);
    }

    @Test
    @DisplayName("a send slot that leaves the window acknowledged keeps its ack's record in the summary")
    void aSendSlotThatLeavesTheWindowAcknowledgedKeepsItsRecord() {
        evidence.sent(1L, ms(40_000));
        evidence.acknowledged(1L, 40L);
        long later = ms(40_000 + ShardFreshness.SLOTS);
        evidence.sent(2L, later);

        assertThat(evidence.evidenceAfter(39L, later)).isEqualTo(ShardFreshness.STALE);
        assertThat(evidence.evidenceAfter(40L, later)).as("only request 2, not answered yet").isEqualTo(later);
    }

    @Test
    @DisplayName("an ack for a request at or below the watermark changes nothing")
    void anAcknowledgementAtOrBelowTheWatermarkChangesNothing() {
        evidence.sent(1L, ms(50_000));
        evidence.sent(2L, ms(50_001));
        evidence.acknowledged(2L, 50L);

        evidence.acknowledged(1L, 999L);
        evidence.acknowledged(2L, 999L);

        long now = ms(50_010);
        assertThat(evidence.evidenceAfter(50L, now)).as("the watermark stays at request 2, at record 50")
                .isEqualTo(ShardFreshness.NONE);
        assertThat(evidence.evidenceAfter(49L, now)).isEqualTo(ms(50_000));
    }

    @Test
    @DisplayName("a send in a slot that an earlier acknowledgement covered is evidence until its own is in, and "
            + "then by its own, later, record")
    void aLaterSendInACoveredSlot() {
        ShardFreshness shard = new ShardFreshness();
        shard.sent(1L, ms(10_200));
        shard.acknowledged(1L, 10L);
        shard.sent(2L, ms(10_200) + 500_000L);
        long now = ms(10_300);
        assertThat(shard.evidenceAfter(15L, now)).as("request 2 is not answered yet").isEqualTo(ms(10_200));
        shard.acknowledged(2L, 20L);
        assertThat(shard.evidenceAfter(15L, now)).as("request 2 was answered past place 15")
                .isEqualTo(ms(10_200));
        assertThat(shard.evidenceAfter(20L, now)).as("a place at its record").isEqualTo(ShardFreshness.NONE);
    }


    @Test
    @DisplayName("evidence older than the window that no write has folded into the summary is stale, not gone")
    void expiredEvidenceIsStale() {
        ShardFreshness shard = new ShardFreshness();
        shard.arrived(20L, ms(10_000));
        assertThat(shard.evidenceAfter(10L, ms(10_100))).isEqualTo(ms(10_000));
        assertThat(shard.evidenceAfter(10L, ms(20_000))).as("past the window, still resident").isEqualTo(
                ShardFreshness.STALE);
        assertThat(shard.evidenceAfter(20L, ms(20_000))).as("a place that covers it").isEqualTo(ShardFreshness.NONE);

        ShardFreshness sends = new ShardFreshness();
        sends.sent(1L, ms(10_000));
        assertThat(sends.evidenceAfter(0L, ms(20_000))).as("an old request never answered").isEqualTo(
                ShardFreshness.STALE);
    }


    @Test
    @DisplayName("a request answered after a stall longer than the window is covered by that answer: the copy is "
            + "fresh again once a publication passes its record")
    void anAnswerAfterALongStall() {
        ShardFreshness shard = new ShardFreshness();
        shard.sent(10L, ms(10_000));
        for (long request = 11L, at = 10_250L; at <= 15_000L; request++, at += 250L) {
            shard.sent(request, ms(at)); // alive entries go on while the shard does not answer
        }
        assertThat(shard.evidenceAfter(5L, ms(15_000))).as("unanswered past the window").isEqualTo(
                ShardFreshness.STALE);
        shard.acknowledged(30L, 40L);
        assertThat(shard.evidenceAfter(40L, ms(15_100))).as("a publication at the answer's record")
                .isEqualTo(ShardFreshness.NONE);
        assertThat(shard.evidenceAfter(39L, ms(15_100))).as("one before it").isNotEqualTo(ShardFreshness.NONE);
        shard.sent(31L, ms(15_200));
        shard.acknowledged(31L, 41L);
        assertThat(shard.evidenceAfter(40L, ms(15_300))).as("a later answer does not make the old slots stale "
                + "again: they keep the record that first covered them").isEqualTo(ms(15_200));
    }

}
