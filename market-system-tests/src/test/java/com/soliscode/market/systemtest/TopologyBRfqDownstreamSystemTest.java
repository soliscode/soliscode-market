/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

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
import com.soliscode.market.api.VenueIds;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.EndOfDayRun;
import com.soliscode.market.audit.FileBestExecutionRecords;
import com.soliscode.market.eventfeed.FeedRuntime;
import com.soliscode.market.eventfeed.VenuePaths;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.venue.VenueFeed;
import com.soliscode.market.eventfeed.venue.VenueProjections;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.ResumingOrderEntryClient.Message;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteResponseEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0307 (Feature 011 RQ-7, ADR 049) on a venue with persistence (Topology B, the `restart-test`
/// venue with RFQ on): an RFQ trade, then a restart, then
///
///   - the end of day settles the trade from the RFQ event journal (the RFQ engine's own cut), both
///     legs in the one settlement file;
///   - the audit trade records hold the trade's two legs once: the restarted recorder resumes after
///     its kept position;
///   - the event feed reads the RFQ journal (`rfq-events`) and emits the two legs as `trades` rows,
///     `mechanism` RFQ, keyed by their RFQ journal index;
///   - T-0309 (RQ-9): the traded RFQ's best-execution record is kept once, from the durable journal,
///     and read back after the restart. (An RFQ a restart ends: `RfqRestartSystemTest`.)
@Tag("system")
class TopologyBRfqDownstreamSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String VENUE = "RCMARKET";
    private static final String REQUESTER = "ARTIORCCLIENT1";
    private static final String DEALER = "ARTIORCCLIENT2";
    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(4) + TimeUnit.MILLISECONDS.toNanos(300);

    @Test
    @DisplayName("an rfq trade is settled audited once and fed from the journal across a restart")
    void anRfqTradeIsSettledAuditedOnceAndFedFromTheJournalAcrossARestart() throws Exception {
        Path dir = Files.createTempDirectory("rfq-downstream-");
        ResumingOrderEntryClient requester = new ResumingOrderEntryClient(REQUESTER, VENUE);
        ResumingOrderEntryClient dealer = new ResumingOrderEntryClient(DEALER, VENUE);
        String tradeId;
        String tradeNumber;
        LocalDate tradeDate;
        String rfq;

        ConfigurableApplicationContext ctx1 = start(dir);
        try {
            logOn(port(ctx1), requester, dealer, true);
            rfq = openAndQuote(requester, dealer, "QR-" + id(), "DQ-" + id());
            String hitId = "HIT-" + id();
            hit(requester, hitId, presentedQuote(requester, rfq));
            Message fill = requester.awaitMessage(m -> "8".equals(m.msgType()) && "F".equals(field(m, 150))
                    && hitId.equals(field(m, FixTags.CL_ORD_ID)), TIMEOUT);
            assertThat(fill).as("the requester's fill").isNotNull();
            tradeId = field(fill, 527);
            tradeDate = LocalDate.parse(field(fill, 75), DateTimeFormatter.BASIC_ISO_DATE);
            assertThat(dealer.awaitMessage(m -> "8".equals(m.msgType()) && "F".equals(field(m, 150)), TIMEOUT))
                    .as("the dealer's fill").isNotNull();
            requester.logout();
            dealer.logout();
        } finally {
            ctx1.close();
        }

        ConfigurableApplicationContext ctx2 = start(dir);
        try {
            // Settlement, after the restart, from the RFQ journal: both legs in the one file.
            EndOfDayRun.Result result = ctx2.getBean(EndOfDayRun.class).run(tradeDate, "test-operator", "T-0307");
            assertThat(result.outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
            List<String> rows = Files.readAllLines(dir.resolve("eod").resolve("settlement_" + tradeDate + "_0.csv"));
            assertThat(rows).anyMatch(r -> r.contains(",AAPL,100,100,0,200,2,"));

            // T-0614 (ADR 066): on RFQ's cluster the fills' trade id (527) is the record identity's text; audit, the
            // best-execution record and the feed keep the trade's number.
            assertThat(tradeId).hasSize(VenueIds.TRADE_ID_LENGTH);
            tradeNumber = Long.toString(awaitRecord(new FileBestExecutionRecords(dir.resolve("eod")
                    .resolve("audit")), rfq).tradeId());

            // Audit: the trade's two legs, once each, across the restart.
            Path audit = dir.resolve("eod").resolve("audit").resolve("trades-" + tradeDate + ".log");
            List<String> legs = awaitLines(audit, tradeNumber, 2);
            assertThat(legs).hasSize(2).allMatch(l -> l.startsWith("RFQ,2," + tradeNumber + ","));

            // T-0309: the best-execution records, from the durable journal, each kept once, read back as
            // the admin API reads them (this profile runs no admin API).
            RfqBestExecutionRecords records = new FileBestExecutionRecords(dir.resolve("eod").resolve("audit"));
            RfqBestExecution traded = awaitRecord(records, rfq);
            assertThat(traded.outcome()).isEqualTo(RfqBestExecutionView.OUTCOME_TRADED);
            assertThat(traded.incomplete()).isFalse();
            assertThat(traded.dealersAsked()).isEqualTo(1);
            assertThat(traded.dealersQuoting()).isEqualTo(1);
            assertThat(Long.toString(traded.tradeId())).isEqualTo(tradeNumber);
            assertThat(traded.coverQuoteId()).as("one quote: no cover").isZero();
            assertThat(traded.quotes()).singleElement().satisfies(q -> {
                assertThat(q.end()).isEqualTo(RfqBestExecutionView.END_EXECUTED);
                assertThat(q.dealerCompId()).isEqualTo(DEALER);
            });
            assertThat(traded.requesterCompId()).isEqualTo(REQUESTER);
            Path bestExecution = dir.resolve("eod").resolve("audit")
                    .resolve("best-execution-" + tradeDate + ".log");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500)); // a duplicate's chance to show
            assertThat(Files.readAllLines(bestExecution).stream()
                    .filter(l -> l.contains("\"venueRfqId\":\"" + rfq + "\"")).count())
                    .as("the traded RFQ's record, once across the restart").isEqualTo(1L);
        } finally {
            requester.close();
            dealer.close();
            ctx2.close();
        }

        // The event feed, over the venue's queues on disk, reads the RFQ journal too.
        InMemoryFeedSink sink = new InMemoryFeedSink();
        FeedRuntime feed = VenueFeed.builder(new VenuePaths(dir.resolve("commands"), dir.resolve("events"),
                        dir.resolve("admin-broadcast")), VenueProjections.standard(null, System::currentTimeMillis))
                .sink(sink).statusIntervalMillis(100L).idleParkNanos(TimeUnit.MILLISECONDS.toNanos(1)).build();
        Thread feedThread = new Thread(feed::run, "t0307-feed");
        feedThread.start();
        try {
            List<InMemoryFeedSink.Event> rfqTrades = awaitRfqTrades(sink, tradeNumber, 2);
            assertThat(rfqTrades).allSatisfy(e -> {
                assertThat(e.record().fields()).containsEntry("mechanism", "RFQ").containsKey("eventId");
                assertThat(e.record().version()).as("T-0524: eventId").isEqualTo(4);
            });
            assertThat(rfqTrades).extracting(e -> e.record().fields().get("side")).containsExactlyInAnyOrder("BUY",
                    "SELL");
        } finally {
            feed.stop();
            feedThread.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    private static RfqBestExecution awaitRecord(final RfqBestExecutionRecords records, final String venueRfqId) {
        long id = Long.parseLong(venueRfqId.substring(1));
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        Optional<RfqBestExecution> found = records.find(id);
        while (found.isEmpty() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            found = records.find(id);
        }
        assertThat(found).as("the record of %s", venueRfqId).isPresent();
        return found.orElseThrow();
    }

    private static List<InMemoryFeedSink.Event> awaitRfqTrades(final InMemoryFeedSink sink, final String tradeId,
                                                              final int count) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        List<InMemoryFeedSink.Event> found = List.of();
        while (System.nanoTime() < deadline) {
            found = sink.events("trades").stream()
                    .filter(e -> tradeId.equals(String.valueOf(e.record().fields().get("tradeId")))).toList();
            if (found.size() >= count) {
                return found;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        throw new AssertionError("the feed emitted " + found.size() + " trades row(s) of RFQ trade " + tradeId);
    }

    private static List<String> awaitLines(final Path file, final String tradeId, final int count) throws Exception {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        List<String> lines = List.of();
        while (System.nanoTime() < deadline) {
            if (Files.exists(file)) {
                lines = Files.readAllLines(file).stream().filter(l -> l.contains("," + tradeId + ",")).toList();
                if (lines.size() >= count) {
                    // Give a duplicate the chance to show.
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));
                    return Files.readAllLines(file).stream().filter(l -> l.contains("," + tradeId + ",")).toList();
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        throw new AssertionError("audit file " + file + " has " + lines.size() + " record(s) of trade " + tradeId);
    }

    // --- the venue and its clients, as RfqRestartSystemTest ---

    private static String field(final Message m, final int tag) {
        return m.view().isSetField(tag) ? m.view().getString(tag) : "";
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static ConfigurableApplicationContext start(final Path dir) {
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + SharedPortAllocator.allocate(),
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + dir + "/commands",
                "--market.persistence.event-log-path=" + dir + "/events",
                "--market.persistence.snapshot-path=" + dir + "/snapshots",
                "--market.persistence.session-path=" + dir + "/sessions",
                "--market.persistence.enabled=true",
                "--market.eod.output-dir=" + dir + "/eod"));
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

    private static void logOn(final int port, final ResumingOrderEntryClient requester,
                              final ResumingOrderEntryClient dealer, final boolean fresh) {
        for (final ResumingOrderEntryClient c : List.of(dealer, requester)) {
            boolean on = fresh ? c.connect("localhost", port, true, TIMEOUT) : c.reconnect("localhost", port, TIMEOUT);
            assertThat(on).as(c + " logs on").isTrue();
        }
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));
    }

    private static String openAndQuote(final ResumingOrderEntryClient requester,
                                       final ResumingOrderEntryClient dealer, final String quoteReqId,
                                       final String dealerQuote) {
        QuoteRequestEncoder request = new QuoteRequestEncoder();
        request.quoteReqID(quoteReqId);
        QuoteRequestEncoder.RelatedSymGroupEncoder sym = request.relatedSymGroup(1);
        sym.instrument().symbol("AAPL");
        sym.side('1');
        sym.orderQtyData().orderQty(100L, 0);
        requester.send(request);
        Message ack = requester.awaitMessage(m -> "AI".equals(m.msgType())
                && quoteReqId.equals(field(m, FixTags.QUOTE_REQ_ID)) && "0".equals(field(m, 297)), TIMEOUT);
        assertThat(ack).as("the RFQ is accepted").isNotNull();
        String venueRfq = ack.view().getString(FixTags.QUOTE_ID);
        assertThat(dealer.awaitMessage(m -> "R".equals(m.msgType())
                && venueRfq.equals(field(m, FixTags.QUOTE_REQ_ID)), TIMEOUT)).as("the dealer is invited").isNotNull();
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
                && dealerQuote.equals(field(m, FixTags.QUOTE_ID)), TIMEOUT)).as("the quote is taken").isNotNull();
        return venueRfq;
    }

    private static String presentedQuote(final ResumingOrderEntryClient requester, final String venueRfq) {
        LockSupport.parkNanos(WINDOW_NANOS);
        assertThat(requester.awaitMessage(m -> "S".equals(m.msgType()), TIMEOUT))
                .as("the quote is shown on " + venueRfq).isNotNull();
        List<Message> quotes = requester.messages().stream().filter(m -> "S".equals(m.msgType())).toList();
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
}
