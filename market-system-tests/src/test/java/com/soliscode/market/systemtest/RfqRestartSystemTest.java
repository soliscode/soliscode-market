/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionRecords;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.audit.FileBestExecutionRecords;
import com.soliscode.market.cluster.RfqClusterTransport;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.ResumingOrderEntryClient.Message;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteResponseEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteStatusRequestEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0306 (ADR 048) over the FIX wire: RFQ across a restart of a venue with persistence (Topology B,
/// the `restart-test` venue with RFQ on). Every message the clients send is encoded with the standard
/// FIX 4.4 dictionary. Both clients' FIX sessions continue across the restart (their numbers are
/// kept, `market.persistence.session-path`), as an exchange's do within a trading day.
///
/// - **ExecIDs stable**: an RFQ trades; after the restart a resend of the fills gives the same
///   ExecIDs, both legs carry one trade id (SecondaryExecID 527), and a second RFQ gets a new RFQ
///   id and ExecIDs that no earlier report had.
/// - **An open RFQ at the restart** (`market.rfq.restart.open-rfqs` END, the default): the RFQ engine
///   stops before it hears of the clients' disconnects, as in a crash, with an RFQ quoted and open. At
///   the restart it is ended (T-0614: "Requester disconnected", the gateway's sessions ended with it): the
///   requester receives QuoteStatusReport 297=6 under
///   its own QuoteReqID, and the dealer the RFQ's end, by resend at logon; a QuoteStatusRequest
///   reports it; the next RFQ has a new id.
/// - **REBUILD** (ADR 065): the RFQ open at the restart goes on, and trades under its own id.
@Tag("system")
class RfqRestartSystemTest {

    /// T-0614 (ADR 066, section 5): under END a gateway's restart ends its requesters' RFQs by the disconnect rule
    /// (DC-1), where the venue's restart ended them "Venue restarted".
    private static final String ENDED_AT_RESTART = "Requester disconnected";

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final int EXEC_ID = 17;
    private static final String VENUE = "RCMARKET";
    private static final String REQUESTER = "ARTIORCCLIENT1";
    private static final String DEALER = "ARTIORCCLIENT2";
    /// ADR 065: the open RFQs go on across a restart.
    private static final String REBUILD = "--market.rfq.restart.open-rfqs=REBUILD";
    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(4) + TimeUnit.MILLISECONDS.toNanos(300);

    @Test
    @DisplayName("an rfq trades exec ids are stable across a restart and no later report reuses one")
    void anRfqTradesExecIdsAreStableAcrossARestartAndNoLaterReportReusesOne() throws Exception {
        Path dir = Files.createTempDirectory("rfq-restart-trade-");
        ResumingOrderEntryClient requester = new ResumingOrderEntryClient(REQUESTER, VENUE);
        ResumingOrderEntryClient dealer = new ResumingOrderEntryClient(DEALER, VENUE);
        Fill requesterFill;
        Fill dealerFill;
        String firstRfq;

        ConfigurableApplicationContext ctx1 = start(dir);
        int port1 = port(ctx1);
        try {
            logOn(ctx1, port1, requester, dealer, true);
            firstRfq = openAndQuote(requester, dealer, "QR-" + id(), "DQ-" + id());
            String hitId = "HIT-" + id();
            hit(requester, hitId, presentedQuote(requester, firstRfq));
            requesterFill = fill(requester, hitId);
            dealerFill = fill(dealer, null);
            assertThat(requesterFill.tradeId()).as("one trade id on both legs")
                    .isNotEmpty().isEqualTo(dealerFill.tradeId());
            assertThat(requesterFill.execId()).isNotEqualTo(dealerFill.execId());
            requester.logout();
            dealer.logout();
        } finally {
            ctx1.close();
        }

        ConfigurableApplicationContext ctx2 = start(dir);
        int port2 = port(ctx2);
        try {
            logOn(ctx2, port2, requester, dealer, false);
            // Ask for every message again: the fills come back as they were sent.
            int requesterSeen = requester.messages().size();
            requester.sequenceNumbers(requester.nextOutbound(), 1);
            requester.logout();
            assertThat(requester.reconnect("localhost", port2, TIMEOUT)).isTrue();
            Message resent = requester.awaitMessage(m -> m.possDup() && "8".equals(m.msgType())
                    && requesterFill.execId().equals(field(m, EXEC_ID)), TIMEOUT);
            assertThat(resent).as("the fill, resent with its ExecID").isNotNull();
            assertThat(resent.view().getString(527)).isEqualTo(requesterFill.tradeId());
            assertThat(requester.messages().size()).isGreaterThan(requesterSeen);

            String secondRfq = openAndQuote(requester, dealer, "QR-" + id(), "DQ-" + id());
            assertThat(number(secondRfq)).as("the RFQ id continues").isGreaterThan(number(firstRfq));
            String hitId = "HIT-" + id();
            hit(requester, hitId, presentedQuote(requester, secondRfq));
            Fill second = fill(requester, hitId);
            Fill secondDealer = fill(dealer, null, dealerFill.execId());

            Set<String> earlier = Set.of(requesterFill.execId(), dealerFill.execId());
            assertThat(Set.of(second.execId(), secondDealer.execId())).doesNotContainAnyElementsOf(earlier);
            assertThat(second.tradeId()).isEqualTo(secondDealer.tradeId())
                    .isNotEqualTo(requesterFill.tradeId());
            assertThat(second.orderId()).isEqualTo(secondRfq + "-1");
            assertThat(requester.unmarkedRepeats()).as("no ExecID twice unmarked").isEmpty();
            assertThat(dealer.unmarkedRepeats()).isEmpty();
        } finally {
            requester.close();
            dealer.close();
            ctx2.close();
        }
    }

    @Test
    @DisplayName("an rfq open at a restart is ended and the requester and the dealer are told")
    void anRfqOpenAtARestartIsEndedAndTheRequesterAndTheDealerAreTold() throws Exception {
        Path dir = Files.createTempDirectory("rfq-restart-open-");
        ResumingOrderEntryClient requester = new ResumingOrderEntryClient(REQUESTER, VENUE);
        ResumingOrderEntryClient dealer = new ResumingOrderEntryClient(DEALER, VENUE);
        String quoteReqId = "QR-" + id();
        String dealerQuote = "DQ-" + id();
        String venueRfq;

        ConfigurableApplicationContext ctx1 = start(dir);
        int port1 = port(ctx1);
        try {
            logOn(ctx1, port1, requester, dealer, true);
            venueRfq = openAndQuote(requester, dealer, quoteReqId, dealerQuote);
            stopEngine(ctx1); // as in a crash: before it hears of the disconnects, the RFQ open
        } finally {
            requester.close();
            dealer.close();
            ctx1.close();
        }

        ConfigurableApplicationContext ctx2 = start(dir);
        int port2 = port(ctx2);
        try {
            logOn(ctx2, port2, requester, dealer, false);

            Message ended = requester.awaitMessage(m -> "AI".equals(m.msgType())
                    && quoteReqId.equals(field(m, FixTags.QUOTE_REQ_ID))
                    && "6".equals(field(m, 297)), TIMEOUT);
            assertThat(ended).as("the requester is told its RFQ ended").isNotNull();
            assertThat(ended.view().getString(FixTags.QUOTE_ID)).as("the RFQ's id").isEqualTo(venueRfq);
            assertThat(ended.view().getString(FixTags.TEXT)).isEqualTo(ENDED_AT_RESTART);
            assertThat(ended.view().getString(FixTags.SYMBOL)).as("T-0355: the instrument's Symbol").isEqualTo("AAPL");
            assertThat(ended.possDup()).as("by its resend at logon").isTrue();

            // T-0614: the disconnect rule's notice (DC-1, AC-RFQ-59: QuoteResponse 694=6), where the venue's restart
            // sent a QuoteStatusReport 297=6.
            Message dealerTold = dealer.awaitMessage(m -> ("AI".equals(m.msgType()) && "6".equals(field(m, 297))
                    || "AJ".equals(m.msgType()) && "6".equals(field(m, 694)))
                    && (venueRfq.equals(field(m, FixTags.QUOTE_REQ_ID)) || venueRfq.equals(field(m, FixTags.QUOTE_ID))
                        || dealerQuote.equals(field(m, FixTags.QUOTE_ID))), TIMEOUT);
            assertThat(dealerTold).as("the dealer is told the RFQ ended").isNotNull();
            assertThat(dealerTold.view().getString(FixTags.TEXT)).isEqualTo(ENDED_AT_RESTART);

            // A QuoteStatusRequest on the new logon reports it too.
            String statusReqId = "SR-" + id();
            QuoteStatusRequestEncoder ask = new QuoteStatusRequestEncoder();
            ask.quoteStatusReqID(statusReqId);
            ask.quoteID(venueRfq);
            ask.instrument().symbol("AAPL");
            requester.send(ask);
            Message answer = requester.awaitMessage(m -> "AI".equals(m.msgType())
                    && statusReqId.equals(field(m, 649)), TIMEOUT);
            assertThat(answer).isNotNull();
            assertThat(answer.view().getString(297)).isEqualTo("6");
            assertThat(answer.view().getString(FixTags.QUOTE_REQ_ID)).isEqualTo(quoteReqId);
            assertThat(answer.view().getString(FixTags.TEXT)).isEqualTo(ENDED_AT_RESTART);

            // T-0309 (Rule BX-7): its best-execution record, made at the start. ADR 065 (section 5): the start
            // replays the command log, so the engine holds the whole RFQ and the record is complete.
            RfqBestExecution partial = awaitRecord(new FileBestExecutionRecords(dir.resolve("eod").resolve("audit")),
                    number(venueRfq));
            // T-0614: ended by the disconnect rule at the gateway's restart, not by a venue restart.
            assertThat(partial.outcome()).isEqualTo(RfqBestExecutionView.OUTCOME_ENDED_BY_VENUE);
            assertThat(partial.incomplete()).isFalse();
            assertThat(partial.endText()).isEqualTo(ENDED_AT_RESTART);
            assertThat(partial.dealersAsked()).isEqualTo(1);
            assertThat(partial.openTimeMs()).as("the open time, from REQUEST_ACCEPTED").isPositive();
            assertThat(partial.quotes()).as("the dealer's quote, replayed").hasSize(1);

            String next = openAndQuote(requester, dealer, "QR-" + id(), "DQ-" + id());
            assertThat(number(next)).as("a new RFQ id").isGreaterThan(number(venueRfq));
            assertThat(requester.sequenceErrors()).isZero();
            assertThat(dealer.sequenceErrors()).isZero();
        } finally {
            requester.close();
            dealer.close();
            ctx2.close();
        }
    }

    /// ADR 065 (T-0310, section 5): under `market.rfq.restart.open-rfqs` REBUILD the start replays the RFQ
    /// command log and the RFQs open go on. The engine stops as in a crash with an RFQ quoted and its window
    /// open; the window's deadline, past by the time the venue is up again, fires at once; the dealer's quote,
    /// kept (no disconnect rule is applied at a restart), is shown to the requester, who hits it and trades
    /// under the RFQ's own id. Nothing is ended at the restart, and the ids go on: the next RFQ's is new.
    @Test
    @DisplayName("under rebuild an rfq open at a restart goes on and trades under its own id")
    void underRebuildAnRfqOpenAtARestartGoesOnAndTradesUnderItsOwnId() throws Exception {
        Path dir = Files.createTempDirectory("rfq-restart-rebuild-");
        ResumingOrderEntryClient requester = new ResumingOrderEntryClient(REQUESTER, VENUE);
        ResumingOrderEntryClient dealer = new ResumingOrderEntryClient(DEALER, VENUE);
        String quoteReqId = "QR-" + id();
        String venueRfq;

        ConfigurableApplicationContext ctx1 = start(dir, REBUILD);
        int port1 = port(ctx1);
        try {
            logOn(ctx1, port1, requester, dealer, true);
            venueRfq = openAndQuote(requester, dealer, quoteReqId, "DQ-" + id());
            stopEngine(ctx1); // as in a crash: before it hears of the disconnects, the RFQ open
        } finally {
            requester.close();
            dealer.close();
            ctx1.close();
        }

        ConfigurableApplicationContext ctx2 = start(dir, REBUILD);
        int port2 = port(ctx2);
        try {
            logOn(ctx2, port2, requester, dealer, false);
            String shown = presentedQuote(requester, venueRfq);
            String hitId = "HIT-" + id();
            hit(requester, hitId, shown);
            Fill requesterFill = fill(requester, hitId);
            Fill dealerFill = fill(dealer, null);
            assertThat(requesterFill.orderId()).as("the RFQ traded under its own id").isEqualTo(venueRfq + "-1");
            assertThat(requesterFill.tradeId()).as("one trade id on both legs").isEqualTo(dealerFill.tradeId());
            assertThat(requester.messages()).as("nothing ended at the restart")
                    .noneMatch(RfqRestartSystemTest::endedAtRestart);
            assertThat(dealer.messages()).noneMatch(RfqRestartSystemTest::endedAtRestart);

            String next = openAndQuote(requester, dealer, "QR-" + id(), "DQ-" + id());
            assertThat(number(next)).as("a new RFQ id").isGreaterThan(number(venueRfq));
            assertThat(requester.unmarkedRepeats()).as("no ExecID twice unmarked").isEmpty();
            assertThat(dealer.unmarkedRepeats()).isEmpty();
            assertThat(requester.sequenceErrors()).isZero();
            assertThat(dealer.sequenceErrors()).isZero();
        } finally {
            requester.close();
            dealer.close();
            ctx2.close();
        }
    }

    /// T-0355 (RQ-21): a list whose dealers were invited with one QuoteRequest (`WHOLE_LIST`) is open at a
    /// restart: each line ends ("Requester disconnected", T-0614); the requester is told line by line under its own
    /// QuoteReqID, and the dealer under the list's id: ADR 065, the journal's grouped invitations give the mode.
    @Test
    @DisplayName("a whole list open at a restart ends line by line and the dealer is told under the lists id")
    void aWholeListOpenAtARestartEndsLineByLineAndTheDealerIsToldUnderTheListsId() throws Exception {
        Path dir = Files.createTempDirectory("rfq-restart-list-");
        ResumingOrderEntryClient requester = new ResumingOrderEntryClient(REQUESTER, VENUE);
        ResumingOrderEntryClient dealer = new ResumingOrderEntryClient(DEALER, VENUE);
        String quoteReqId = "QL-" + id();
        String listId;
        String lineAapl;
        String lineMsft;

        // A WHOLE_LIST invitation of 50 lines would not fit the 16 KB session buffer: start-up refuses it.
        ConfigurableApplicationContext ctx1 = start(dir, "--market.rfq.list.invitation=WHOLE_LIST",
                "--market.rfq.list.max-lines=10");
        int port1 = port(ctx1);
        try {
            logOn(ctx1, port1, requester, dealer, true);
            QuoteRequestEncoder request = new QuoteRequestEncoder();
            request.quoteReqID(quoteReqId);
            QuoteRequestEncoder.RelatedSymGroupEncoder line = request.relatedSymGroup(2);
            line.instrument().symbol("AAPL");
            line.side('1');
            line.orderQtyData().orderQty(100L, 0);
            line = line.next();
            line.instrument().symbol("MSFT");
            line.side('2');
            line.orderQtyData().orderQty(200L, 0);
            requester.send(request);
            lineAapl = lineAck(requester, quoteReqId, "AAPL", "0").view().getString(FixTags.QUOTE_ID);
            lineMsft = lineAck(requester, quoteReqId, "MSFT", "0").view().getString(FixTags.QUOTE_ID);
            Message invitation = dealer.awaitMessage(m -> "R".equals(m.msgType())
                    && field(m, FixTags.QUOTE_REQ_ID).startsWith("L"), TIMEOUT);
            assertThat(invitation).as("one invitation to the list").isNotNull();
            assertThat(invitation.view().getAll(FixTags.SYMBOL)).containsExactly("AAPL", "MSFT");
            listId = invitation.view().getString(FixTags.QUOTE_REQ_ID);
            stopEngine(ctx1); // as in a crash: the list open
        } finally {
            requester.close();
            dealer.close();
            ctx1.close();
        }

        // Started again under PER_LINE: the dealer is still told under the list's id, the mode the
        // list was opened under.
        ConfigurableApplicationContext ctx2 = start(dir);
        int port2 = port(ctx2);
        try {
            logOn(ctx2, port2, requester, dealer, false);
            for (final String[] l : new String[][] {{"AAPL", lineAapl}, {"MSFT", lineMsft}}) {
                Message ended = lineAck(requester, quoteReqId, l[0], "6");
                assertThat(ended.view().getString(FixTags.QUOTE_ID)).as("the line's id").isEqualTo(l[1]);
                assertThat(ended.view().getString(FixTags.TEXT)).isEqualTo(ENDED_AT_RESTART);
                Message told = dealer.awaitMessage(m -> "AI".equals(m.msgType())
                        && listId.equals(field(m, FixTags.QUOTE_REQ_ID)) && l[1].equals(field(m, FixTags.QUOTE_ID))
                        && "6".equals(field(m, 297)), TIMEOUT);
                assertThat(told).as("the dealer is told about " + l[0] + " under the list's id").isNotNull();
                assertThat(told.view().getString(FixTags.TEXT)).isEqualTo(ENDED_AT_RESTART);
            }
            assertThat(requester.sequenceErrors()).isZero();
            assertThat(dealer.sequenceErrors()).isZero();
        } finally {
            requester.close();
            dealer.close();
            ctx2.close();
        }
    }

    // --- helpers ---

    private static boolean endedAtRestart(final Message m) {
        String text = field(m, FixTags.TEXT);
        return ENDED_AT_RESTART.equals(text) || "Venue restarted".equals(text);
    }

    /// As in a crash: the gateway stops sending to RFQ's cluster (T-0614, ADR 066), so RFQ hears of nothing more:
    /// not of the disconnects that the context's close makes.
    private static void stopEngine(final ConfigurableApplicationContext ctx) {
        ctx.getBean(RfqClusterTransport.class).close();
    }

    /// The requester's QuoteStatusReport naming its QuoteReqID and the line's instrument, with `status`.
    private static Message lineAck(final ResumingOrderEntryClient requester, final String quoteReqId,
                                   final String symbol, final String status) {
        Message m = requester.awaitMessage(x -> "AI".equals(x.msgType())
                && quoteReqId.equals(field(x, FixTags.QUOTE_REQ_ID)) && symbol.equals(field(x, FixTags.SYMBOL))
                && status.equals(field(x, 297)), TIMEOUT);
        assertThat(m).as("297=" + status + " on " + symbol + "; got " + requester.messages().stream()
                .map(x -> x.msgType() + "/" + field(x, FixTags.QUOTE_REQ_ID) + "/" + field(x, FixTags.SYMBOL) + "/"
                        + field(x, 297) + "/" + field(x, FixTags.TEXT)).collect(Collectors.toList())).isNotNull();
        return m;
    }

    private record Fill(String execId, String orderId, String tradeId) { }

    /// A field of a message, or `""` when it has none.
    private static String field(final Message m, final int tag) {
        return m.view().isSetField(tag) ? m.view().getString(tag) : "";
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static RfqBestExecution awaitRecord(final RfqBestExecutionRecords records, final long rfqId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        Optional<RfqBestExecution> found = records.find(rfqId);
        while (found.isEmpty() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            found = records.find(rfqId);
        }
        assertThat(found).as("the record of R%s", rfqId).isPresent();
        return found.orElseThrow();
    }

    private static long number(final String venueRfq) {
        return Long.parseLong(venueRfq.substring(1));
    }

    private static ConfigurableApplicationContext start(final Path dir, final String... settings) {
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + SharedPortAllocator.allocate(),
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + dir + "/commands",
                "--market.persistence.event-log-path=" + dir + "/events",
                "--market.persistence.snapshot-path=" + dir + "/snapshots",
                "--market.persistence.session-path=" + dir + "/sessions",
                "--market.persistence.enabled=true",
                "--market.eod.output-dir=" + dir + "/eod"));
        args.addAll(List.of(settings));
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test", "restart-test-rfq")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
        ctx.getBean(MarketStateManager.class).open();
        return ctx;
    }

    private static int port(final ConfigurableApplicationContext ctx) {
        return Integer.parseInt(ctx.getEnvironment().getRequiredProperty("market.order-entry.port"));
    }

    private static void logOn(final ConfigurableApplicationContext ctx, final int port,
                              final ResumingOrderEntryClient requester, final ResumingOrderEntryClient dealer,
                              final boolean fresh) {
        for (final ResumingOrderEntryClient c : List.of(dealer, requester)) {
            boolean on = fresh ? c.connect("localhost", port, true, TIMEOUT) : c.reconnect("localhost", port, TIMEOUT);
            assertThat(on).as(c + " logs on").isTrue();
        }
        // The dealer is invited only once the engine knows it is logged on.
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));
    }

    /// Opens an RFQ for 100 AAPL, quoted by the dealer; returns the venue's RFQ id.
    private static String openAndQuote(final ResumingOrderEntryClient requester,
                                       final ResumingOrderEntryClient dealer, final String quoteReqId,
                                       final String dealerQuote) {
        int invitationsBefore = (int) dealer.messages().stream().filter(m -> "R".equals(m.msgType())).count();
        QuoteRequestEncoder request = new QuoteRequestEncoder();
        request.quoteReqID(quoteReqId);
        QuoteRequestEncoder.RelatedSymGroupEncoder sym = request.relatedSymGroup(1);
        sym.instrument().symbol("AAPL");
        sym.side('1');
        sym.orderQtyData().orderQty(100L, 0);
        requester.send(request);

        Message ack = requester.awaitMessage(m -> "AI".equals(m.msgType())
                && quoteReqId.equals(field(m, FixTags.QUOTE_REQ_ID))
                && "0".equals(field(m, 297)), TIMEOUT);
        assertThat(ack).as("the RFQ is accepted").isNotNull();
        String venueRfq = ack.view().getString(FixTags.QUOTE_ID);
        Message invitation = dealer.awaitMessage(m -> "R".equals(m.msgType())
                && venueRfq.equals(field(m, FixTags.QUOTE_REQ_ID)), TIMEOUT);
        assertThat(invitation).as("the dealer is invited (" + invitationsBefore + " before)").isNotNull();

        QuoteEncoder quote = new QuoteEncoder();
        quote.quoteReqID(venueRfq);
        quote.quoteID(dealerQuote);
        quote.instrument().symbol("AAPL");
        quote.bidPx(10L, 0);
        quote.offerPx(11L, 0);
        quote.orderQtyData().orderQty(100L, 0);
        quote.quoteType(1);
        dealer.send(quote);
        assertThat(dealer.awaitMessage(m -> "AI".equals(m.msgType())
                && dealerQuote.equals(field(m, FixTags.QUOTE_ID)), TIMEOUT)).as("the quote is taken")
                .isNotNull();
        return venueRfq;
    }

    /// The venue's QuoteID of the quote the requester is shown on the RFQ, once the window has closed.
    private static String presentedQuote(final ResumingOrderEntryClient requester, final String venueRfq) {
        LockSupport.parkNanos(WINDOW_NANOS);
        Message shown = requester.awaitMessage(m -> "S".equals(m.msgType()), TIMEOUT);
        assertThat(shown).as("the quote is shown on " + venueRfq).isNotNull();
        List<Message> quotes = requester.messages().stream().filter(m -> "S".equals(m.msgType()))
                .collect(Collectors.toList());
        return quotes.get(quotes.size() - 1).view().getString(FixTags.QUOTE_ID);
    }

    private static void hit(final ResumingOrderEntryClient requester, final String respId, final String venueQuote) {
        QuoteResponseEncoder hit = new QuoteResponseEncoder();
        hit.quoteRespID(respId);
        hit.quoteID(venueQuote);
        hit.quoteRespType(1);
        hit.instrument().symbol("AAPL");
        hit.side('1');
        hit.orderQtyData().orderQty(100L, 0);
        requester.send(hit);
    }

    private static Fill fill(final ResumingOrderEntryClient c, final String clOrdId) {
        return fill(c, clOrdId, null);
    }

    /// The first fill (to `clOrdId`, if given) whose ExecID is not `notExecId`.
    private static Fill fill(final ResumingOrderEntryClient c, final String clOrdId, final String notExecId) {
        Message m = c.awaitMessage(x -> "8".equals(x.msgType()) && "F".equals(field(x, 150))
                && (clOrdId == null || clOrdId.equals(field(x, FixTags.CL_ORD_ID)))
                && (notExecId == null || !notExecId.equals(field(x, EXEC_ID))), TIMEOUT);
        assertThat(m).as("a fill").isNotNull();
        return new Fill(field(m, EXEC_ID), field(m, 37),
                field(m, 527));
    }
}
