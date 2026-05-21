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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code EndOfDaySystemTest} (Feature 029).
///
/// EOD beans come from the primary context. The EOD output directory is
/// configured via {@code market.eod.output-dir} in the topology-c-primary
/// YAML ({@code /tmp/market-test-c-primary-eod}).
@Tag("system")
class TopologyCEndOfDaySystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private Path outputDir;
    private FixTestClient client2;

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
        // Cached client managed by the harness — don't call stop() here.
        client2 = null;
    }

    @Test
    void settlementFileWritten_atomicRename() throws IOException {
        LocalDate businessDate = LocalDate.of(2026, 4, 9);
        Path expectedFile = outputDir.resolve("settlement-" + businessDate + ".csv");
        Path tempFile = outputDir.resolve("settlement-" + businessDate + ".csv.tmp");

        assertThat(eodController()).as("EodController bean must be wired by EodConfiguration").isNotNull();

        eodController().runAdminCut(businessDate);

        assertThat(expectedFile)
                .as("settlement file must be written to the output dir")
                .exists();
        assertThat(tempFile)
                .as("temp file must be removed by the atomic rename")
                .doesNotExist();
    }

    @Test
    void correctionRecord_postSnapshotBust() throws IOException {
        LocalDate businessDate = LocalDate.of(2026, 4, 10);
        Path settlementFile  = outputDir.resolve("settlement-"  + businessDate + ".csv");
        Path correctionsFile = outputDir.resolve("corrections-" + businessDate + ".csv");

        client2 = additionalOrderEntryClient("CCLIENT2");

        String buyId  = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build());

        Message buyFill = orderEntryClient.awaitExecReportWithType(buyId,  'F', TIMEOUT);
        client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        String tradeReportId = stringField(buyFill, 1003);
        assertThat(tradeReportId).as("fill must carry a TradeReportID (tag 1003)").isNotEmpty();
        long fillId = Long.parseLong(tradeReportId);

        eodController().runAdminCut(businessDate);
        assertThat(settlementFile).as("settlement file must exist before bust").exists();

        adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.BUST_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrelationId(3L),
                "test-operator");

        orderEntryClient.awaitExecReportWithType(buyId,  'H', TIMEOUT);
        client2.awaitExecReportWithType(sellId, 'H', TIMEOUT);

        assertThat(correctionsFile)
                .as("corrections file must be written to the EOD output dir after post-snapshot bust")
                .exists();
        String content = Files.readString(correctionsFile);
        assertThat(content)
                .as("corrections file must contain a row referencing the busted fill ID")
                .contains(String.valueOf(fillId));
    }

    private static String stringField(final Message msg, final int tag) {
        try {
            return msg.getString(tag);
        } catch (quickfix.FieldNotFound e) {
            return "";
        }
    }
}
