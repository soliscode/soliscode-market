/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.standard.StandardFix44;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestRejectEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteResponseEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0355 (RQ-21): what the RFQ list system tests share. Every message the clients send is encoded
/// with the standard FIX 4.4 dictionary (codecs generated from QuickFIX/J's `FIX44.xml`), and every
/// RFQ message the venue sends them can be checked against it ([#assertEveryRfqMessageIsStandard]).
/// Profile `topology-a-rfq-list`: lines on LISTA to LISTE, dealt by ARTIOCLIENT2 and ARTIOCLIENT3.
abstract class RfqListSupport extends RfqVenueSupport {

    /// The RFQ messages the venue sends, all of which must be standard FIX 4.4.
    static final Set<String> RFQ_MESSAGES = Set.of("R", "S", "AI", "AJ", "AG", "8", "j");

    /// RFQReqID (644), the list's id on a PER_LINE invitation.
    static final int RFQ_REQ_ID = 644;
    /// QuoteStatus (297).
    static final int QUOTE_STATUS = 297;
    /// QuoteRequestRejectReason (658).
    static final int REJECT_REASON = 658;

    /// A line of a list: its instrument, the requester's side (`'1'` buy, `'2'` sell) and quantity.
    ///
    /// @param symbol the instrument
    /// @param side the side
    /// @param qty the quantity
    record Line(String symbol, char side, long qty) { }

    /// A QuoteRequest of `lines`, encoded with the standard FIX 4.4 dictionary.
    static QuoteRequestEncoder list(final String quoteReqId, final Line... lines) {
        QuoteRequestEncoder request = new QuoteRequestEncoder();
        request.quoteReqID(quoteReqId);
        QuoteRequestEncoder.RelatedSymGroupEncoder entry = request.relatedSymGroup(lines.length);
        for (int i = 0; i < lines.length; i++) {
            entry.instrument().symbol(lines[i].symbol());
            entry.side(lines[i].side());
            entry.orderQtyData().orderQty(lines[i].qty(), 0);
            entry.quoteType(1);
            if (i < lines.length - 1) {
                entry = entry.next();
            }
        }
        return request;
    }

    /// A tradeable Quote on a line, its QuoteReqID the line's id (PER_LINE) or the list's (WHOLE_LIST).
    static QuoteEncoder lineQuote(final String quoteReqId, final String symbol, final String quoteId,
                                  final long bid, final long offer, final long qty) {
        QuoteEncoder quote = new QuoteEncoder();
        quote.quoteReqID(quoteReqId);
        quote.quoteID(quoteId);
        quote.instrument().symbol(symbol);
        quote.bidPx(bid, 0);
        quote.offerPx(offer, 0);
        quote.bidSize(qty, 0);
        quote.offerSize(qty, 0);
        quote.orderQtyData().orderQty(qty, 0);
        quote.quoteType(1);
        return quote;
    }

    /// A dealer's pass on the lines named, its QuoteReqID the line's id or the list's.
    static QuoteRequestRejectEncoder linePass(final String quoteReqId, final String... symbols) {
        QuoteRequestRejectEncoder pass = new QuoteRequestRejectEncoder();
        pass.quoteReqID(quoteReqId);
        pass.quoteRequestRejectReason(10);
        QuoteRequestRejectEncoder.RelatedSymGroupEncoder entry = pass.relatedSymGroup(symbols.length);
        for (int i = 0; i < symbols.length; i++) {
            entry.instrument().symbol(symbols[i]);
            if (i < symbols.length - 1) {
                entry = entry.next();
            }
        }
        return pass;
    }

    /// The requester's hit or lift of the venue's QuoteID, by the QuoteID alone.
    static QuoteResponseEncoder accept(final String respId, final String venueQuote, final String symbol,
                                       final char side, final long qty) {
        QuoteResponseEncoder hit = new QuoteResponseEncoder();
        hit.quoteRespID(respId);
        hit.quoteID(venueQuote);
        hit.quoteRespType(1);
        hit.instrument().symbol(symbol);
        hit.side(side);
        hit.orderQtyData().orderQty(qty, 0);
        return hit;
    }

    /// The requester's acknowledgement of the line on `symbol` (QuoteStatus 0), carrying the line's id.
    static FixView awaitLineTaken(final String quoteReqId, final String symbol) {
        return awaitLine(requester, "AI", quoteReqId, symbol, "0");
    }

    /// The first message of `type` to `c` naming `quoteReqId` and the instrument `symbol`, with the
    /// QuoteStatus `status` where given.
    static FixView awaitLine(final ArtioFixTestClient c, final String type, final String quoteReqId,
                             final String symbol, final @Nullable String status) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : c.capturedMessages()) {
                if (type.equals(m.msgType()) && m.isSetField(FixTags.QUOTE_REQ_ID)
                        && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))
                        && m.isSetField(FixTags.SYMBOL) && symbol.equals(m.getString(FixTags.SYMBOL))
                        && (status == null || m.isSetField(QUOTE_STATUS) && status.equals(m.getString(QUOTE_STATUS)))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no " + type + " to " + c.senderCompId() + " naming " + quoteReqId + " on " + symbol
                + (status != null ? " with 297=" + status : ""));
    }

    /// The invitation to `c` on `symbol` (a PER_LINE QuoteRequest of one entry).
    static FixView awaitInvitation(final ArtioFixTestClient c, final String symbol) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : c.capturedMessages()) {
                if ("R".equals(m.msgType()) && m.getAll(FixTags.SYMBOL).contains(symbol)) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no invitation to " + c.senderCompId() + " on " + symbol);
    }

    /// The venue's QuoteID of the quote shown to the requester on `symbol`.
    static String awaitShown(final String quoteReqId, final String symbol) {
        return awaitLine(requester, "S", quoteReqId, symbol, null).getString(FixTags.QUOTE_ID);
    }

    /// No message of `type` naming `quoteReqId` reaches `c` within `millis`.
    static void assertNone(final ArtioFixTestClient c, final String type, final String quoteReqId, final long millis) {
        LockSupport.parkNanos(millis * 1_000_000L);
        for (final FixView m : c.capturedMessages()) {
            if (type.equals(m.msgType()) && m.isSetField(FixTags.QUOTE_REQ_ID)
                    && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))) {
                throw new AssertionError("unexpected " + type + " to " + c.senderCompId() + " naming " + quoteReqId);
            }
        }
    }

    /// Every message of `type` to `c` naming `quoteReqId`.
    static List<FixView> all(final ArtioFixTestClient c, final String type, final String quoteReqId) {
        List<FixView> found = new ArrayList<>();
        for (final FixView m : c.capturedMessages()) {
            if (type.equals(m.msgType()) && m.isSetField(FixTags.QUOTE_REQ_ID)
                    && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))) {
                found.add(m);
            }
        }
        return found;
    }

    /// Every RFQ message the venue sent the three clients is in the standard FIX 4.4 dictionary.
    static void assertEveryRfqMessageIsStandard() {
        List<String> found = new ArrayList<>();
        for (final ArtioFixTestClient c : List.of(requester, dealer, otherDealer())) {
            for (final FixView m : c.capturedMessages()) {
                if (RFQ_MESSAGES.contains(m.msgType())) {
                    StandardFix44.dictionary().problems(m).forEach(p -> found.add(c.senderCompId() + " "
                            + m.msgType() + ": " + p));
                }
            }
        }
        assertThat(found).as("RFQ messages outside the standard FIX 4.4 dictionary").isEmpty();
    }

    /// ExpireTime as bytes, for an encoder.
    static byte[] ascii(final String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
