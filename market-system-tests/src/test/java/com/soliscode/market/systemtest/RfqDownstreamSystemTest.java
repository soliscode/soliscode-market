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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.app.config.EndOfDayRun;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.LastTradePriceCache;
import com.soliscode.market.session.PositionStore;
import com.soliscode.market.session.artiogen.builder.QuoteEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0307 (Feature 011 RQ-7, ADR 049): an RFQ trade reaches everything an order-book trade does, on
/// the shared Topology A venue (MSFT trades both ways; ARTIOCLIENT1 of Firm Alpha requests, ARTIOCLIENT2
/// of Firm Beta quotes; ARTIODCCLIENT1 and ARTIODCCLIENT2 are Alpha's drop-copy sessions; dates are
/// the trading date the reports state):
///
///   - each ExecutionReport states the trade's time, its side's Account and the trade id;
///   - drop copy: one TradeCaptureReport (TrdType 0, TrdSubType 2, TrdMatchID and SecondaryExecID the
///     trade id, both sides with their RFQ OrderIDs) to the requester's firm's drop-copy session;
///   - market data: the trade print, marked MDMkt=RFQ, with nothing of the quote or the dealer;
///   - daily volume and positions of each side's account, and the RFQ slot of the last price;
///   - the audit trade records of both legs;
///   - the settlement file after the end of day, both accounts on the trading date.
class RfqDownstreamSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int MSFT = 2;
    private static final int REQUESTER_ACCOUNT = 3101;
    private static final int DEALER_ACCOUNT = 3102;

    @Autowired
    private EndOfDayRun endOfDay;

    @Autowired
    private InMemoryMembershipService membershipService;

    @Autowired
    private DailyVolumeStore dailyVolumes;

    @Autowired
    private PositionStore positions;

    @Autowired
    private LastTradePriceCache lastPrices;

    @Value("${market.eod.output-dir}")
    private String outputDir;

    private ArtioFixTestClient dealer;

    @BeforeEach
    void accountsAndADealer() throws Exception {
        registerAccount(REQUESTER_ACCOUNT, 1, "RFQ_REQ");
        registerAccount(DEALER_ACCOUNT, 2, "RFQ_DLR");
        dealer = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        Files.createDirectories(Path.of(outputDir));
    }

    @Test
    @DisplayName("an rfq trade reaches the reports drop copy market data volume audit and settlement")
    void anRfqTradeReachesTheReportsDropCopyMarketDataVolumeAuditAndSettlement() throws Exception {
        ArtioFixTestClient dropCopy = additionalArtioDropCopyClient("ARTIODCCLIENT1");
        artioMarketDataClient.requestTrades(true);
        artioMarketDataClient.subscribe("MSFT");
        long volumeBefore = dailyVolumes.getOrCreate(REQUESTER_ACCOUNT, MSFT).dailyCumQty();

        // The requester asks for 100 on its account; the dealer offers 50 on its own; the requester lifts it.
        String quoteReqId = id("REQ");
        QuoteRequestEncoder request = ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol("MSFT")
                .side('1').orderQty(100).build();
        request.relatedSymGroup(1).account("RFQ_REQ");
        artioOrderEntryClient.send(request);
        artioOrderEntryClient.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        String venueRfq = invitation(dealer);
        QuoteEncoder quote = ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(id("Q")).symbol("MSFT")
                .bidPx("49").offerPx("50").orderQty(100).quoteType(1).build();
        quote.account("RFQ_DLR");
        dealer.send(quote);
        String shown = artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, "50", TIMEOUT);
        String hit = id("HIT");
        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create().quoteRespId(hit).quoteReqId(quoteReqId)
                .quoteId(shown).quoteRespType(1).build());

        // The ExecutionReports: the time it executed, each side's account, one trade id.
        FixView requesterFill = awaitWith(artioOrderEntryClient, "8", FixTags.CL_ORD_ID, hit);
        FixView dealerFill = awaitWith(dealer, "8", 150, "F");
        String tradeId = requesterFill.getString(527);
        // The trading date as the reports state it (another test of the venue may have moved its clock).
        LocalDate tradeDate = LocalDate.parse(requesterFill.getString(75), DateTimeFormatter.BASIC_ISO_DATE);
        assertThat(requesterFill.getString(1)).isEqualTo("RFQ_REQ");
        assertThat(dealerFill.getString(1)).isEqualTo("RFQ_DLR");
        assertThat(dealerFill.getString(527)).isEqualTo(tradeId);
        assertThat(dealerFill.getString(60)).isEqualTo(requesterFill.getString(60));

        // Drop copy, marked as RFQ.
        FixView tcr = dropCopy.awaitMessage("AE", TIMEOUT);
        assertThat(tcr.getString(828)).isEqualTo("0");
        assertThat(tcr.getString(829)).isEqualTo("2");
        assertThat(tcr.getString(880)).isEqualTo(tradeId);
        assertThat(tcr.getString(527)).isEqualTo(tradeId);
        assertThat(tcr.getInt(552)).isEqualTo(2);
        assertThat(tcr.getString(55)).isEqualTo("MSFT");
        // Feature 017 Rule DC-7: a drop-copy session of the firm that logs on only after the trade gets it.
        ArtioFixTestClient lateDropCopy = additionalArtioDropCopyClient("ARTIODCCLIENT2");
        assertThat(awaitWith(lateDropCopy, "AE", 880, tradeId).getString(829)).isEqualTo("2");

        // The trade print, marked, with nothing of the quote or the dealer (MD-2).
        FixView print = awaitRfqPrint();
        assertThat(print.getString(275)).isEqualTo("RFQ");

        // Daily volume and positions of each side's account; the last price's RFQ slot (MD-3).
        assertThat(dailyVolumes.getOrCreate(REQUESTER_ACCOUNT, MSFT).dailyCumQty()).isEqualTo(volumeBefore + 100L);
        assertThat(positions.getOrCreate(DEALER_ACCOUNT, MSFT).shortQty()).isGreaterThanOrEqualTo(100L);
        assertThat(lastPrices.get(MSFT).rfqLastPx()).isEqualTo(50_000_000_000L);

        // Audit: both legs.
        List<String> audit = awaitAuditLines(tradeDate, tradeId, 2);
        assertThat(audit).allMatch(line -> line.startsWith("RFQ,2," + tradeId + ","));
        assertThat(audit).anyMatch(line -> line.contains("," + REQUESTER_ACCOUNT + "," + MSFT + ",0,50,100,"));
        assertThat(audit).anyMatch(line -> line.contains("," + DEALER_ACCOUNT + "," + MSFT + ",1,50,100,"));

        // Settlement: both accounts, on the trading date.
        Files.deleteIfExists(settlementFile(tradeDate));
        assertThat(endOfDay.run(tradeDate, "test-operator", "RFQ downstream").outcome())
                .isEqualTo(EndOfDayRun.Outcome.COMPLETED);
        List<String> rows = Files.readAllLines(settlementFile(tradeDate));
        assertThat(rows).anyMatch(r -> r.startsWith(tradeDate + "," + REQUESTER_ACCOUNT + ",2,MSFT,100,0,100,100,1,"));
        assertThat(rows).anyMatch(r -> r.startsWith(tradeDate + "," + DEALER_ACCOUNT + ",2,MSFT,0,100,-100,100,1,"));
    }

    private FixView awaitRfqPrint() {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView snapshot : artioMarketDataClient.capturedSnapshots("MSFT")) {
                if (snapshot.isSetField(275)) {
                    return snapshot;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no MSFT print marked with MDMkt (275)");
    }

    private List<String> awaitAuditLines(final LocalDate tradeDate, final String tradeId, final int count)
            throws IOException {
        Path file = Path.of(outputDir, "audit", "trades-" + tradeDate + ".log");
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        List<String> lines = List.of();
        while (System.nanoTime() < deadline) {
            if (Files.exists(file)) {
                lines = Files.readAllLines(file).stream().filter(l -> l.contains("," + tradeId + ",")).toList();
                if (lines.size() >= count) {
                    return lines;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("audit file " + file + " has " + lines.size() + " record(s) of trade " + tradeId);
    }

    private static String invitation(final ArtioFixTestClient c) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            FixView last = null;
            for (final FixView m : c.capturedMessages()) {
                if ("R".equals(m.msgType()) && "MSFT".equals(m.getString(FixTags.SYMBOL))) {
                    last = m;
                }
            }
            if (last != null) {
                return last.getString(FixTags.QUOTE_REQ_ID);
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no invitation on MSFT");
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

    private Path settlementFile(final LocalDate date) {
        return Path.of(outputDir).resolve("settlement_" + date + "_0.csv");
    }

    private void registerAccount(final int id, final int firm, final String tag) throws Exception {
        if (membershipService.findAccount(id).isPresent()) {
            return;
        }
        if (membershipService.findFirm(firm).isEmpty()) {
            membershipService.createFirm(new NewFirmRequest(firm, "rfq-downstream-firm-" + firm, false),
                    Principal.SYSTEM, "RFQ downstream test setup").get();
        }
        membershipService.createAccount(NewAccountRequest.of(id, firm, tag), Principal.SYSTEM,
                "RFQ downstream test setup").get();
    }

    private static String id(final String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
