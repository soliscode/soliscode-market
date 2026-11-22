/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDate;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.app.config.EndOfDayRun;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for the end-of-day pipeline (Feature 029).
///
/// The Topology A profile loads [com.soliscode.market.app.config.EodConfiguration]
/// because `market.eod.output-dir` is set in `application-topology-a.yml`.
/// This test exercises the end-to-end EOD entry point that the Spring scheduling
/// harness will eventually call: it autowires the live `EodController` bean,
/// invokes `EodController.runAdminCut(LocalDate)`, and asserts that the
/// settlement file is written to the configured output directory.
///
/// The end-of-day run itself (Day orders cancelled, the daily volume reset, its triggers) is
/// `EndOfDayTriggerSystemTest`'s subject, and what the settlement file holds is
/// `SettlementSystemTest`'s.
///
/// T-0131 wave-4 migration — Artio-native; admin commands keep their
/// in-process routing via `AdminCommandRouter`.
class EndOfDaySystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Autowired
    private EodController eodController;

    @Autowired
    private EndOfDayRun endOfDayRun;

    @Autowired
    private AdminCommandRouter adminCommandRouter;

    @Value("${market.eod.output-dir}")
    private String settlementDir;

    private Path outputDir;

    @BeforeEach
    void cleanOutputDir() throws IOException {
        outputDir = Paths.get(settlementDir);
        Files.createDirectories(outputDir);
        // Only this class's own files, the ones dated 2026-04-09 and 2026-04-10: the directory is
        // this fork's, shared with the other classes that run in it.
        try (Stream<Path> entries = Files.list(outputDir)) {
            entries.filter(p -> p.getFileName().toString().contains("2026-04-")).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (final IOException ignored) {
                    // best-effort cleanup
                }
            });
        }
    }

    /// AC-EOD-3: an end-of-day run produces a settlement file at the
    /// configured output directory under an atomic rename: the temp file is
    /// gone afterwards. (What the file holds is `SettlementSystemTest`'s
    /// subject.)
    @Test
    @DisplayName("settlement file written atomic rename")
    void settlementFileWrittenAtomicRename() throws IOException {
        LocalDate businessDate = LocalDate.of(2026, 4, 9);
        Path expectedFile = outputDir.resolve("settlement_" + businessDate + "_0.csv");
        Path tempFile = outputDir.resolve("settlement_" + businessDate + "_0.csv.tmp");

        assertThat(eodController).as("EodController bean must be wired by EodConfiguration").isNotNull();

        endOfDay(businessDate);

        assertThat(expectedFile)
                .as("settlement file must be written to the output dir")
                .exists();
        assertThat(tempFile)
                .as("temp file must be removed by the atomic rename")
                .doesNotExist();
    }

    /// AC-EOD-29-1: a BUST_TRADE command processed after the settlement snapshot has been
    /// written causes a `corrections-<date>.csv` file to appear in the EOD output directory
    /// containing a row that references the busted fill ID.
    ///
    /// Scenario: ARTIOCLIENT1 rests buy 10@100; ARTIOCLIENT2 crosses → fill; EOD snapshot
    /// runs; operator routes BUST_TRADE; both sides receive ExecType='H'; corrections file
    /// asserted.
    @Test
    @DisplayName("correction record post snapshot bust")
    void correctionRecordPostSnapshotBust() throws IOException {
        LocalDate businessDate = LocalDate.of(2026, 4, 10);
        Path settlementFile  = outputDir.resolve("settlement_"  + businessDate + "_0.csv");
        Path correctionsFile = outputDir.resolve("corrections-" + businessDate + ".csv");

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String buyId  = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 rests buy 10@100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT); // ack (ExecType='0')

        // ARTIOCLIENT2 crosses with sell 10@100 — fills both sides
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build(), sellId);

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId,  'F', TIMEOUT);
        client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        String tradeReportId = buyFill.isSetField(FixTags.TRADE_REPORT_ID)
                ? buyFill.getString(FixTags.TRADE_REPORT_ID) : "";
        assertThat(tradeReportId).as("fill must carry a TradeReportID (tag 571)").isNotEmpty();
        long fillId = Long.parseLong(tradeReportId);

        // EOD cut: settlement file written — this is the snapshot boundary
        endOfDay(businessDate);
        assertThat(settlementFile).as("settlement file must exist before bust").exists();

        // Route BUST_TRADE after snapshot
        adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.BUST_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrelationId(3L),
                "test-operator");

        // Both sides receive ExecType='H' (TradeCancel / BustCancel)
        artioOrderEntryClient.awaitExecReportWithType(buyId,  'H', TIMEOUT);
        client2.awaitExecReportWithType(sellId, 'H', TIMEOUT);

        // Corrections file must be written by the post-snapshot bust handler
        assertThat(correctionsFile)
                .as("corrections file must be written to the EOD output dir after post-snapshot bust")
                .exists();
        String content = Files.readString(correctionsFile);
        assertThat(content)
                .as("corrections file must contain a row referencing the busted fill ID")
                .contains(String.valueOf(fillId));
    }

    /// T-0247: the end-of-day run for a date: the Day-order cancel, the `EOD_CUT` marker, then the
    /// settlement up to it.
    private void endOfDay(final LocalDate businessDate) {
        assertThat(endOfDayRun.run(businessDate, "test-operator", "end-of-day system test").outcome())
                .isEqualTo(EndOfDayRun.Outcome.COMPLETED);
    }
}
