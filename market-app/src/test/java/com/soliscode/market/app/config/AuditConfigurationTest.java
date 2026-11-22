/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.api.RfqClientIds;
import com.soliscode.market.audit.AuditFeed;
import com.soliscode.market.audit.AuditTradeRecorder;
import com.soliscode.market.audit.BestExecutionFeed;
import com.soliscode.market.audit.MatchingJournalSource;
import com.soliscode.market.audit.RfqJournalSource;
import com.soliscode.market.audit.TradeDateFunction;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ArtioRfqResponsePoller;
import com.soliscode.market.session.RfqIds;
import com.soliscode.market.session.RfqTradeListener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/// T-0307, T-0309: where the audit recorder reads matching's executions and the RFQ trades, and which
/// pollers feed it.
@Tag("unit")
class AuditConfigurationTest {

    private final AuditConfiguration.AuditSources sources =
            new AuditConfiguration.AuditSources(1024, TradeDateFunction.UTC);

    private static AuditConfiguration.MatchingRoute route(final @Nullable EventLogTailerSupplier eventLog,
            final boolean roleDriven, final boolean outbound, final String channelType, final String chroniclePath,
            final String codecType) {
        return new AuditConfiguration.MatchingRoute(eventLog, roleDriven, outbound, channelType, chroniclePath,
                codecType);
    }

    @Test
    void matchingsEventLogIsReadWhereThisProcessHasIt() {
        assertThat(sources.addMatching(route(mock(EventLogTailerSupplier.class), false, true, "IN_PROCESS", "",
                "SBE"))).as("not fed").isFalse();

        assertThat(sources.sources()).singleElement().isInstanceOf(MatchingJournalSource.class);
        assertThat(sources.feed()).isNull();
    }

    @Test
    void roleDrivenWithoutASessionLayerReadsTheTransportsEventsQueue(@TempDir final Path dir) {
        assertThat(sources.addMatching(route(null, true, false, "chronicle", dir.toString(), "TEXT"))).isFalse();
        assertThat(sources.addMatching(route(null, true, false, "CHRONICLE", dir.toString(), "SBE"))).isFalse();

        assertThat(sources.sources()).hasSize(2).allMatch(MatchingJournalSource.class::isInstance);
        assertThat(sources.feed()).isNull();
    }

    @Test
    void theOutboundPollerFeedsWhereNoQueueCanBeRead(@TempDir final Path dir) {
        assertThat(sources.addMatching(route(null, true, true, "CHRONICLE", dir.toString(), "SBE"))).isTrue();

        assertThat(sources.sources()).singleElement().isInstanceOf(AuditFeed.class).isSameAs(sources.feed());
    }

    @Test
    void withNoQueueAndNoSessionLayerNoOrderBookTradeIsRecorded() {
        assertThat(sources.addMatching(route(null, true, false, "AERON", "/q", "SBE"))).isFalse();
        assertThat(sources.addMatching(route(null, true, false, "CHRONICLE", " ", "SBE"))).isFalse();
        assertThat(sources.addMatching(route(null, false, false, "CHRONICLE", "/q", "SBE"))).isFalse();

        assertThat(sources.sources()).isEmpty();
    }

    @Test
    void theRfqTradesAreReadFromTheJournalOnDisk(@TempDir final Path dir) {
        try (RfqStores durable = RfqStores.durable(dir.resolve("events").toString())) {
            assertThat(sources.addRfq(durable, true, RfqClientIds.NONE, 1024)).isNull();
        }

        assertThat(sources.sources()).singleElement().isInstanceOf(RfqJournalSource.class);
        assertThat(sources.feed()).isNull();
    }

    @Test
    void theResponsePollerFeedsTheRfqTradesSharingTheOutboundPollersFeed(@TempDir final Path dir) {
        sources.addMatching(route(null, false, true, "IN_PROCESS", "", "SBE"));
        AuditFeed matchingFeed = sources.feed();

        BestExecutionFeed bestExecution;
        try (RfqStores inMemory = RfqStores.inMemory(64)) {
            bestExecution = sources.addRfq(inMemory, true, RfqClientIds.NONE, 1024);
        }

        assertThat(bestExecution).isNotNull();
        assertThat(sources.feed()).isSameAs(matchingFeed);
        assertThat(sources.sources()).containsExactly(matchingFeed, bestExecution);
    }

    @Test
    void withoutTheResponsePollerNoRfqTradeIsRecorded() {
        assertThat(sources.addRfq(null, false, RfqClientIds.NONE, 1024)).isNull();
        try (RfqStores inMemory = RfqStores.inMemory(64)) {
            assertThat(sources.addRfq(inMemory, false, RfqClientIds.NONE, 1024)).isNull();
        }

        assertThat(sources.sources()).isEmpty();
    }

    @Test
    void aProcessWithNothingToReadRecordsNothing(@TempDir final Path dir) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        EodProperties eod = new EodProperties(dir.toString(), null, null, null, null, null);

        AuditConfiguration.AuditRecording recording = new AuditConfiguration().auditTradeRecorder(
                beans.getBeanProvider(PersistenceProperties.class), eod,
                beans.getBeanProvider(javax.sql.DataSource.class), beans.getBeanProvider(EventLogTailerSupplier.class),
                beans.getBeanProvider(RfqStores.class), beans,
                beans.getBeanProvider(TradingSessions.class), "SINGLE_PROCESS", "IN_PROCESS", "", "SBE", 1024,
                beans.getBeanProvider(RfqIds.class), 1024);

        assertThat(recording.recorder()).isInstanceOf(AuditTradeRecorder.class);
        assertThat(recording.feed()).isNull();
        assertThat(recording.feedMatching()).isFalse();
        assertThat(recording.feedRfq()).isFalse();
        assertThat(recording.bestExecutionFeed()).isNull();
    }

    @Test
    void theSessionLayersPollersMakeTheRecordingFed(@TempDir final Path dir) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("artioOutboundEventPoller", mock(ArtioOutboundEventPoller.class));
        beans.addBean("rfqResponsePoller", mock(ArtioRfqResponsePoller.class));
        EodProperties eod = new EodProperties(dir.toString(), null, null, null, null, null);

        AuditConfiguration.AuditRecording recording = new AuditConfiguration().auditTradeRecorder(
                beans.getBeanProvider(PersistenceProperties.class), eod,
                beans.getBeanProvider(javax.sql.DataSource.class), beans.getBeanProvider(EventLogTailerSupplier.class),
                beans.getBeanProvider(RfqStores.class), beans,
                beans.getBeanProvider(TradingSessions.class), "ROLE_DRIVEN", "IN_PROCESS", "", "SBE", 1024,
                beans.getBeanProvider(RfqIds.class), 1024);

        assertThat(recording.feed()).isNotNull();
        assertThat(recording.feedMatching()).isTrue();
        assertThat(recording.feedRfq()).isTrue();
        assertThat(recording.bestExecutionFeed()).isNotNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void thePollersAreWiredToTheFeedTheyFeed() {
        ArtioOutboundEventPoller outbound = mock(ArtioOutboundEventPoller.class);
        ArtioRfqResponsePoller rfq = mock(ArtioRfqResponsePoller.class);
        AuditFeed feed = new AuditFeed(1024, TradeDateFunction.UTC);
        BestExecutionFeed bestExecution = new BestExecutionFeed(1024, TradeDateFunction.UTC, RfqClientIds.NONE);

        AuditConfiguration.wireFeeds(new AuditConfiguration.AuditRecording(mock(AuditTradeRecorder.class), feed,
                true, true, bestExecution), outbound, rfq);

        verify(outbound).addExecutionListener(any(Consumer.class));
        verify(rfq).addTradeListener(any(RfqTradeListener.class));
        verify(rfq).addBestExecutionListener(any(Consumer.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aRecordingWithoutAFeedOrItsPollersWiresNothing() {
        ArtioOutboundEventPoller outbound = mock(ArtioOutboundEventPoller.class);
        ArtioRfqResponsePoller rfq = mock(ArtioRfqResponsePoller.class);
        AuditFeed feed = new AuditFeed(1024, TradeDateFunction.UTC);

        AuditConfiguration.wireFeeds(new AuditConfiguration.AuditRecording(mock(AuditTradeRecorder.class), null,
                true, true, null), outbound, rfq);
        AuditConfiguration.wireFeeds(new AuditConfiguration.AuditRecording(mock(AuditTradeRecorder.class), feed,
                false, false, null), outbound, rfq);
        AuditConfiguration.wireFeeds(new AuditConfiguration.AuditRecording(mock(AuditTradeRecorder.class), feed,
                true, true, new BestExecutionFeed(1024, TradeDateFunction.UTC, RfqClientIds.NONE)), null, null);

        verify(outbound, never()).addExecutionListener(any(Consumer.class));
        verify(rfq, never()).addTradeListener(any(RfqTradeListener.class));
        verify(rfq, never()).addBestExecutionListener(any(Consumer.class));
    }
}
