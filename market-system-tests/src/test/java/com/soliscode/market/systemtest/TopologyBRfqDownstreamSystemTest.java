/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.net.DatagramSocket;
import java.net.SocketException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionRecords;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.VenueIds;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.EndOfDayRun;
import com.soliscode.market.audit.FileBestExecutionRecords;
import com.soliscode.market.eventfeed.FeedRuntime;
import com.soliscode.market.eventfeed.VenuePaths;
import com.soliscode.market.eventfeed.cluster.RfqFeedSource;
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
import com.soliscode.market.transport.codec.sbe.SbeCodec;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0307 (Feature 011 RQ-7, ADR 049) on a venue with persistence (Topology B, the `restart-test`
/// venue with RFQ on, RFQ's one-member cluster at a block of ports the test chooses): an RFQ trade, then a
/// restart, then
///
///   - the end of day settles the trade from RFQ's output (the RFQ engine's own cut), both legs in the one
///     settlement file;
///   - the audit trade records hold the trade's two legs once: the restarted recorder resumes after
///     its kept place;
///   - T-0617 (ADR 067, section 8): the event feed, over the venue's queues on disk and RFQ's output (an
///     [RfqFeedSource] given the venue's `market.rfq.cluster.base-port`, as `market.rfq.output.*` gives it to
///     the feed's process), emits the two legs as `trades` rows, `mechanism` RFQ, each with its output identity
///     as `eventId`, `<incarnation hex>:15:<command number>:<n>`;
///   - T-0309 (RQ-9): the traded RFQ's best-execution record is kept once, from RFQ's output, and read back
///     after the restart. (An RFQ a restart ends: `RfqRestartSystemTest`.)
///
/// In fork group 5: the feed's RFQ source is in `market-event-feed`, which groups 1 to 4 leave off the class path.
@Tag("system")
class TopologyBRfqDownstreamSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String VENUE = "RCMARKET";
    private static final String REQUESTER = "ARTIORCCLIENT1";
    private static final String DEALER = "ARTIORCCLIENT2";
    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(4) + TimeUnit.MILLISECONDS.toNanos(300);
    /// The ports of RFQ's one-member cluster: its member's `+ 1..5`, its gateway's replays at `+ 9`.
    private static final int RFQ_BLOCK = 10;
    private static final Pattern RFQ_EVENT_ID = Pattern.compile("[0-9a-f]+:15:[0-9]+:[0-9]+");

    @Test
    @DisplayName("an rfq trade is settled audited once and fed from rfq's output across a restart")
    void anRfqTradeIsSettledAuditedOnceAndFedFromRfqsOutputAcrossARestart() throws Exception {
        Path dir = Files.createTempDirectory("rfq-downstream-");
        int rfqBasePort = freeUdpBlock();
        ResumingOrderEntryClient requester = new ResumingOrderEntryClient(REQUESTER, VENUE);
        ResumingOrderEntryClient dealer = new ResumingOrderEntryClient(DEALER, VENUE);
        String tradeId;
        String tradeNumber;
        LocalDate tradeDate;
        String rfq;

        ConfigurableApplicationContext ctx1 = start(dir, rfqBasePort);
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

        ConfigurableApplicationContext ctx2 = start(dir, rfqBasePort);
        try {
            // Settlement, after the restart, from RFQ's output: both legs in the one file.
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

            // T-0309: the best-execution records, from RFQ's output, each kept once, read back as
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

            // T-0617: the event feed, over the venue's queues on disk and RFQ's output, read from RFQ's cluster
            // while the venue runs it.
            assertRfqTradesFed(dir, rfqBasePort, tradeNumber);
        } finally {
            requester.close();
            dealer.close();
            ctx2.close();
        }
    }

    /// The event feed of Topology B's runtime with RFQ's output as a source (as `EventFeedService` builds it with
    /// `market.rfq.output.hosts=localhost`, `base-port` the venue's, a `replay-endpoint` of its own and a media
    /// driver of its own), into an in-memory sink: the trade's two legs, each with its output identity.
    private static void assertRfqTradesFed(final Path dir, final int rfqBasePort, final String tradeNumber)
            throws InterruptedException {
        MediaDriver driver = OrchestratedVenue.launchDriver("t0617-feed-rfq");
        try {
            String replay = "localhost:" + SharedPortAllocator.allocate();
            RfqFeedSource rfq = new RfqFeedSource(RfqFeedSource.readersOf(RfqOutput.settings(List.of("localhost"),
                    rfqBasePort, driver.aeronDirectoryName(), replay, "localhost:0", "localhost:0")),
                    (shard, incarnation) -> false);
            VenueProjections projections = VenueProjections.standard(null, new SbeCodec(),
                    System::currentTimeMillis, rfq);
            InMemoryFeedSink sink = new InMemoryFeedSink();
            FeedRuntime feed = VenueFeed.builder(new VenuePaths(dir.resolve("commands"), dir.resolve("events"),
                            dir.resolve("admin-broadcast")), projections)
                    .source(rfq, projections.rfqEvents()).stateful(List.of(rfq))
                    .sink(sink).statusIntervalMillis(100L).idleParkNanos(TimeUnit.MILLISECONDS.toNanos(1)).build();
            Thread feedThread = new Thread(feed::run, "t0617-feed");
            feedThread.start();
            try {
                List<InMemoryFeedSink.Event> rfqTrades = awaitRfqTrades(sink, tradeNumber, 2);
                assertThat(rfqTrades).hasSize(2).allSatisfy(e -> {
                    assertThat(e.record().fields()).containsEntry("mechanism", "RFQ");
                    assertThat(e.record().version()).as("T-0524: eventId").isEqualTo(4);
                    String eventId = String.valueOf(e.record().fields().get("eventId"));
                    assertThat(eventId).as("RFQ's output identity, shard 15").matches(RFQ_EVENT_ID);
                    assertThat(String.valueOf(e.record().fields().get("shard"))).isEqualTo("15");
                    assertThat(eventId).isEqualTo(e.record().fields().get("incarnation") + ":15:"
                            + e.record().fields().get("commandNo") + ":" + e.record().fields().get("n"));
                });
                assertThat(rfqTrades).extracting(e -> e.record().fields().get("side"))
                        .containsExactlyInAnyOrder("BUY", "SELL");
                assertThat(rfqTrades).extracting(e -> String.valueOf(e.record().fields().get("eventId")))
                        .as("each leg its own record").doesNotHaveDuplicates();
            } finally {
                feed.stop();
                feedThread.join(TimeUnit.SECONDS.toMillis(5));
            }
        } finally {
            driver.close();
        }
    }

    /// A block of [#RFQ_BLOCK] UDP ports free now, for RFQ's one-member cluster (`market.rfq.cluster.base-port`):
    /// above the port allocator's ranges and the orchestrated tests' Aeron blocks.
    private static int freeUdpBlock() {
        for (int attempt = 0; attempt < 200; attempt++) {
            int base = 45_000 + RFQ_BLOCK * ThreadLocalRandom.current().nextInt(1_400);
            if (udpFree(base)) {
                return base;
            }
        }
        throw new IllegalStateException("no free block of " + RFQ_BLOCK + " UDP ports");
    }

    private static boolean udpFree(final int base) {
        List<DatagramSocket> held = new ArrayList<>();
        try {
            for (int port = base; port < base + RFQ_BLOCK; port++) {
                held.add(new DatagramSocket(port));
            }
            return true;
        } catch (final SocketException e) {
            return false;
        } finally {
            held.forEach(DatagramSocket::close);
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

    private static ConfigurableApplicationContext start(final Path dir, final int rfqBasePort) {
        List<String> args = new ArrayList<>(List.of(
                "--market.rfq.cluster.base-port=" + rfqBasePort,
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
