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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.app.config.EndOfDayRun;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code EndOfDaySystemTest} (Feature 029).
///
/// EOD beans come from the primary context. The EOD output directory is
/// configured via {@code market.eod.output-dir} in the topology-c-primary
/// YAML ({@code /tmp/market-test-c-primary-eod}).
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCEndOfDaySystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private Path outputDir;

    private static EodController eodController() {
        return primaryContext().getBean(EodController.class);
    }

    private static AdminCommandRouter adminCommandRouter() {
        return primaryContext().getBean(AdminCommandRouter.class);
    }

    @BeforeEach
    void cleanOutputDir() throws IOException {
        outputDir = Paths.get("/tmp/market-test-c-primary-eod");
        Files.createDirectories(outputDir);
        // Only this class's own files, the ones dated 2026-04-09 and 2026-04-10: the directory is
        // shared with venues in other forks, whose settlement cuts and files must be left alone.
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

    @Test
    @DisplayName("settlement file written atomic rename")
    void settlementFileWrittenAtomicRename() throws IOException {
        LocalDate businessDate = LocalDate.of(2026, 4, 9);
        Path expectedFile = outputDir.resolve("settlement_" + businessDate + "_0.csv");
        Path tempFile = outputDir.resolve("settlement_" + businessDate + "_0.csv.tmp");

        assertThat(eodController()).as("EodController bean must be wired by EodConfiguration").isNotNull();

        endOfDay(businessDate);

        assertThat(expectedFile)
                .as("settlement file must be written to the output dir")
                .exists();
        assertThat(tempFile)
                .as("temp file must be removed by the atomic rename")
                .doesNotExist();
    }

    @Test
    @DisplayName("correction record post snapshot bust")
    void correctionRecordPostSnapshotBust() throws IOException {
        LocalDate businessDate = LocalDate.of(2026, 4, 10);
        Path settlementFile  = outputDir.resolve("settlement_"  + businessDate + "_0.csv");
        Path correctionsFile = outputDir.resolve("corrections-" + businessDate + ".csv");

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String buyId  = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId,  'F', TIMEOUT);
        client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        String tradeReportId = stringField(buyFill, FixTags.TRADE_REPORT_ID);
        assertThat(tradeReportId).as("fill must carry a TradeReportID (tag 571)").isNotEmpty();
        long fillId = Long.parseLong(tradeReportId);

        endOfDay(businessDate);
        assertThat(settlementFile).as("settlement file must exist before bust").exists();

        adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.BUST_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrelationId(3L),
                "test-operator");

        artioOrderEntryClient.awaitExecReportWithType(buyId,  'H', TIMEOUT);
        client2.awaitExecReportWithType(sellId, 'H', TIMEOUT);

        assertThat(correctionsFile)
                .as("corrections file must be written to the EOD output dir after post-snapshot bust")
                .exists();
        String content = Files.readString(correctionsFile);
        assertThat(content)
                .as("corrections file must contain a row referencing the busted fill ID")
                .contains(String.valueOf(fillId));
    }

    private static String stringField(final FixView view, final int tag) {
        return view.isSetField(tag) ? view.getString(tag) : "";
    }

    /// T-0247: the end-of-day run for a date: the Day-order cancel, the `EOD_CUT` marker, then the
    /// settlement up to it.
    private static void endOfDay(final LocalDate businessDate) {
        assertThat(primaryContext().getBean(EndOfDayRun.class).run(businessDate, "test-operator",
                "end-of-day system test").outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
    }
}
