/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.rfq;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionRecords;
import com.soliscode.market.api.RfqBestExecutionView;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0309 (RQ-9): the admin export of the best-execution records: one RFQ's (200, 404, 400), a date's
/// a page at a time (200 with `next`, 400), and 500 when the store cannot be read.
@Tag("unit")
class AdminRfqRestControllerTest {

    private final RfqBestExecutionRecords records = mock(RfqBestExecutionRecords.class);
    private final AdminRfqRestController controller = new AdminRfqRestController(records);

    private static RfqBestExecution record(final long rfqId) {
        RfqBestExecution.QuoteLine winner = new RfqBestExecution.QuoteLine(7L, 41, 3, 1, 99_500_000_000L,
                100_250_000_000L, 10L, 10L, 0L, 1_000L, 0L, RfqBestExecutionView.END_EXECUTED, 1, 1, 1, "Q7", "DLR1",
                "d-1");
        RfqBestExecution.QuoteLine cover = new RfqBestExecution.QuoteLine(8L, 42, 4, 1, 99_000_000_000L,
                100_500_000_000L, 10L, 10L, 0L, 1_200L, 0L, RfqBestExecutionView.END_STANDING, 2, 2, 2, "Q8", "DLR2",
                "d-2");
        return new RfqBestExecution(1L, rfqId, 5, 0, 10L, 1, 40, 2, 9, RfqBestExecutionView.MODE_EXPLICIT,
                RfqBestExecutionView.PRESENTATION_SEALED, "BEST_PRICE", 500L, 2_000L, 3_000L, 2_500L,
                RfqBestExecutionView.OUTCOME_TRADED, "", 88L, 7L, 100_250_000_000L, 10L, 100_500_000_000L, 8L, 2, 2,
                2, 2, 0, 0, false, "R" + rfqId, "REQ", "qr-1",
                List.of(new RfqBestExecution.Dealer(41, 3, true, false, 1_000L, "DLR1"),
                        new RfqBestExecution.Dealer(42, 4, true, false, 1_200L, "DLR2")),
                List.of(winner, cover));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("one rfqs record is returned with decimal prices times and names")
    void oneRfqsRecordIsReturnedWithDecimalPricesTimesAndNames() {
        when(records.find(12L)).thenReturn(Optional.of(record(12L)));

        ResponseEntity<?> response = controller.bestExecution("R12");

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertThat(body).containsEntry("venueRfqId", "R12").containsEntry("outcome", "TRADED")
                .containsEntry("side", "BUY").containsEntry("coverPrice", new BigDecimal("100.5"))
                .containsEntry("dealersAsked", 2).containsEntry("timeInCompetitionMs", 2_500L)
                .containsEntry("openTime", "1970-01-01T00:00:00.500Z");
        assertThat((Map<String, Object>) body.get("requester")).containsEntry("compId", "REQ")
                .containsEntry("quoteReqId", "qr-1");
        List<Map<String, Object>> quotes = (List<Map<String, Object>>) body.get("quotes");
        assertThat(quotes).extracting(q -> q.get("end")).containsExactly("EXECUTED", "STANDING");
        assertThat(quotes.get(1)).containsEntry("offerRank", 2).containsEntry("dealerQuoteId", "d-2");
        assertThat(controller.bestExecution("12").getStatusCode().value()).isEqualTo(200);
        // A round price is never written in exponent form.
        assertThat(((BigDecimal) ((Map<String, Object>) body.get("trade")).get("price")).toPlainString())
                .isEqualTo("100.25");
        RfqBestExecution round = record(13L);
        when(records.find(13L)).thenReturn(Optional.of(new RfqBestExecution(1L, 13L, 5, 0, 10L, 1, 40, 2, 9, 0, 0,
                "BEST_PRICE", 500L, 2_000L, 3_000L, 2_500L, RfqBestExecutionView.OUTCOME_TRADED, "", 88L, 7L,
                50_000_000_000L, 10L, 50_000_000_000L, 8L, 2, 2, 2, 2, 0, 0, false, "R13", null, null,
                round.dealers(), round.quotes())));
        Map<String, Object> roundBody = (Map<String, Object>) controller.bestExecution("R13").getBody();
        assertThat(((BigDecimal) roundBody.get("coverPrice")).toString()).isEqualTo("50");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("an rfq that did not trade has no trade or cover and its other codes by name")
    void anRfqThatDidNotTradeHasNoTradeOrCover() {
        RfqBestExecution.QuoteLine indicative = new RfqBestExecution.QuoteLine(9L, 41, 3, 0, 0L,
                100_000_000_000L, 0L, 10L, 0L, 1_000L, 0L, RfqBestExecutionView.END_STANDING, 0, 1, 1, "Q9", "DLR1",
                "d-9");
        when(records.find(14L)).thenReturn(Optional.of(new RfqBestExecution(1L, 14L, 5, 1, 10L, 0, 40, 2, 9,
                RfqBestExecutionView.MODE_AUTO_BEST, RfqBestExecutionView.PRESENTATION_LIVE, "BEST_PRICE", 500L,
                2_000L, 3_000L, 2_500L, RfqBestExecutionView.OUTCOME_EXPIRED, "no fill", 0L, 0L, 0L, 0L,
                RfqBestExecutionView.TRADE_SIDE_NONE, 0L, 0L, 1, 1, 1, 1, 0, 0, true, "R14", "REQ", "qr-2",
                List.of(new RfqBestExecution.Dealer(41, 3, true, false, 0L, "DLR1")), List.of(indicative))));

        Map<String, Object> body = (Map<String, Object>) controller.bestExecution("R14").getBody();

        assertThat(body).containsEntry("side", "SELL").containsEntry("quoteType", "INDICATIVE_ALLOWED")
                .containsEntry("executionMode", "AUTO_BEST").containsEntry("presentation", "LIVE")
                .containsEntry("outcome", "EXPIRED").containsEntry("trade", null)
                .containsEntry("coverPrice", null).containsEntry("coverQuoteId", null)
                .containsEntry("incomplete", true);
        Map<String, Object> dealer = ((List<Map<String, Object>>) body.get("dealers")).get(0);
        assertThat(dealer).containsEntry("compId", "DLR1").containsEntry("firstResponseTime", null)
                .containsEntry("firstResponseTimeMs", 0L);
        Map<String, Object> quote = ((List<Map<String, Object>>) body.get("quotes")).get(0);
        assertThat(quote).containsEntry("quoteType", "INDICATIVE").containsEntry("bidPrice", null)
                .containsEntry("offerPrice", new BigDecimal("100")).containsEntry("end", "STANDING");
    }

    @Test
    @DisplayName("an rfq with no record is 404 and an id that is not one is 400")
    void anRfqWithNoRecordIs404AndAnIdThatIsNotOneIs400() {
        when(records.find(anyLong())).thenReturn(Optional.empty());

        assertThat(controller.bestExecution("R99").getStatusCode().value()).isEqualTo(404);
        assertThat(controller.bestExecution("abc").getStatusCode().value()).isEqualTo(400);
        assertThat(controller.bestExecution("R0").getStatusCode().value()).isEqualTo(400);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a date is returned a page at a time with the next offset")
    void aDateIsReturnedAPageAtATimeWithTheNextOffset() {
        LocalDate day = LocalDate.of(2025, 11, 3);
        when(records.forDate(eq(day), eq(0), eq(2)))
                .thenReturn(new RfqBestExecutionRecords.Page(List.of(record(1L), record(2L)), true));
        when(records.forDate(eq(day), eq(2), eq(2)))
                .thenReturn(new RfqBestExecutionRecords.Page(List.of(record(3L)), false));

        Map<String, Object> first = (Map<String, Object>) controller.bestExecutionForDate("2025-11-03", null, 2)
                .getBody();
        Map<String, Object> last = (Map<String, Object>) controller.bestExecutionForDate("2025-11-03", 2, 2)
                .getBody();

        assertThat(first).containsEntry("date", "2025-11-03").containsEntry("offset", 0).containsEntry("next", 2);
        assertThat((List<?>) first.get("records")).hasSize(2);
        assertThat(last).containsEntry("next", null);
        assertThat((List<?>) last.get("records")).hasSize(1);
    }

    @Test
    @DisplayName("a missing or bad date or page is 400")
    void aMissingOrBadDateOrPageIs400() {
        assertThat(controller.bestExecutionForDate(null, null, null).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.bestExecutionForDate("03/11/2025", null, null).getStatusCode().value())
                .isEqualTo(400);
        assertThat(controller.bestExecutionForDate("2025-11-03", -1, null).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.bestExecutionForDate("2025-11-03", null, 0).getStatusCode().value()).isEqualTo(400);
        assertThat(controller.bestExecutionForDate("2025-11-03", null, 5_001).getStatusCode().value())
                .isEqualTo(400);
    }

    @Test
    @DisplayName("a store that cannot be read is 500")
    void aStoreThatCannotBeReadIs500() {
        RfqBestExecutionRecords.ReadFailedException failure =
                new RfqBestExecutionRecords.ReadFailedException("disk gone", new RuntimeException());
        when(records.find(anyLong())).thenThrow(failure);
        when(records.forDate(org.mockito.ArgumentMatchers.any(), anyInt(), anyInt())).thenThrow(failure);

        assertThat(controller.bestExecution("R1").getStatusCode().value()).isEqualTo(500);
        assertThat(controller.bestExecutionForDate("2025-11-03", null, null).getStatusCode().value()).isEqualTo(500);
    }
}
