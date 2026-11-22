/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.eod.EodWatermark;
import com.soliscode.market.eod.FileEodWatermark;
import com.soliscode.market.eod.InMemoryEodWatermark;
import com.soliscode.market.session.OrderContextStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/// T-0423: the decisions the end-of-day wiring makes (`EodConfiguration`, `EndOfDayConfiguration`):
/// where settlement reads, its cuts and floor, the shards cut, the records released, the RFQ cut.
@Tag("unit")
class EodConfigurationTest {

    private static PersistenceProperties persistence(final boolean enabled, final String eventLogPath) {
        return new PersistenceProperties(enabled, 0, null, eventLogPath, null);
    }

    private static EodProperties eod(final String outputDir) {
        return new EodProperties(outputDir, "17:00", "America/New_York", null, null, null);
    }

    @Test
    void theEventLogIsReadOnlyWithPersistenceAndAPath() {
        assertThat(EodConfiguration.eventLogDirectory(null)).isNull();
        assertThat(EodConfiguration.eventLogDirectory(persistence(false, "/var/market/events"))).isNull();
        assertThat(EodConfiguration.eventLogDirectory(new PersistenceProperties(true, 0, null, null, null))).isNull();
        assertThat(EodConfiguration.eventLogDirectory(persistence(true, "  "))).isNull();
        assertThat(EodConfiguration.eventLogDirectory(persistence(true, "/var/market/events")))
                .isEqualTo(Path.of("/var/market/events"));
    }

    @Test
    void theOutputDirectoryIsTheSettingElseTheTemporaryDirectorys() {
        assertThat(EodConfiguration.resolveOutputDir(eod("/srv/eod"))).isEqualTo(Path.of("/srv/eod"));
        assertThat(EodConfiguration.resolveOutputDir(new EodProperties(null, null, null, null, null, null)))
                .isEqualTo(Path.of(System.getProperty("java.io.tmpdir"), "market-eod"));
    }

    @Test
    void theRfqTradesAreReadFromTheJournalOnDiskElseKeptInMemory(@TempDir final Path dir) {
        OrderContextStore contexts = new OrderContextStore();
        try (RfqStores inMemory = RfqStores.inMemory(64);
             RfqStores durable = RfqStores.durable(dir.resolve("events").toString())) {
            assertThat(EodConfiguration.rfqSettlementRecords(inMemory, contexts))
                    .isInstanceOf(InProcessSettlementCapture.class);
            assertThat(EodConfiguration.rfqSettlementRecords(durable, contexts))
                    .isInstanceOf(RfqSettlementJournal.class);
        }
    }

    @Test
    void theRfqCutsAreFilesWhereTheEventLogIsRead(@TempDir final Path dir) {
        EodProperties eod = eod(dir.toString());

        assertThat(EodConfiguration.rfqWatermark(eod, null)).isInstanceOf(InMemoryEodWatermark.class);
        assertThat(EodConfiguration.rfqWatermark(eod, persistence(true, dir.resolve("events").toString())))
                .isInstanceOf(FileEodWatermark.class);
    }

    @Test
    void theFloorIsRecordedOnceAtTheRecordsLastPosition() {
        SettlementRecords records = mock(SettlementRecords.class);
        when(records.lastPosition()).thenReturn(41L, 99L);
        EodWatermark cuts = new InMemoryEodWatermark();

        EodConfiguration.recordFloorIfNone(cuts, records);
        EodConfiguration.recordFloorIfNone(cuts, records);

        assertThat(cuts.hasFloor()).isTrue();
        assertThat(cuts.floor()).as("the first start's").isEqualTo(41L);
    }

    @Test
    void theClusterCutsEachShardAndAnotherChannelOne() {
        assertThat(EodConfiguration.matchingShards(environment(Map.of()))).isEqualTo(1);
        assertThat(EodConfiguration.matchingShards(environment(Map.of(
                "market.transport.matching-channel.type", "AERON",
                "market.transport.matching-channel.cluster.shards", "4")))).isEqualTo(1);
        assertThat(EodConfiguration.matchingShards(environment(Map.of(
                "market.transport.matching-channel.type", "cluster")))).isEqualTo(1);
        assertThat(EodConfiguration.matchingShards(environment(Map.of(
                "market.transport.matching-channel.type", "CLUSTER",
                "market.transport.matching-channel.cluster.shards", "4")))).isEqualTo(4);
    }

    private static StandardEnvironment environment(final Map<String, Object> settings) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", settings));
        return env;
    }

    @Test
    void theRecordsAreKeptForTheLongestLagOfTheContinuouslySettled() {
        Map<Integer, Integer> lags = Map.of(1, 2, 2, 5, 3, 1);

        assertThat(EodConfiguration.maxContinuousLag(lags, Set.of())).isZero();
        assertThat(EodConfiguration.maxContinuousLag(lags, Set.of(1, 3))).isEqualTo(2);
        assertThat(EodConfiguration.maxContinuousLag(lags, Set.of(1, 2, 3))).isEqualTo(5);
    }

    @Test
    void onlyTheInMemoryRecordsAreReleased() {
        InProcessSettlementCapture capture = mock(InProcessSettlementCapture.class);
        SettlementRecords log = mock(SettlementRecords.class);

        EodConfiguration.release(capture, 12L);
        EodConfiguration.release(log, 12L);

        verify(capture).release(12L);
        verifyNoInteractions(log);
    }

    @Test
    void theEndOfDayRunNamesTheVenuesInstruments() {
        assertThat(EndOfDayConfiguration.instrumentIds(new InstrumentsProperties(null))).isEmpty();
        assertThat(EndOfDayConfiguration.instrumentIds(new InstrumentsProperties(List.of(
                new InstrumentsProperties.InstrumentConfig(3, "A", 1, null, null, null, null, null, null, null, 0,
                        "ORDER", null, null, null, null, null, null, null, null, null, null),
                new InstrumentsProperties.InstrumentConfig(1, "B", 1, null, null, null, null, null, null, null, 0,
                        "ORDER", null, null, null, null, null, null, null, null, null, null)))))
                .containsExactly(3, 1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theRfqCutIsSentWhereTheEngineRuns() {
        Transport<RfqCommand, RfqEvent> rfq = mock(Transport.class);
        when(rfq.send(any())).thenReturn(true, false);

        assertThat(EndOfDayConfiguration.sendRfqCut(null, 20260105L)).isFalse();
        assertThat(EndOfDayConfiguration.sendRfqCut(rfq, 20260105L)).isTrue();
        assertThat(EndOfDayConfiguration.sendRfqCut(rfq, 20260106L)).as("queue full").isFalse();

        org.mockito.ArgumentCaptor<RfqCommand> sent = org.mockito.ArgumentCaptor.forClass(RfqCommand.class);
        verify(rfq, org.mockito.Mockito.times(2)).send(sent.capture());
        assertThat(sent.getAllValues()).extracting(RfqCommand::commandType)
                .containsOnly(RfqCommandType.EOD_CUT.wireValue());
        assertThat(sent.getAllValues()).extracting(RfqCommand::quantity).containsExactly(20260105L, 20260106L);
        verify(rfq, never()).poll();
    }

    @Test
    void theStartUpLineNamesTheAdminCutsTime() {
        EodProperties eod = new EodProperties(null, "17:30", null, null, "ADMIN_CUT", null);

        assertThat(EndOfDayConfiguration.cutDescription(eod, EndOfDayRun.Trigger.ADMIN_CUT)).isEqualTo(" at 17:30");
        assertThat(EndOfDayConfiguration.cutDescription(eod, EndOfDayRun.Trigger.SCHEDULE)).isEmpty();
    }
}
