/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeExecInst;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182: the numbers FIX 4.4, FIXP and the venue share, and the plugin API's types for them.
@Tag("unit")
class OeNumericCodesTest {

    @Test
    @DisplayName("the venue's number for a time in force is its own, and an unknown one keeps what was read")
    void theVenuesNumberForATimeInForceIsItsOwn() {
        for (final TimeInForce venue : TimeInForce.values()) {
            OeTimeInForce type = OeNumericCodes.timeInForce(venue.wireValue());
            assertThat(type).as("%s", venue).isNotEqualTo(OeTimeInForce.UNKNOWN);
            // whatever a dialect read: SP2's number for at the close is 7, the venue's is 5
            assertThat(OeNumericCodes.venueTimeInForce(type, 77)).isEqualTo(venue.wireValue());
        }
        assertThat(OeNumericCodes.timeInForce(7)).isEqualTo(OeTimeInForce.UNKNOWN);
        assertThat(OeNumericCodes.venueTimeInForce(OeTimeInForce.UNKNOWN, 7)).isEqualTo(7);
    }

    @Test
    @DisplayName("a report's side is the digit that was sent, and buy for any other value")
    void aReportsSideIsTheDigitThatWasSentAndBuyForAnyOther() {
        for (int raw = 1; raw <= 9; raw++) {
            assertThat(OeNumericCodes.reportedSide(raw)).isEqualTo(raw);
        }
        for (final int raw : new int[] {-1, 0, 10, 'H'}) {
            assertThat(OeNumericCodes.reportedSide(raw)).isEqualTo(1);
            assertThat(OeNumericCodes.side(raw)).isEqualTo(OeSide.UNKNOWN);
        }
    }

    @Test
    @DisplayName("each execution instruction has its flag, and an unknown one hides no other")
    void eachExecutionInstructionHasItsFlag() {
        for (final OeExecInst instruction : OeExecInst.values()) {
            int flag = OeExecInsts.flag(instruction);
            assertThat(OeExecInsts.has(flag, instruction)).as("%s", instruction)
                    .isEqualTo(instruction != OeExecInst.UNKNOWN);
            assertThat(OeExecInsts.has(OeExecInsts.UNKNOWN, instruction)).as("%s", instruction)
                    .isEqualTo(instruction == OeExecInst.UNKNOWN);
        }
        assertThat(OeExecInsts.parse("")).isEqualTo(ExecInstFlags.NONE);
        assertThat(OeExecInsts.parse("G d")).isEqualTo(ExecInstFlags.AON | ExecInstFlags.CINB);
        assertThat(OeExecInsts.parse("G Z")).isEqualTo(OeExecInsts.UNKNOWN);
        assertThat(OeExecInsts.parse("G6")).isEqualTo(OeExecInsts.UNKNOWN);
    }
}
