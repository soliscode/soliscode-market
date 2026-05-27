package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDate;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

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
/// The downstream wiring (real `EodEventSource`, day-order cancellation,
/// `DailyVolumeStore` reset, `ClosingPriceStore` writes from EOD) is
/// not yet present — see the Phase 6.2 deferral note in `progress.md`. The
/// remaining EOD scenarios named in the test plan
/// (`eodCut_dayOrdersCancelled_gtcSurvive`, `closingPriceStoreUpdated`,
/// `dailyVolumeStoreReset_atResetTime`) are deferred until that wiring lands.
class EndOfDaySystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Autowired
    private EodController eodController;

    @Autowired
    private AdminCommandRouter adminCommandRouter;

    private Path outputDir;
    private FixTestClient client2;

    @BeforeEach
    void cleanOutputDir() throws IOException {
        outputDir = Paths.get("/tmp/market-eod-test");
        Files.createDirectories(outputDir);
        // Remove any pre-existing settlement / watermark / corrections files so the test is repeatable.
        try (Stream<Path> entries = Files.list(outputDir)) {
            entries.forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best-effort cleanup
                }
            });
        }
    }

    @AfterEach
    void stopExtraClients() {
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
    }

    /// AC-EOD-3: invoking `runAdminCut` produces a settlement file at the
    /// configured output directory under an atomic rename. The Topology A
    /// `EodEventSource` is a no-op stub, so the file written is empty
    /// (zero settlement records); the assertion proves that the in-process
    /// pipeline reaches `Files.move(... ATOMIC_MOVE)` and that the temp
    /// file is gone afterwards.
    @Test
    void settlementFileWritten_atomicRename() throws IOException {
        LocalDate businessDate = LocalDate.of(2026, 4, 9);
        Path expectedFile = outputDir.resolve("settlement-" + businessDate + ".csv");
        Path tempFile = outputDir.resolve("settlement-" + businessDate + ".csv.tmp");

        assertThat(eodController).as("EodController bean must be wired by EodConfiguration").isNotNull();

        eodController.runAdminCut(businessDate);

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
    /// Scenario: CLIENT1 rests buy 10@100; CLIENT2 crosses → fill; EOD snapshot runs;
    /// operator routes BUST_TRADE; both sides receive ExecType='H'; corrections file asserted.
    @Test
    void correctionRecord_postSnapshotBust() throws IOException {
        LocalDate businessDate = LocalDate.of(2026, 4, 10);
        Path settlementFile  = outputDir.resolve("settlement-"  + businessDate + ".csv");
        Path correctionsFile = outputDir.resolve("corrections-" + businessDate + ".csv");

        client2 = additionalOrderEntryClient("CLIENT2");

        String buyId  = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 rests buy 10@100
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT); // ack (ExecType='0')

        // CLIENT2 crosses with sell 10@100 — fills both sides
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());

        Message buyFill = orderEntryClient.awaitExecReportWithType(buyId,  'F', TIMEOUT);
        client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        String tradeReportId = stringField(buyFill, 571);
        assertThat(tradeReportId).as("fill must carry a TradeReportID (tag 1003)").isNotEmpty();
        long fillId = Long.parseLong(tradeReportId);

        // EOD cut: settlement file written — this is the snapshot boundary
        eodController.runAdminCut(businessDate);
        assertThat(settlementFile).as("settlement file must exist before bust").exists();

        // Route BUST_TRADE after snapshot
        adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.BUST_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrelationId(3L),
                "test-operator");

        // Both sides receive ExecType='H' (TradeCancel / BustCancel)
        orderEntryClient.awaitExecReportWithType(buyId,  'H', TIMEOUT);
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

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static String stringField(final Message msg, final int tag) {
        try {
            return msg.getString(tag);
        } catch (quickfix.FieldNotFound e) {
            return "";
        }
    }
}
