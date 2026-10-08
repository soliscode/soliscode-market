package com.soliscode.market.session;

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
    void rejectedOrder_namesThePriceLevelLimit() {
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(REJECTED, RefusalReason.PRICE_LEVEL_LIMIT, 0)))
                .isEqualTo("Price level limit reached for this instrument");
    }

    @Test
    void rejectedOrder_namesTheOrderCapacity() {
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(REJECTED, RefusalReason.ORDER_CAPACITY, 0)))
                .isEqualTo("Order capacity reached for this instrument");
    }

    @Test
    void cancelledRemainder_saysSo() {
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(CANCELLED, RefusalReason.PRICE_LEVEL_LIMIT, 0)))
                .isEqualTo("Remainder cancelled: price level limit reached for this instrument");
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(CANCELLED, RefusalReason.ORDER_CAPACITY, 0)))
                .isEqualTo("Remainder cancelled: order capacity reached for this instrument");
    }

    @Test
    void noText_whenThereIsNoReason_orTheEventIsNotARejectOrCancel() {
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(REJECTED, RefusalReason.NONE, 0))).isNull();
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(CANCELLED, RefusalReason.NONE, 0))).isNull();
        assertThat(ArtioExecutionReportBuilder.venueReasonText(event(FILL, RefusalReason.PRICE_LEVEL_LIMIT, 0)))
                .isNull();
    }

    @Test
    void noText_forARefusedCancelOrReplace_whichIsAnsweredWithACancelReject() {
        assertThat(ArtioExecutionReportBuilder.venueReasonText(
                event(REJECTED, RefusalReason.PRICE_LEVEL_LIMIT, CommandType.CANCEL_REPLACE.wireValue()))).isNull();
    }

    /// T-0227: a report for an order that ended unfilled says nothing is left open, whatever
    /// the event carries; other reports pass the event's value through.
    @Test
    void leavesQty_isZeroForCancelledRejectedAndExpired_andTheEventsOtherwise() {
        final int expired = 6;
        final int newOrder = 0;
        final int partialFill = 1;
        for (int ended : new int[] {CANCELLED, REJECTED, expired}) {
            assertThat(ArtioExecutionReportBuilder.reportedLeavesQty(ended, event(ended, RefusalReason.NONE, 0)))
                    .as("execType %d", ended).isZero();
        }
        for (int open : new int[] {newOrder, partialFill}) {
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
