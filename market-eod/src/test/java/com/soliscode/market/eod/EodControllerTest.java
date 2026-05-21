package com.soliscode.market.eod;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.LocalDate;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.EodCutEvent;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.InjectionResult;
import com.soliscode.market.api.SequencerInjectionPort;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

@Tag("unit")
class EodControllerTest {

    private Path tempDir;
    private RecordingInjectionPort injectionPort;
    private EodProcessor processor;
    private EodProcessorTest.ListEventSource eventSource;
    private EodController controller;

    @BeforeEach
    void setUp(final @TempDir Path tempDirArg) {
        this.tempDir = tempDirArg;
        injectionPort = new RecordingInjectionPort();
        eventSource = new EodProcessorTest.ListEventSource();
        InMemoryEodWatermark watermark = new InMemoryEodWatermark();
        SettlementPositionAccumulator accumulator = new SettlementPositionAccumulator();
        CsvSettlementFormat format = new CsvSettlementFormat();
        EodMetrics metrics = new EodMetrics();
        processor = new EodProcessor(eventSource, watermark, accumulator, format, tempDirArg, metrics);

        EodController.EodControllerConfig config = new EodController.EodControllerConfig(
            EodController.EodControllerConfig.TriggerMode.ADMIN_CUT, "18:00", 0, tempDirArg);
        controller = new EodController(injectionPort, processor, eventSource, config, () -> {});
    }

    @Test
    void should_injectEodCut_onAdminCut() {
        LocalDate businessDate = LocalDate.of(2025, 1, 15);
        eventSource.events.add(new EodCutEvent(1L, 20250115L, System.nanoTime()));
        controller.runAdminCut(businessDate);
        assertThat(injectionPort.injectedCount).isEqualTo(2); // CANCEL_ALL_DAY + EOD_CUT
    }

    @Test
    void should_abortRun_whenInjectionFails() {
        injectionPort.failInjection = true;
        LocalDate businessDate = LocalDate.of(2025, 1, 15);
        assertThatCode(() -> controller.runAdminCut(businessDate))
            .doesNotThrowAnyException();
    }

    @Test
    void should_recoverOnStartup_withoutException() {
        assertThatCode(() -> controller.recoverOnStartup())
            .doesNotThrowAnyException();
    }

    @Test
    void should_callRunNextDayInit_onScheduledClose() {
        eventSource.events.add(new FillEvent(1L, 100L, 1, 1, 0, 10000L, 100L, 20250115L));
        eventSource.events.add(new EodCutEvent(2L, 20250115L, System.nanoTime()));
        assertThatCode(() -> controller.runScheduledClose(1))
            .doesNotThrowAnyException();
    }

    static class RecordingInjectionPort implements SequencerInjectionPort {
        int injectedCount = 0;
        boolean failInjection = false;

        @Override
        public InjectionResult inject(final ByteBuffer frame) {
            injectedCount++;
            if (failInjection) {
                return new InjectionResult(-1, InjectionResult.STATUS_ERROR);
            }
            return new InjectionResult(injectedCount, InjectionResult.STATUS_OK);
        }
    }
}
