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
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.app.config.EndOfDayRun;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0246, T-0252 (Feature 029 Rules EOD-4 to EOD-6) — after a day with trades, the settlement
/// file `settlement_{date}_{shard}.csv` holds the net position of each account in each
/// instrument, and ends with its trailer.
///
/// This venue has no persistence: settlement reads the matching event stream as the session
/// layer receives it. (`PersistenceRestartSystemTest` covers the venue that reads its event
/// log.) The test clock stands on Monday 2026-01-05, and the venue's calendar has Tuesday
/// 2026-01-13 closed. AAPL settles two business days after the trade date (the default), MSFT
/// one (`market.instruments[*].eod.settlement-lag-days`).
class SettlementSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);
    private static final LocalDate NEXT_MONDAY = LocalDate.of(2026, 1, 12);
    private static final int ALPHA = 3001;
    private static final int BETA = 3002;

    @Autowired
    private EndOfDayRun endOfDay;

    @Autowired
    private AdminCommandRouter adminCommandRouter;

    @Autowired
    private InMemoryMembershipService membershipService;

    @Value("${market.eod.output-dir}")
    private String settlementDir;

    private ArtioFixTestClient second;
    private String lastBuyId = "";
    private String lastSellId = "";

    @BeforeEach
    void accountsAndNoSettlementFilesOfEarlierRuns() throws Exception {
        registerAccount(ALPHA, "SETTLE_ALPHA");
        registerAccount(BETA, "SETTLE_BETA");
        second = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        Files.createDirectories(Path.of(settlementDir));
        Files.deleteIfExists(settlementFile(MONDAY));
        Files.deleteIfExists(settlementFile(NEXT_MONDAY));
    }

    @Test
    @DisplayName("after a day with trades the settlement file holds each accounts net position")
    void afterADayWithTradesTheSettlementFileHoldsEachAccountsNetPosition() throws IOException {
        // Alpha buys 10 from Beta, then sells 4 to Beta.
        trade("AAPL", "SETTLE_ALPHA", "SETTLE_BETA", "10", "100");
        trade("AAPL", "SETTLE_BETA", "SETTLE_ALPHA", "4", "101");
        // Alpha buys 3 more, and that trade is busted before the day is settled.
        long busted = trade("AAPL", "SETTLE_ALPHA", "SETTLE_BETA", "3", "100");
        adminCommandRouter.route(new SimpleAdminCommand()
                .withCommandType(AdminCommandType.BUST_TRADE.wireValue()).withFillId(busted).withCorrelationId(3L),
                "test-operator");
        awaitBust();
        // Beta buys 7 MSFT from Alpha.
        trade("MSFT", "SETTLE_BETA", "SETTLE_ALPHA", "7", "50");

        EndOfDayRun.Result result = endOfDay.run(MONDAY, "test-operator", "settlement test");

        assertThat(result.outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
        assertThat(rows(MONDAY)).as("businessDate,accountId,instrumentId,symbol,longQty,shortQty,netQty,"
                + "grossTraded,settledFillCount,settlementDate").containsExactly(
                "2026-01-05,3001,1,AAPL,10,4,6,14,2,2026-01-07",
                "2026-01-05,3001,2,MSFT,0,7,-7,7,1,2026-01-06",
                "2026-01-05,3002,1,AAPL,4,10,-6,14,2,2026-01-07",
                "2026-01-05,3002,2,MSFT,7,0,7,7,1,2026-01-06");
        // T-0252 (Rule EOD-6): the trailer counts the rows and sums the absolute net quantities.
        List<String> lines = Files.readAllLines(settlementFile(MONDAY));
        assertThat(lines.get(lines.size() - 1)).isEqualTo("TRAILER,RecordCount=4,ControlSum=26");
    }

    @Test
    @DisplayName("the settlement date skips a day the venue is closed and a days file holds only that days trades")
    void theSettlementDateSkipsADayTheVenueIsClosedAndADaysFileHoldsOnlyThatDaysTrades() throws IOException {
        trade("AAPL", "SETTLE_ALPHA", "SETTLE_BETA", "10", "100");
        assertThat(endOfDay.run(MONDAY, "test-operator", "settlement test").outcome())
                .isEqualTo(EndOfDayRun.Outcome.COMPLETED);

        // What trades after an end of day is settled with the next one. T-0523: a close that skips trading
        // days settles them as one range whose first date has the trades (ADR 061, section 6), so the days
        // up to Friday the 9th are closed first, with nothing traded. An operator then runs the end of day
        // for Monday 2026-01-12; Tuesday the 13th is a closed date of the calendar.
        assertThat(endOfDay.run(LocalDate.of(2026, 1, 9), "test-operator", "settlement test").outcome())
                .isEqualTo(EndOfDayRun.Outcome.COMPLETED);
        trade("AAPL", "SETTLE_ALPHA", "SETTLE_BETA", "2", "100");
        trade("MSFT", "SETTLE_ALPHA", "SETTLE_BETA", "5", "50");
        assertThat(endOfDay.run(NEXT_MONDAY, "test-operator", "settlement test").outcome())
                .isEqualTo(EndOfDayRun.Outcome.COMPLETED);

        assertThat(rows(MONDAY)).containsExactly(
                "2026-01-05,3001,1,AAPL,10,0,10,10,1,2026-01-07",
                "2026-01-05,3002,1,AAPL,0,10,-10,10,1,2026-01-07");
        assertThat(rows(NEXT_MONDAY)).as("T+2 for AAPL and T+1 for MSFT, counted in trading days").containsExactly(
                "2026-01-12,3001,1,AAPL,2,0,2,2,1,2026-01-15",
                "2026-01-12,3001,2,MSFT,5,0,5,5,1,2026-01-14",
                "2026-01-12,3002,1,AAPL,0,2,-2,2,1,2026-01-15",
                "2026-01-12,3002,2,MSFT,0,5,-5,5,1,2026-01-14");
    }

    /// The buyer's order rests and the seller's crosses it.
    ///
    /// @return the trade's fill id
    private long trade(final String symbol, final String buyer, final String seller, final String quantity,
            final String price) {
        String buyId = id();
        String sellId = id();
        artioOrderEntryClient.send(order(buyId, symbol, '1', quantity, price, buyer), buyId);
        assertThat(artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        second.send(order(sellId, symbol, '2', quantity, price, seller), sellId);
        FixView fill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        second.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        lastBuyId = buyId;
        lastSellId = sellId;
        return Long.parseLong(fill.getString(FixTags.TRADE_REPORT_ID));
    }

    private void awaitBust() {
        artioOrderEntryClient.awaitExecReportWithType(lastBuyId, 'H', TIMEOUT);
        second.awaitExecReportWithType(lastSellId, 'H', TIMEOUT);
    }

    private List<String> rows(final LocalDate date) throws IOException {
        List<String> lines = Files.readAllLines(settlementFile(date));
        return lines.subList(1, lines.size() - 1);
    }

    private Path settlementFile(final LocalDate date) {
        return Path.of(settlementDir).resolve("settlement_" + date + "_0.csv");
    }

    private void registerAccount(final int id, final String tag) throws Exception {
        if (membershipService.findAccount(id).isPresent()) {
            return;
        }
        if (membershipService.findFirm(1).isEmpty()) {
            membershipService.createFirm(new NewFirmRequest(1, "settlement-firm", false),
                    Principal.SYSTEM, "settlement test setup").get();
        }
        membershipService.createAccount(NewAccountRequest.of(id, 1, tag),
                Principal.SYSTEM, "settlement test setup").get();
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static Encoder order(final String clOrdId, final String symbol,
            final char side, final String quantity, final String price, final String account) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol(symbol).side(side).orderType('2')
                .quantity(quantity).price(price).account(account).build();
    }
}
