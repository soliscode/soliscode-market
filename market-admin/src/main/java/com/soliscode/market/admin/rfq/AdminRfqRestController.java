/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.rfq;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionRecords;
import com.soliscode.market.api.RfqBestExecutionView;

/// T-0309 (RQ-9, Feature 011 design "Exported through the admin API"): the RFQ best-execution records
/// audit keeps.
///
/// - `GET /admin/rfq/{rfqId}/best-execution` → the latest record with the id (`R` optional), 404
///   when none is kept, 400 for an id that is not a number.
/// - `GET /admin/rfq/best-execution?date=YYYY-MM-DD[&offset=n][&limit=m]` →
///   `{"date", "offset", "records": [...], "next"}`, the trading date's records in end order, a page
///   at a time (`limit` 500 by default, at most 5,000); `next` is the next page's offset, or null.
/// - 500 `READ_FAILED` when the store cannot be read.
///
/// Prices are decimals, times ISO-8601 UTC with the epoch milliseconds beside them, codes by name.
@RestController
@RequestMapping("/admin")
public class AdminRfqRestController {

    /// The page size when none is asked for.
    public static final int DEFAULT_LIMIT = 500;
    /// The largest page.
    public static final int MAX_LIMIT = 5_000;

    private static final Logger LOG = LoggerFactory.getLogger(AdminRfqRestController.class);

    private final RfqBestExecutionRecords records;

    /// Creates the controller.
    ///
    /// @param recordsArg the records audit keeps
    public AdminRfqRestController(final RfqBestExecutionRecords recordsArg) {
        this.records = recordsArg;
    }

    /// One RFQ's record.
    ///
    /// @param rfqId the venue's RFQ id, with or without its `R`
    /// @return 200 with the record, 404, 400 or 500
    @GetMapping(value = "/rfq/{rfqId}/best-execution", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> bestExecution(final @PathVariable("rfqId") String rfqId) {
        String digits = rfqId.startsWith("R") ? rfqId.substring(1) : rfqId;
        long id;
        try {
            id = Long.parseLong(digits);
        } catch (final NumberFormatException e) {
            return badRequest("not an RFQ id: " + rfqId);
        }
        if (id <= 0) {
            return badRequest("not an RFQ id: " + rfqId);
        }
        try {
            return records.find(id)
                    .<ResponseEntity<?>>map(r -> ResponseEntity.ok(json(r)))
                    .orElseGet(() -> ResponseEntity.status(404).body(
                            Map.of("code", "NOT_FOUND", "reason", "no best-execution record of RFQ " + rfqId)));
        } catch (final RfqBestExecutionRecords.ReadFailedException e) {
            return readFailed(e);
        }
    }

    /// A trading date's records, a page at a time.
    ///
    /// @param date the trading date, `YYYY-MM-DD`
    /// @param offset the records to skip
    /// @param limit the most to return
    /// @return 200 with the page, 400 or 500
    @GetMapping(value = "/rfq/best-execution", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> bestExecutionForDate(
            final @RequestParam(value = "date", required = false) @Nullable String date,
            final @RequestParam(value = "offset", required = false) @Nullable Integer offset,
            final @RequestParam(value = "limit", required = false) @Nullable Integer limit) {
        if (date == null || date.isBlank()) {
            return badRequest("date is required (YYYY-MM-DD)");
        }
        LocalDate day = parseDate(date);
        if (day == null) {
            return badRequest("not a date (YYYY-MM-DD): " + date);
        }
        int from = offset != null ? offset : 0;
        int size = limit != null ? limit : DEFAULT_LIMIT;
        String outOfRange = pageOutOfRange(from, size);
        if (outOfRange != null) {
            return badRequest(outOfRange);
        }
        RfqBestExecutionRecords.Page page;
        try {
            page = records.forDate(day, from, size);
        } catch (final RfqBestExecutionRecords.ReadFailedException e) {
            return readFailed(e);
        }
        return ResponseEntity.ok(pageJson(day, from, page));
    }

    private static @Nullable LocalDate parseDate(final String date) {
        try {
            return LocalDate.parse(date);
        } catch (final DateTimeParseException e) {
            return null;
        }
    }

    /// The refusal of a page's offset or size, or `null` when both are in range.
    private static @Nullable String pageOutOfRange(final int from, final int size) {
        if (from < 0) {
            return "offset must be 0 or more: " + from;
        }
        if (size < 1 || size > MAX_LIMIT) {
            return "limit must be 1 to " + MAX_LIMIT + ": " + size;
        }
        return null;
    }

    private static Map<String, Object> pageJson(final LocalDate day, final int from,
                                                final RfqBestExecutionRecords.Page page) {
        List<Map<String, Object>> out = new ArrayList<>(page.records().size());
        for (final RfqBestExecution r : page.records()) {
            out.add(json(r));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("date", day.toString());
        body.put("offset", from);
        body.put("records", out);
        body.put("next", page.more() ? from + page.records().size() : null);
        return body;
    }

    /// A record as the export shows it.
    ///
    /// @param r the record
    /// @return its JSON object
    static Map<String, Object> json(final RfqBestExecution r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rfqId", r.rfqId());
        m.put("venueRfqId", r.venueRfqId());
        m.put("venueStartTime", time(r.venueStartTimeMs()));
        m.put("venueStartTimeMs", r.venueStartTimeMs());
        m.put("instrumentId", r.instrumentId());
        m.put("side", side(r.side()));
        m.put("quantity", r.quantity());
        m.put("quoteType", r.quoteType() == 0 ? "INDICATIVE_ALLOWED" : "TRADEABLE");
        Map<String, Object> requester = new LinkedHashMap<>();
        requester.put("compId", r.requesterCompId());
        requester.put("quoteReqId", r.quoteReqId());
        requester.put("participantId", r.requesterParticipantId());
        requester.put("firmId", r.requesterFirmId());
        requester.put("accountId", r.requesterAccountId());
        m.put("requester", requester);
        m.put("executionMode", r.executionMode() == RfqBestExecutionView.MODE_AUTO_BEST ? "AUTO_BEST" : "EXPLICIT");
        m.put("presentation", r.presentation() == RfqBestExecutionView.PRESENTATION_LIVE ? "LIVE" : "SEALED");
        m.put("selectionStrategy", r.selectionStrategy());
        m.put("openTime", time(r.openTimeMs()));
        m.put("openTimeMs", r.openTimeMs());
        m.put("quotingClosedTime", time(r.quotingClosedTimeMs()));
        m.put("quotingClosedTimeMs", r.quotingClosedTimeMs());
        m.put("endTime", time(r.endTimeMs()));
        m.put("endTimeMs", r.endTimeMs());
        m.put("timeInCompetitionMs", r.timeInCompetitionMs());
        m.put("outcome", RfqBestExecutionView.outcomeName(r.outcome()));
        m.put("endText", r.endText());
        m.put("trade", r.tradeId() != 0L ? tradeJson(r) : null);
        boolean covered = r.coverQuoteId() != 0L;
        m.put("coverPrice", covered ? price(r.coverPrice()) : null);
        m.put("coverQuoteId", covered ? r.coverQuoteId() : null);
        m.put("dealersAsked", r.dealersAsked());
        m.put("firmsAsked", r.firmsAsked());
        m.put("dealersAnswering", r.dealersAnswering());
        m.put("dealersQuoting", r.dealersQuoting());
        m.put("dealersPassing", r.dealersPassing());
        m.put("quotesNotListed", r.quotesNotListed());
        m.put("incomplete", r.incomplete());
        List<Map<String, Object>> dealers = new ArrayList<>(r.dealers().size());
        for (final RfqBestExecution.Dealer d : r.dealers()) {
            dealers.add(dealerJson(d));
        }
        m.put("dealers", dealers);
        List<Map<String, Object>> quotes = new ArrayList<>(r.quotes().size());
        for (final RfqBestExecution.QuoteLine q : r.quotes()) {
            quotes.add(quoteJson(q));
        }
        m.put("quotes", quotes);
        return m;
    }

    private static Map<String, Object> tradeJson(final RfqBestExecution r) {
        Map<String, Object> trade = new LinkedHashMap<>();
        trade.put("tradeId", r.tradeId());
        trade.put("quoteId", r.executedQuoteId());
        trade.put("price", price(r.tradePrice()));
        trade.put("quantity", r.tradeQuantity());
        // T-0312: the side the requester took (a two-way request's chosen side), by its own names.
        trade.put("side", RfqBestExecutionView.tradeSideName(r.tradeSide()));
        return trade;
    }

    private static Map<String, Object> dealerJson(final RfqBestExecution.Dealer d) {
        Map<String, Object> dm = new LinkedHashMap<>();
        dm.put("compId", d.compId());
        dm.put("participantId", d.participantId());
        dm.put("firmId", d.firmId());
        dm.put("quoted", d.quoted());
        dm.put("passed", d.passed());
        dm.put("firstResponseTime", time(d.firstResponseTimeMs()));
        dm.put("firstResponseTimeMs", d.firstResponseTimeMs());
        return dm;
    }

    private static Map<String, Object> quoteJson(final RfqBestExecution.QuoteLine q) {
        Map<String, Object> qm = new LinkedHashMap<>();
        qm.put("quoteId", q.quoteId());
        qm.put("venueQuoteId", q.venueQuoteId());
        qm.put("dealerCompId", q.dealerCompId());
        qm.put("dealerQuoteId", q.dealerQuoteId());
        qm.put("dealerParticipantId", q.dealerParticipantId());
        qm.put("dealerFirmId", q.dealerFirmId());
        qm.put("quoteType", q.quoteType() == 0 ? "INDICATIVE" : "TRADEABLE");
        qm.put("bidPrice", q.bidPrice() != 0L ? price(q.bidPrice()) : null);
        qm.put("offerPrice", q.offerPrice() != 0L ? price(q.offerPrice()) : null);
        qm.put("bidSize", q.bidSize());
        qm.put("offerSize", q.offerSize());
        qm.put("validUntilTime", time(q.validUntilTimeMs()));
        qm.put("validUntilTimeMs", q.validUntilTimeMs());
        qm.put("receivedTime", time(q.receivedTimeMs()));
        qm.put("receivedTimeMs", q.receivedTimeMs());
        qm.put("endedTime", time(q.endedTimeMs()));
        qm.put("endedTimeMs", q.endedTimeMs());
        qm.put("end", RfqBestExecutionView.endName(q.end()));
        qm.put("bidRank", q.bidRank());
        qm.put("offerRank", q.offerRank());
        qm.put("strategyRank", q.strategyRank());
        return qm;
    }

    /// A price as a decimal, never in exponent form (`PriceScale` strips trailing zeros: 50 would
    /// read `5E+1`).
    private static BigDecimal price(final long fixedPoint) {
        BigDecimal d = PriceScale.toBigDecimal(fixedPoint);
        return d.scale() < 0 ? d.setScale(0) : d;
    }

    private static @Nullable String time(final long epochMs) {
        return epochMs != 0L ? Instant.ofEpochMilli(epochMs).toString() : null;
    }

    private static String side(final int side) {
        return switch (side) {
            case 0 -> "BUY";
            case 1 -> "SELL";
            default -> "TWO_WAY";
        };
    }

    private static ResponseEntity<?> badRequest(final String reason) {
        return ResponseEntity.status(400).body(Map.of("code", "INVALID", "reason", reason));
    }

    private static ResponseEntity<?> readFailed(final RuntimeException e) {
        LOG.error("Admin: the best-execution records could not be read", e);
        return ResponseEntity.status(500).body(Map.of("code", "READ_FAILED",
                "reason", "the best-execution records could not be read"));
    }
}
