/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.app.config.EndOfDayRun;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.QuoteEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of [RfqSystemTest] (Feature 011): the same scenarios ([RfqScenarios]) with the
/// order-entry client requesting and ARTIOCCLIENT2 and ARTIOCCLIENT3 (Firm Beta) as MSFT's dealers.
/// The dealer clients are cached by the harness.
///
/// T-0617 (ADR 067, sections 4 and 5): on Topology C's one-member RFQ cluster, an RFQ trade's legs are audited by
/// their output identity (shard 15, the log incarnation, the command number and the leg's count), its
/// best-execution record too, and an end of day settles both legs from RFQ's output.
@Tag("system")
class TopologyCRfqSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    /// How long the audit and settlement wait for what RFQ's output readers have not read yet.
    private static final Duration DOWNSTREAM_TIMEOUT = Duration.ofSeconds(30);
    /// The primary's `market.eod.output-dir` (`application-topology-c-primary.yml`); audit writes under `audit`.
    private static final Path EOD_DIR = Path.of("/tmp/market-test-c-primary-eod");
    private static final int MSFT = 2;
    private static final int REQUESTER_ACCOUNT = 3201;
    private static final int DEALER_ACCOUNT = 3202;

    @Test
    @DisplayName("rfq create respond select execute happy path")
    void rfqCreateRespondSelectExecuteHappyPath() {
        RfqScenarios.happyPath(artioOrderEntryClient, additionalArtioOrderEntryClient("ARTIOCCLIENT2"), "MSFT",
                TIMEOUT);
    }

    @Test
    @DisplayName("rfq cancellation by initiator")
    void rfqCancellationByInitiator() {
        RfqScenarios.cancellationByInitiator(artioOrderEntryClient,
                additionalArtioOrderEntryClient("ARTIOCCLIENT2"), "MSFT", TIMEOUT);
    }

    @Test
    @DisplayName("rfq timeout with no responses expired")
    void rfqTimeoutWithNoResponsesExpired() {
        RfqScenarios.timeoutWithNoResponses(artioOrderEntryClient,
                additionalArtioOrderEntryClient("ARTIOCCLIENT2"), "MSFT", TIMEOUT);
    }

    @Test
    @DisplayName("rfq quote anonymization")
    void rfqQuoteAnonymization() {
        RfqScenarios.anonymization(artioOrderEntryClient, artioOrderEntryClient.senderCompId(),
                additionalArtioOrderEntryClient("ARTIOCCLIENT2"), "ARTIOCCLIENT2", "MSFT", TIMEOUT);
    }

    @Test
    @DisplayName("rfq done away response handled")
    void rfqDoneAwayResponseHandled() {
        RfqScenarios.doneAway(artioOrderEntryClient, additionalArtioOrderEntryClient("ARTIOCCLIENT2"),
                additionalArtioOrderEntryClient("ARTIOCCLIENT3"), "MSFT", TIMEOUT);
    }

    /// T-0617: an RFQ trade on Topology C's RFQ cluster, then: the audit trade records hold its two legs keyed by
    /// their output identity, its best-execution record is kept with its identity, and the end of day writes a
    /// settlement file with both legs, read from RFQ's output.
    @Test
    @DisplayName("an rfq trade is audited by identity and settled from rfq's output")
    void anRfqTradeIsAuditedByIdentityAndSettledFromRfqsOutput() throws Exception {
        registerAccount(REQUESTER_ACCOUNT, 1, "RFQC_REQ");
        registerAccount(DEALER_ACCOUNT, 2, "RFQC_DLR");
        // The audit directory outlives each start of the shared venue, and a new RFQ log numbers its RFQs and trades
        // from 1 again: only the lines written after this test's trade are its own.
        Path auditDir = EOD_DIR.resolve("audit");
        Set<String> before = auditLines(auditDir);
        ArtioFixTestClient dealer = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        // The requester asks for 100 on its account; the dealer offers 50 on its own; the requester lifts it.
        String quoteReqId = id("REQ");
        QuoteRequestEncoder request = ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol("MSFT")
                .side('1').orderQty(100).build();
        request.relatedSymGroup(1).account("RFQC_REQ");
        artioOrderEntryClient.send(request);
        String venueRfq = artioOrderEntryClient.awaitQuoteStatus(quoteReqId, "0", TIMEOUT)
                .getString(FixTags.QUOTE_ID);
        awaitWith(dealer, "R", FixTags.QUOTE_REQ_ID, venueRfq);
        QuoteEncoder quote = ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(id("Q")).symbol("MSFT")
                .bidPx("49").offerPx("50").orderQty(100).quoteType(1).build();
        quote.account("RFQC_DLR");
        dealer.send(quote);
        String shown = artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, "50", TIMEOUT);
        String hit = id("HIT");
        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create().quoteRespId(hit).quoteReqId(quoteReqId)
                .quoteId(shown).quoteRespType(1).build());
        FixView fill = awaitFill(artioOrderEntryClient, hit);
        LocalDate tradeDate = LocalDate.parse(fill.getString(75), DateTimeFormatter.BASIC_ISO_DATE);

        // The best-execution record written for this RFQ (a line new since the test began) names the trade's number.
        Path bestExecutionFile = auditDir.resolve("best-execution-" + tradeDate + ".log");
        List<String> bestExecution = awaitNewLines(bestExecutionFile, before,
                l -> l.contains("\"venueRfqId\":\"" + venueRfq + "\""), 1);
        Matcher traded = Pattern.compile("\"tradeId\":(\\d+)").matcher(bestExecution.getFirst());
        assertThat(traded.find()).as("the best-execution record's trade, %s", bestExecution).isTrue();
        assertThat(bestExecution.getFirst()).contains("\"outcome\":" + RfqBestExecutionView.OUTCOME_TRADED);
        String tradeNumber = traded.group(1);

        // Audit: both legs, each keyed by its record's identity in RFQ's output (shard 15).
        List<String> legs = awaitNewLines(auditDir.resolve("trades-" + tradeDate + ".log"), before,
                l -> l.startsWith("RFQ,2," + tradeNumber + ","), 2);
        assertThat(legs).hasSize(2).allSatisfy(line -> {
            String[] column = line.split(",");
            assertThat(column[0]).isEqualTo("RFQ");
            assertThat(column[14]).as("the source: RFQ's shard, %s", line).isEqualTo("15");
            assertThat(column[16]).as("the log incarnation, %s", line).isNotEqualTo("0");
            assertThat(Long.parseLong(column[18])).as("the record number, %s", line).isPositive();
        });
        assertThat(legs).anyMatch(line -> line.contains("," + REQUESTER_ACCOUNT + "," + MSFT + ",0,50,100,"));
        assertThat(legs).anyMatch(line -> line.contains("," + DEALER_ACCOUNT + "," + MSFT + ",1,50,100,"));
        assertThat(legs).extracting(line -> String.join(",", List.of(line.split(",")).subList(14, 18)))
                .as("each leg its own identity").doesNotHaveDuplicates();

        // The best-execution row, once, with its identity.
        assertThat(bestExecution).singleElement().satisfies(line -> {
            assertThat(line).contains("\"source\":15");
            assertThat(line).doesNotContain("\"logIncarnation\":0,");
        });

        // Settlement: both accounts, on the trading date, from RFQ's output.
        Path settlement = EOD_DIR.resolve("settlement_" + tradeDate + "_0.csv");
        Files.deleteIfExists(settlement);
        assertThat(primaryContext().getBean(EndOfDayRun.class).run(tradeDate, "test-operator", "T-0617")
                .outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
        List<String> rows = Files.readAllLines(settlement);
        assertThat(rows).as("the requester's leg").anyMatch(r -> r.startsWith(tradeDate + "," + REQUESTER_ACCOUNT
                + "," + MSFT + ",MSFT,100,0,100,"));
        assertThat(rows).as("the dealer's leg").anyMatch(r -> r.startsWith(tradeDate + "," + DEALER_ACCOUNT
                + "," + MSFT + ",MSFT,0,100,-100,"));
    }

    /// Every line of the audit directory's daily files, as they are before a test's trade.
    private static Set<String> auditLines(final Path auditDir) throws IOException {
        Set<String> lines = new HashSet<>();
        if (Files.isDirectory(auditDir)) {
            try (Stream<Path> files = Files.list(auditDir)) {
                for (final Path file : files.filter(f -> f.getFileName().toString().endsWith(".log")).toList()) {
                    lines.addAll(Files.readAllLines(file));
                }
            }
        }
        return lines;
    }

    /// Waits for `count` lines of `file` that were not there before and match; then a moment more, so that a line
    /// written twice would be seen.
    private static List<String> awaitNewLines(final Path file, final Set<String> before,
            final Predicate<String> matching, final int count) throws IOException {
        long deadline = System.nanoTime() + DOWNSTREAM_TIMEOUT.toNanos();
        List<String> lines = List.of();
        while (System.nanoTime() < deadline) {
            lines = newLines(file, before, matching);
            if (lines.size() >= count) {
                LockSupport.parkNanos(500_000_000L);
                return newLines(file, before, matching);
            }
            LockSupport.parkNanos(50_000_000L);
        }
        throw new AssertionError(file + " has " + lines.size() + " new matching line(s), " + count + " expected");
    }

    private static List<String> newLines(final Path file, final Set<String> before,
            final Predicate<String> matching) throws IOException {
        if (!Files.exists(file)) {
            return List.of();
        }
        return Files.readAllLines(file).stream().filter(l -> !before.contains(l)).filter(matching).toList();
    }

    private static FixView awaitWith(final ArtioFixTestClient c, final String type, final int tag,
                                     final String value) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : c.capturedMessages()) {
                if (type.equals(m.msgType()) && m.isSetField(tag) && value.equals(m.getString(tag))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no " + type + " with " + tag + "=" + value);
    }

    private static FixView awaitFill(final ArtioFixTestClient c, final String clOrdId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : c.capturedMessages()) {
                if ("8".equals(m.msgType()) && m.isSetField(FixTags.CL_ORD_ID)
                        && clOrdId.equals(m.getString(FixTags.CL_ORD_ID)) && m.isSetField(150)
                        && "F".equals(m.getString(150))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no fill of " + clOrdId);
    }

    private static void registerAccount(final int id, final int firm, final String tag) throws Exception {
        InMemoryMembershipService membership = primaryContext().getBean(InMemoryMembershipService.class);
        if (membership.findAccount(id).isPresent()) {
            return;
        }
        if (membership.findFirm(firm).isEmpty()) {
            membership.createFirm(new NewFirmRequest(firm, "rfq-output-firm-" + firm, false), Principal.SYSTEM,
                    "T-0617 test setup").get();
        }
        membership.createAccount(NewAccountRequest.of(id, firm, tag), Principal.SYSTEM, "T-0617 test setup").get();
    }

    private static String id(final String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
