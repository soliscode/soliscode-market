package com.soliscode.market.matching;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0209 — fill ids derive from the command sequence number.
@Tag("unit")
class FillIdAllocatorTest {

    private final FillIdAllocator allocator = new FillIdAllocator();

    @Test
    void fillsOfOneCommand_countUpUnderItsSequenceNumber() {
        allocator.beginCommand(7L);
        long first = allocator.next();
        long second = allocator.next();

        assertThat(first).isEqualTo((7L << FillIdAllocator.FILL_BITS) | 1L);
        assertThat(second).isEqualTo(first + 1);
        assertThat(FillIdAllocator.commandSeqNo(second)).isEqualTo(7L);
    }

    @Test
    void laterCommands_getLargerIds_andTheCountRestarts() {
        allocator.beginCommand(7L);
        long ofSeven = allocator.next();
        allocator.next();
        allocator.beginCommand(8L);

        long ofEight = allocator.next();
        assertThat(ofEight).isGreaterThan(ofSeven).isEqualTo((8L << FillIdAllocator.FILL_BITS) | 1L);
    }

    @Test
    void theSignBitStaysClear_soACorrectionIdNeverCollidesWithAFill() {
        allocator.beginCommand((1L << 43) - 1);
        long fillId = allocator.next();

        assertThat(fillId).isPositive();
        assertThat(fillId ^ Long.MIN_VALUE).isNegative();
    }

    @Test
    void beforeAnyCommand_fillsAreNumberedFromOne() {
        assertThat(allocator.next()).isEqualTo(1L);
        assertThat(allocator.next()).isEqualTo(2L);
    }
}
