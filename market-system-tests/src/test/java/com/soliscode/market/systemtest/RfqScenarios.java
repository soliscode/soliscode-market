/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteCancelBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0305 (RQ-5): Feature 011's six end-to-end scenarios, deferred until the RFQ wiring existed
/// (Phase 9), as checks of message content over the FIX wire. Each topology's test class runs them
/// with its own clients; the min-dealer scenario lives in the min-dealer window tests.
final class RfqScenarios {

    private RfqScenarios() { }

    /// Happy path: the dealer is invited with a QuoteRequest it can price, the requester is shown
    /// its quote under the venue's QuoteID and lifts it, and both get complete fills.
    static void happyPath(final ArtioFixTestClient requester, final ArtioFixTestClient dealer,
                          final String symbol, final Duration timeout) {
        String quoteReqId = id("HP");
        requester.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol(symbol).side('1')
                .orderQty(100).build());
        assertThat(requester.awaitQuoteStatus(quoteReqId, "0", timeout).isSetField(126)).as("ExpireTime").isTrue();
        FixView invitation = invitation(dealer, symbol, timeout);
        assertThat(invitation.getString(54)).isEqualTo("1");
        assertThat(invitation.getString(38)).isEqualTo("100");
        assertThat(invitation.isSetField(126)).as("ExpireTime").isTrue();
        String venueRfq = invitation.getString(FixTags.QUOTE_REQ_ID);
        assertThat(venueRfq).startsWith("R");

        String own = id("Q");
        dealer.send(quote(venueRfq, symbol, own, "15"));
        assertThat(awaitWith(dealer, "AI", FixTags.QUOTE_ID, own, timeout).getString(297)).isEqualTo("0");
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "15", timeout);
        assertThat(shown).startsWith("Q");

        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(shown).quoteRespType(1).build());
        FixView fill = awaitWith(requester, "8", FixTags.CL_ORD_ID, respId, timeout);
        assertThat(fill.getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertThat(fill.getString(FixTags.LAST_PX)).isEqualTo("15");
        assertThat(fill.getString(32)).isEqualTo("100");
        assertThat(fill.getString(40)).isEqualTo("D");
        assertThat(fill.getString(FixTags.SYMBOL)).isEqualTo(symbol);
        FixView dealerFill = awaitWith(dealer, "8", FixTags.CL_ORD_ID, own, timeout);
        assertThat(dealerFill.getString(54)).as("the dealer sells").isEqualTo("2");
        assertThat(dealerFill.getString(FixTags.LAST_PX)).isEqualTo("15");
    }

    /// Cancellation by the initiator: the requester's QuoteCancel is refused (ADR 047: the
    /// QuoteCancel is the dealer's); its pass ends the RFQ, the requester told 297=4 and the dealer,
    /// which had not quoted, QuoteStatusReport 297=4 (T-0351), and a later quote is refused.
    static void cancellationByInitiator(final ArtioFixTestClient requester, final ArtioFixTestClient dealer,
                                        final String symbol, final Duration timeout) {
        String quoteReqId = id("CX");
        requester.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol(symbol).side('1')
                .orderQty(100).build());
        String venueRfq = invitation(dealer, symbol, timeout).getString(FixTags.QUOTE_REQ_ID);

        requester.send(ArtioQuoteCancelBuilder.create().quoteReqId(quoteReqId).build());
        assertThat(awaitWith(requester, "j", 372, "Z", timeout).getString(380)).as("Not Authorized").isEqualTo("6");

        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(id("P")).quoteReqId(quoteReqId)
                .quoteRespType(6).build());
        assertThat(requester.awaitQuoteStatus(quoteReqId, "4", timeout).getString(FixTags.TEXT))
                .isEqualTo("The requester passed");
        FixView told = awaitWith(dealer, "AI", FixTags.QUOTE_REQ_ID, venueRfq, timeout);
        assertThat(told.getString(297)).as("Canceled All: the requester passed").isEqualTo("4");
        assertThat(told.getString(FixTags.QUOTE_ID)).as("the RFQ's id").isEqualTo(venueRfq);

        String late = id("L");
        dealer.send(quote(venueRfq, symbol, late, "15"));
        assertThat(awaitWith(dealer, "AI", FixTags.QUOTE_ID, late, timeout).getString(297)).isEqualTo("5");
    }

    /// Timeout with no responses: quoting closes with no quote; the requester and the dealer are
    /// each told 297=7, the QuoteID the RFQ's id (T-0351: FIX 4.4 requires one).
    static void timeoutWithNoResponses(final ArtioFixTestClient requester, final ArtioFixTestClient dealer,
                                       final String symbol, final Duration timeout) {
        String quoteReqId = id("TO");
        requester.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol(symbol).side('1')
                .orderQty(100).build());
        String venueRfq = invitation(dealer, symbol, timeout).getString(FixTags.QUOTE_REQ_ID);

        FixView ended = requester.awaitQuoteStatus(quoteReqId, "7", timeout);
        assertThat(ended.getString(FixTags.QUOTE_ID)).as("about the whole RFQ").isEqualTo(venueRfq);
        assertThat(ended.getString(FixTags.TEXT)).isEqualTo("No tradeable quotes received");
        FixView told = awaitWith(dealer, "AI", FixTags.QUOTE_REQ_ID, venueRfq, timeout);
        assertThat(told.getString(297)).as("Expired").isEqualTo("7");
        assertThat(told.getString(FixTags.QUOTE_ID)).isEqualTo(venueRfq);
    }

    /// Anonymization (ANONYMOUS, the default): no message to the requester names the dealer, and
    /// no message to the dealer names the requester.
    static void anonymization(final ArtioFixTestClient requester, final String requesterCompId,
                              final ArtioFixTestClient dealer, final String dealerCompId,
                              final String symbol, final Duration timeout) {
        requester.clearCaptured();
        dealer.clearCaptured();
        String quoteReqId = id("AN");
        requester.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol(symbol).side('1')
                .orderQty(100).build());
        String venueRfq = invitation(dealer, symbol, timeout).getString(FixTags.QUOTE_REQ_ID);
        String own = id("Q");
        dealer.send(quote(venueRfq, symbol, own, "15"));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "15", timeout);
        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(shown).quoteRespType(1).build());
        awaitWith(requester, "8", FixTags.CL_ORD_ID, respId, timeout);
        awaitWith(dealer, "8", FixTags.CL_ORD_ID, own, timeout);

        assertThat(requester.capturedMessages()).as("no PartyID of the dealer's").noneMatch(m -> m.isSetField(448));
        for (final FixView m : requester.capturedMessages()) {
            assertThat(new String(((ArtioFixView) m).bytes())).as("to the requester, 35=" + m.msgType())
                    .doesNotContain(dealerCompId).doesNotContain(own);
        }
        assertThat(dealer.capturedMessages()).as("no PartyID of the requester's").noneMatch(m -> m.isSetField(448));
        for (final FixView m : dealer.capturedMessages()) {
            assertThat(new String(((ArtioFixView) m).bytes())).as("to the dealer, 35=" + m.msgType())
                    .doesNotContain(requesterCompId).doesNotContain(quoteReqId);
        }
    }

    /// Done away: when the RFQ trades, the other dealer is told with QuoteResponse 5, naming its
    /// own quote; the winner gets its fill and no such notice.
    static void doneAway(final ArtioFixTestClient requester, final ArtioFixTestClient winner,
                         final ArtioFixTestClient loser, final String symbol, final Duration timeout) {
        String quoteReqId = id("DA");
        requester.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol(symbol).side('1')
                .orderQty(100).build());
        String venueRfq = invitation(winner, symbol, timeout).getString(FixTags.QUOTE_REQ_ID);
        invitation(loser, symbol, timeout);
        String winning = id("W");
        String losing = id("L");
        winner.send(quote(venueRfq, symbol, winning, "15"));
        loser.send(quote(venueRfq, symbol, losing, "20"));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "15", timeout);
        requester.awaitPresentedQuoteId(quoteReqId, "20", timeout);

        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(shown).quoteRespType(1).build());
        awaitWith(requester, "8", FixTags.CL_ORD_ID, respId, timeout);
        awaitWith(winner, "8", FixTags.CL_ORD_ID, winning, timeout);

        // T-0351: a QuoteResponse names the dealer's quote, by its own QuoteID; FIX 4.4 has no 131 on it.
        FixView doneAway = awaitWith(loser, "AJ", FixTags.QUOTE_ID, losing, timeout);
        assertThat(doneAway.getString(694)).as("Done Away").isEqualTo("5");
        assertThat(doneAway.isSetField(FixTags.QUOTE_REQ_ID)).isFalse();
        LockSupport.parkNanos(Duration.ofMillis(300).toNanos());
        assertThat(winner.capturedMessages()).as("the winner is not told it was done away")
                .noneMatch(m -> "AJ".equals(m.msgType()) && winning.equals(m.getString(FixTags.QUOTE_ID)));
    }

    /// AC-RFQ-58: with `selection-timeout-seconds: 0` (the default) the requester may hold presented
    /// quotes as long as it likes: after `hold`, longer than any timeout the venue used to arm, the
    /// RFQ has not ended and its quote can be accepted.
    static void noSelectionTimeout(final ArtioFixTestClient requester, final ArtioFixTestClient dealer,
                                   final String symbol, final Duration hold, final Duration timeout) {
        String quoteReqId = id("NS");
        requester.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol(symbol).side('1')
                .orderQty(100).build());
        String venueRfq = invitation(dealer, symbol, timeout).getString(FixTags.QUOTE_REQ_ID);
        String own = id("Q");
        dealer.send(quote(venueRfq, symbol, own, "15"));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "15", timeout);

        LockSupport.parkNanos(hold.toNanos());
        assertThat(requester.capturedMessages()).as("the RFQ has not ended").noneMatch(m -> "AI".equals(m.msgType())
                && m.isSetField(FixTags.QUOTE_REQ_ID) && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))
                && !"0".equals(m.getString(297)));

        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(shown).quoteRespType(1).build());
        assertThat(awaitWith(requester, "8", FixTags.CL_ORD_ID, respId, timeout).getString(FixTags.EXEC_TYPE))
                .isEqualTo("F");
    }

    /// The newest invitation (35=R) on `symbol` the dealer has.
    static FixView invitation(final ArtioFixTestClient dealer, final String symbol, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            FixView last = null;
            for (final FixView m : dealer.capturedMessages()) {
                if ("R".equals(m.msgType()) && symbol.equals(m.getString(FixTags.SYMBOL))) {
                    last = m;
                }
            }
            if (last != null) {
                return last;
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no invitation on " + symbol);
    }

    /// The first message of `type` whose `tag` is `value` (any value when `null`).
    static FixView awaitWith(final ArtioFixTestClient c, final String type, final int tag,
                             final @Nullable String value, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : c.capturedMessages()) {
                if (type.equals(m.msgType()) && m.isSetField(tag)
                        && (value == null || value.equals(m.getString(tag)))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no " + type + " with " + tag + "=" + value);
    }

    private static com.soliscode.market.session.artiogen.builder.QuoteEncoder quote(final String venueRfq,
            final String symbol, final String quoteId, final String offer) {
        return ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(quoteId).symbol(symbol)
                .bidPx("10").offerPx(offer).orderQty(100).quoteType(1).build();
    }

    private static String id(final String prefix) {
        return prefix + UUID.randomUUID().toString().substring(0, 8);
    }
}
