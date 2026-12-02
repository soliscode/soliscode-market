/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RefusalReason;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0222 — the `Text (58)` of an execution report for an order the matching engine turned away
/// or cancelled because the book had no room for it.
@Tag("unit")
class VenueReasonTextTest {

    private static final int REJECTED = 4;
    private static final int CANCELLED = 3;
    private static final int FILL = 2;

    @Test
    @DisplayName("rejected order names the price level limit")
    void rejectedOrderNamesThePriceLevelLimit() {
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(REJECTED, RefusalReason.PRICE_LEVEL_LIMIT, 0)))
                .isEqualTo("Price level limit reached for this instrument");
    }

    @Test
    @DisplayName("rejected order names the order capacity")
    void rejectedOrderNamesTheOrderCapacity() {
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(REJECTED, RefusalReason.ORDER_CAPACITY, 0)))
                .isEqualTo("Order capacity reached for this instrument");
    }

    @Test
    @DisplayName("T-0511: an order refused past the fill id's range is rejected with a text that says so")
    void anOrderRefusedPastTheFillIdsRangeIsRejectedWithItsText() {
        // The event that the matching cluster's service builds: a new order's reject, with the reason.
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(REJECTED, RefusalReason.COMMAND_RANGE, 0)))
                .isEqualTo("Order rejected: the matching shard takes no more orders (command range used up)");
        assertThat(CancelRejects.textFor(RefusalReason.COMMAND_RANGE)).as("the refusal of a cancel or a replace")
                .isEqualTo("Request refused: the matching shard takes no more requests (command range used up)");
        assertThat(CancelRejects.cxlRejReasonFor(RefusalReason.COMMAND_RANGE)).as("CxlRejReason: other")
                .isEqualTo(99);
    }

    @Test
    @DisplayName("cancelled remainder says so")
    void cancelledRemainderSaysSo() {
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(CANCELLED, RefusalReason.PRICE_LEVEL_LIMIT, 0)))
                .isEqualTo("Remainder cancelled: price level limit reached for this instrument");
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(CANCELLED, RefusalReason.ORDER_CAPACITY, 0)))
                .isEqualTo("Remainder cancelled: order capacity reached for this instrument");
    }

    @Test
    @DisplayName("no text when there is no reason or the event is not a reject or cancel")
    void noTextWhenThereIsNoReasonOrTheEventIsNotARejectOrCancel() {
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(REJECTED, RefusalReason.NONE, 0))).isNull();
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(CANCELLED, RefusalReason.NONE, 0))).isNull();
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(FILL, RefusalReason.PRICE_LEVEL_LIMIT, 0)))
                .isNull();
    }

    @Test
    @DisplayName("no text for a refused cancel or replace which is answered with a cancel reject")
    void noTextForARefusedCancelOrReplaceWhichIsAnsweredWithACancelReject() {
        assertThat(ArtioExecutionReportBuilder.venueReasonText(
                event(REJECTED, RefusalReason.PRICE_LEVEL_LIMIT, CommandType.CANCEL_REPLACE.wireValue()))).isNull();
    }

    /// T-0227: a report for an order that ended unfilled says nothing is left open, whatever
    /// the event carries; other reports pass the event's value through.
    @Test
    @DisplayName("leaves qty is zero for cancelled rejected and expired and the events otherwise")
    void leavesQtyIsZeroForCancelledRejectedAndExpiredAndTheEventsOtherwise() {
        final int expired = 6;
        final int newOrder = 0;
        final int partialFill = 1;
        for (final int ended : new int[] {CANCELLED, REJECTED, expired}) {
            assertThat(ArtioExecutionReportBuilder.reportedLeavesQty(ended, event(ended, RefusalReason.NONE, 0)))
                    .as("execType %d", ended).isZero();
        }
        for (final int open : new int[] {newOrder, partialFill}) {
            assertThat(ArtioExecutionReportBuilder.reportedLeavesQty(open, event(open, RefusalReason.NONE, 0)))
                    .as("execType %d", open).isEqualTo(70L);
        }
    }

    private static MatchingEvent event(final int execType, final RefusalReason reason, final int refusedCommand) {
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return 1L; }
            @Override public int execType() { return execType; }
            @Override public long fillPrice() { return 0L; }
            @Override public long fillQuantity() { return 0L; }
            @Override public long leavesQuantity() { return 70L; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return 0L; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return ""; }
            @Override public int refusedCommandType() { return refusedCommand; }
            @Override public int refusalReason() { return reason.wireValue(); }
        };
    }
}
