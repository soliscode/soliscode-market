/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `AdminCommandProcessor`: trade bust and correction handling.
/// Covers AC-TB-01 through AC-TB-29.
@Tag("unit")
class AdminCommandProcessorTest {

    private FillEntryPool fillEntryPool;
    private AdminCommandProcessor processor;

    /// Captured events from routeBustCorrectionEvent are not easily interceptable
    /// without a real InstrumentProcessor. We test the fill index state instead,
    /// plus the recordFill / bust / correct lifecycle.

    @BeforeEach
    void setUp() {
        fillEntryPool = new FillEntryPool(64);
        // No real InstrumentStateStores or InstrumentProcessors needed for bust/correction
        processor = new AdminCommandProcessor(
                new InstrumentStateStore[0],
                new InstrumentProcessor[0],
                fillEntryPool,
                128
        );
    }

    // ---- recordFill ----

    @Test
    @DisplayName("should record fill in fill index")
    void shouldRecordFillInFillIndex() {
        processor.recordFill(1L, 100L, 200L, 10000L, 50L);

        FillEntry entry = processor.fillIndex().get(1L);
        assertThat(entry).isNotNull();
        assertThat(entry.fillId).isEqualTo(1L);
        assertThat(entry.buyOrderId).isEqualTo(100L);
        assertThat(entry.sellOrderId).isEqualTo(200L);
        assertThat(entry.fillPrice).isEqualTo(10000L);
        assertThat(entry.fillQty).isEqualTo(50L);
        assertThat(entry.busted).isFalse();
    }

    @Test
    @DisplayName("should not record fill when pool is null")
    void shouldNotRecordFillWhenPoolIsNull() {
        AdminCommandProcessor noBust = new AdminCommandProcessor(
                new InstrumentStateStore[0],
                new InstrumentProcessor[0]
        );
        noBust.recordFill(1L, 100L, 200L, 10000L, 50L);
        assertThat(noBust.fillIndex().get(1L)).isNull();
    }

    @Test
    @DisplayName("should evict the oldest fill when pool exhausted")
    void shouldEvictTheOldestFillWhenPoolExhausted() {
        // T-0271: the pool is the bust window: the newest fills it can hold stay bustable.
        FillEntryPool tinyPool = new FillEntryPool(2);
        AdminCommandProcessor proc = new AdminCommandProcessor(
                new InstrumentStateStore[0],
                new InstrumentProcessor[0],
                tinyPool, 16
        );
        proc.recordFill(1L, 100L, 200L, 10000L, 50L);
        proc.recordFill(2L, 101L, 201L, 10100L, 60L);
        proc.recordFill(3L, 102L, 202L, 10200L, 70L, 5, 11, 12, 0x10001, 0x20002); // pool exhausted: fill 1 leaves
        assertThat(proc.fillIndex().get(1L)).isNull();
        assertThat(proc.fillIndex().get(2L)).isNotNull();
        assertThat(proc.fillIndex().get(3L)).isNotNull();
        assertThat(proc.fillIndex().get(3L).instrumentId()).isEqualTo(5);
        assertThat(proc.fillIndex().get(3L).buyAccountId()).isEqualTo(11);
        assertThat(proc.fillIndex().get(3L).sellAccountId()).isEqualTo(12);
        assertThat(proc.fillIndex().get(3L).buySessionId()).as("T-0522").isEqualTo(0x10001);
        assertThat(proc.fillIndex().get(3L).sellSessionId()).isEqualTo(0x20002);
        assertThat(proc.evictedFills()).isEqualTo(1L);
        for (long fill = 4L; fill < 1_000L; fill++) {
            proc.recordFill(fill, fill, fill + 1_000L, 10000L, 1L);
        }
        assertThat(proc.fillIndex().size()).as("never more than the pool").isEqualTo(2);
        assertThat(proc.fillIndex().get(999L)).isNotNull();
        assertThat(proc.fillIndex().get(998L)).isNotNull();
    }

    // ---- AC-TB-01/02: bust marks fill as busted and removes from index ----

    @Test
    @DisplayName("should bust fill and remove from index")
    void shouldBustFillAndRemoveFromIndex() {
        processor.recordFill(1L, 100L, 200L, 10000L, 50L);

        processor.onCommand(1L, bustCommand(1L));

        // Fill should be removed from index
        assertThat(processor.fillIndex().get(1L)).isNull();
    }

    @Test
    @DisplayName("should release fill entry to pool after bust")
    void shouldReleaseFillEntryToPoolAfterBust() {
        processor.recordFill(1L, 100L, 200L, 10000L, 50L);
        int availableBefore = fillEntryPool.available();

        processor.onCommand(1L, bustCommand(1L));

        // Pool should have one more entry available (released back)
        assertThat(fillEntryPool.available()).isEqualTo(availableBefore + 1);
    }

    // ---- AC-TB-03: bust of already-busted fill is no-op ----

    @Test
    @DisplayName("should no op when busting already busted fill")
    void shouldNoOpWhenBustingAlreadyBustedFill() {
        processor.recordFill(1L, 100L, 200L, 10000L, 50L);
        processor.onCommand(1L, bustCommand(1L));

        // Second bust should be a no-op (fill already removed)
        int availableBefore = fillEntryPool.available();
        processor.onCommand(2L, bustCommand(1L));
        assertThat(fillEntryPool.available()).isEqualTo(availableBefore);
    }

    // ---- AC-TB-04: bust of non-existent fill is no-op ----

    @Test
    @DisplayName("should no op when busting non existent fill")
    void shouldNoOpWhenBustingNonExistentFill() {
        int availableBefore = fillEntryPool.available();
        processor.onCommand(1L, bustCommand(999L));
        assertThat(fillEntryPool.available()).isEqualTo(availableBefore);
    }

    // ---- AC-TB-10/11: correction busts original and records corrected fill ----

    @Test
    @DisplayName("should correct fill bust original and create corrected")
    void shouldCorrectFillBustOriginalAndCreateCorrected() {
        processor.recordFill(1L, 100L, 200L, 10000L, 50L);

        processor.onCommand(1L, correctCommand(1L, 10500L, 45L));

        // Original should be removed
        assertThat(processor.fillIndex().get(1L)).isNull();

        // Corrected fill should exist with derived ID
        long correctedFillId = 1L ^ 0x8000_0000_0000_0000L;
        FillEntry corrected = processor.fillIndex().get(correctedFillId);
        assertThat(corrected).isNotNull();
        assertThat(corrected.fillPrice).isEqualTo(10500L);
        assertThat(corrected.fillQty).isEqualTo(45L);
        assertThat(corrected.busted).isFalse();
        assertThat(corrected.buyOrderId).isEqualTo(100L);
        assertThat(corrected.sellOrderId).isEqualTo(200L);
    }

    @Test
    @DisplayName("should correct fill preserve original price when corrected price is zero")
    void shouldCorrectFillPreserveOriginalPriceWhenCorrectedPriceIsZero() {
        processor.recordFill(1L, 100L, 200L, 10000L, 50L);

        processor.onCommand(1L, correctCommand(1L, 0L, 45L));

        long correctedFillId = 1L ^ 0x8000_0000_0000_0000L;
        FillEntry corrected = processor.fillIndex().get(correctedFillId);
        assertThat(corrected).isNotNull();
        assertThat(corrected.fillPrice).isEqualTo(10000L); // original price preserved
        assertThat(corrected.fillQty).isEqualTo(45L);
    }

    @Test
    @DisplayName("should correct fill preserve original qty when corrected qty is zero")
    void shouldCorrectFillPreserveOriginalQtyWhenCorrectedQtyIsZero() {
        processor.recordFill(1L, 100L, 200L, 10000L, 50L);

        processor.onCommand(1L, correctCommand(1L, 10500L, 0L));

        long correctedFillId = 1L ^ 0x8000_0000_0000_0000L;
        FillEntry corrected = processor.fillIndex().get(correctedFillId);
        assertThat(corrected).isNotNull();
        assertThat(corrected.fillPrice).isEqualTo(10500L);
        assertThat(corrected.fillQty).isEqualTo(50L); // original qty preserved
    }

    // ---- AC-TB-12: correction of already-busted fill is no-op ----

    @Test
    @DisplayName("should no op when correcting already busted fill")
    void shouldNoOpWhenCorrectingAlreadyBustedFill() {
        processor.recordFill(1L, 100L, 200L, 10000L, 50L);
        processor.onCommand(1L, bustCommand(1L));

        processor.onCommand(2L, correctCommand(1L, 10500L, 45L));

        // No corrected fill should be recorded
        long correctedFillId = 1L ^ 0x8000_0000_0000_0000L;
        assertThat(processor.fillIndex().get(correctedFillId)).isNull();
    }

    // ---- AC-TB-13: correction of non-existent fill is no-op ----

    @Test
    @DisplayName("should no op when correcting non existent fill")
    void shouldNoOpWhenCorrectingNonExistentFill() {
        processor.onCommand(1L, correctCommand(999L, 10500L, 45L));

        long correctedFillId = 999L ^ 0x8000_0000_0000_0000L;
        assertThat(processor.fillIndex().get(correctedFillId)).isNull();
    }

    // ---- AC-TB-20: corrected fill can itself be busted ----

    @Test
    @DisplayName("should bust corrected fill")
    void shouldBustCorrectedFill() {
        processor.recordFill(1L, 100L, 200L, 10000L, 50L);
        processor.onCommand(1L, correctCommand(1L, 10500L, 45L));

        long correctedFillId = 1L ^ 0x8000_0000_0000_0000L;
        assertThat(processor.fillIndex().get(correctedFillId)).isNotNull();

        processor.onCommand(2L, bustCommand(correctedFillId));
        assertThat(processor.fillIndex().get(correctedFillId)).isNull();
    }

    // ---- Unknown command type ----

    @Test
    @DisplayName("should no op when unknown command type")
    void shouldNoOpWhenUnknownCommandType() {
        // Should not throw
        processor.onCommand(1L, new StubAdminCommand(255, 0, 0, 0, 0, 0L, 0L, 0L, 0L));
    }

    // ---- Helpers: anonymous AdminCommand implementations ----

    private static AdminCommand bustCommand(final long fillId) {
        return new StubAdminCommand(
                AdminCommandType.BUST_TRADE.wireValue(),
                0, 0, 0, 0, 0L, fillId, 0L, 0L
        );
    }

    private static AdminCommand correctCommand(final long fillId, final long correctedPrice, final long correctedQty) {
        return new StubAdminCommand(
                AdminCommandType.CORRECT_TRADE.wireValue(),
                0, 0, 0, 0, 0L, fillId, correctedPrice, correctedQty
        );
    }

    /// Lightweight stub for AdminCommand. Cannot use Mockito on Java 25.
    private record StubAdminCommand(
            int commandType, int sessionId, int instrumentId, int firmId, int accountId,
            long parameter, long fillId, long correctedPrice, long correctedQty
    ) implements AdminCommand {
        @Override public long correlationId() { return 0; }
    }
}
