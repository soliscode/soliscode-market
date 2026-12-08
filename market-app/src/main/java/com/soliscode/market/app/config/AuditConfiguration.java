/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.api.Codec;
import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqClientIds;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.audit.AuditFeed;
import com.soliscode.market.audit.AuditMetrics;
import com.soliscode.market.audit.AuditSource;
import com.soliscode.market.audit.AuditStore;
import com.soliscode.market.audit.AuditTradeRecorder;
import com.soliscode.market.audit.BestExecutionFeed;
import com.soliscode.market.audit.MatchingJournalSource;
import com.soliscode.market.audit.RfqJournalSource;
import com.soliscode.market.audit.TradeDateFunction;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ArtioRfqResponsePoller;
import com.soliscode.market.session.RfqIds;
import com.soliscode.market.session.RfqIdsClientIds;
import com.soliscode.market.session.RfqTradeListener;
import com.soliscode.market.transport.chronicle.ChronicleTransportEventReader;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.text.TextCodec;

/// T-0307 (ADR 049 §4): the audit trade recorder, which writes one record per side of every trade,
/// order book and RFQ, in every topology. One process of a venue records (`market.audit.record`,
/// default `true`; the orchestrator sets it so that one does).
///
/// Each mechanism's executions come from one source:
///
///   - **a queue on disk** this process can tail, with a durable position: matching's event log
///     (persistence, a process that is not orchestrated), or, in an orchestrated process with no
///     session layer, the matching transport's Chronicle events queue; the RFQ event journal on
///     disk (persistence);
///   - else **the pollers' feed** ([AuditFeed]), where this process runs the session layer: the
///     outbound poller's executions, the RFQ response poller's trade legs. It never makes them
///     wait; a crash loses what it still holds (Topology A, and Topology C until #367);
///   - else none, with a WARN: audit then records nothing of that mechanism here.
///
/// Records go to the `market_trade_records` table where persistence is on and a DataSource exists,
/// else to daily files in `{market.eod.output-dir}/audit`.
@Configuration
@Profile({"audit", "session-active"})
@ConditionalOnProperty(name = "market.audit.record", havingValue = "true", matchIfMissing = true)
public class AuditConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(AuditConfiguration.class);
    private static final int BATCH_SIZE = 256;
    private static final long BACKOFF_NANOS = TimeUnit.SECONDS.toNanos(1);

    /// Creates audit configuration.
    public AuditConfiguration() {}

    /// The recorder, with its sources chosen for this process.
    ///
    /// @param persistence persistence properties
    /// @param eod end-of-day properties (the audit directory)
    /// @param dataSource the venue's database, where there is one
    /// @param tailers matching's event log readers, where persistence is on (not orchestrated)
    /// @param rfqStores the RFQ stores, where RFQ runs here
    /// @param beans the bean definitions: whether the pollers run here, read without creating them (they
    ///        would bring beans forward, before the configuration database is migrated)
    /// @param tradingSessions the trading dates
    /// @param topology `market.topology`
    /// @param channelType `market.transport.matching-channel.type`
    /// @param chroniclePath `market.transport.matching-channel.chronicle-path`
    /// @param codecType `market.codec.type`
    /// @param feedCapacity `market.audit.feed-capacity`
    /// @param rfqIds the session layer's RFQ ids, where it runs here: the client ids of the
    ///        best-execution records, read lazily on the recorder's thread (T-0309)
    /// @param bestExecutionFeedCapacity `market.audit.best-execution-feed-capacity`
    /// @param environment the settings (T-0524: a matching cluster's replay endpoint and shards)
    /// @param matchingCluster the matching cluster's channel, on a cluster
    /// @return the recorder and its feeds
    @Bean(destroyMethod = "")
    public AuditRecording auditTradeRecorder(
            final ObjectProvider<PersistenceProperties> persistence,
            final EodProperties eod,
            final ObjectProvider<DataSource> dataSource,
            final ObjectProvider<EventLogTailerSupplier> tailers,
            final ObjectProvider<RfqStores> rfqStores,
            final ListableBeanFactory beans,
            final ObjectProvider<TradingSessions> tradingSessions,
            final @Value("${market.topology:SINGLE_PROCESS}") String topology,
            final @Value("${market.transport.matching-channel.type:IN_PROCESS}") String channelType,
            final @Value("${market.transport.matching-channel.chronicle-path:}") String chroniclePath,
            final @Value("${market.codec.type:SBE}") String codecType,
            final @Value("${market.audit.feed-capacity:65536}") int feedCapacity,
            final ObjectProvider<RfqIds> rfqIds,
            final @Value("${market.audit.best-execution-feed-capacity:4096}") int bestExecutionFeedCapacity,
            final Environment environment,
            final ObjectProvider<MatchingChannelCluster> matchingCluster) {
        // T-0309: the recorder and the admin API's reader choose the store the same way (AuditStores).
        AuditStore store = AuditStores.store(persistence.getIfAvailable(), dataSource.getIfAvailable(), eod);
        TradeDateFunction dates = tradeDates(tradingSessions.getIfAvailable());
        boolean roleDriven = "ROLE_DRIVEN".equalsIgnoreCase(topology);
        AuditSources sources = new AuditSources(feedCapacity, dates);

        // Matching's executions. T-0524 (ADR 063, section 2): on a matching cluster, every shard's output, read by
        // gateway 1 alone; never the pollers' feed there.
        MatchingChannelCluster cluster = EodConfiguration.isCluster(environment) ? matchingCluster.getIfAvailable()
                : null;
        ClusterAuditSource clusterSource = null;
        boolean feedMatching = false;
        if (cluster != null) {
            clusterSource = clusterSource(environment, cluster, dates);
            if (clusterSource != null) {
                sources.sources().add(clusterSource);
            }
        } else {
            EventLogTailerSupplier eventLog = roleDriven ? null : tailers.getIfAvailable();
            boolean outbound = beans.getBeanNamesForType(ArtioOutboundEventPoller.class, false, false).length > 0;
            feedMatching = sources.addMatching(
                    new MatchingRoute(eventLog, roleDriven, outbound, channelType, chroniclePath, codecType));
        }

        // RFQ trade legs. T-0614 (ADR 066, section 7): on RFQ's cluster every gateway copies RFQ's output, and gateway
        // 1 alone records it, until T-0617.
        RfqRoute rfq = rfqRoute(environment, rfqStores, beans);
        // T-0309: and each RFQ's best-execution record, by the same route.
        BestExecutionFeed bestExecutionFeed = sources.addRfq(rfq.stores(), rfq.responses(), new LazyClientIds(rfqIds),
                bestExecutionFeedCapacity);
        return new AuditRecording(new AuditTradeRecorder(sources.sources(), store, new AuditMetrics(), BATCH_SIZE,
                BACKOFF_NANOS), sources.feed(), feedMatching, bestExecutionFeed != null, bestExecutionFeed,
                clusterSource);
    }

    /// T-0614 (ADR 066, section 7): where audit reads RFQ's trades in this process: its journal and whether its
    /// response poller feeds them; neither in a gateway of RFQ's cluster other than gateway 1, which records them all.
    ///
    /// @param environment the settings
    /// @param rfqStores the RFQ stores, where RFQ runs
    /// @param beans the beans, for the response poller
    /// @return the route
    static RfqRoute rfqRoute(final Environment environment, final ObjectProvider<RfqStores> rfqStores,
            final ListableBeanFactory beans) {
        boolean here = !RfqClusterSettings.modeOf(environment).clustered()
                || environment.getProperty(RfqClusterSettings.PREFIX + "producer-id", Integer.class, 1) == 1;
        if (!here) {
            return new RfqRoute(null, false);
        }
        return new RfqRoute(rfqStores.getIfAvailable(),
                beans.getBeanNamesForType(ArtioRfqResponsePoller.class, false, false).length > 0);
    }

    /// T-0614: where audit reads RFQ's trades.
    ///
    /// @param stores the RFQ stores, or `null` for none
    /// @param responses whether the response poller feeds them
    record RfqRoute(@Nullable RfqStores stores, boolean responses) {
    }

    /// T-0524 (ADR 063, section 2): audit's source of every shard's output, in gateway 1; `null` in another
    /// gateway, which records no order-book trade, and in gateway 1 without its replay endpoint (with a WARN).
    ///
    /// @param environment the settings: the replay endpoint, the shards' members, the forks to take up at
    /// @param cluster the matching cluster's channel
    /// @param dates the trading dates
    /// @return the source, or `null`
    static @Nullable ClusterAuditSource clusterSource(final Environment environment,
            final MatchingChannelCluster cluster, final TradeDateFunction dates) {
        int gateway = cluster.settings().producerId();
        if (gateway != 1) {
            LOG.info("Audit: gateway {} records no order-book trade: gateway 1 records every shard's output", gateway);
            return null;
        }
        if (environment.getProperty(ClusterSettlementSources.PREFIX + "replay-endpoint", "").isBlank()) {
            // Not a refusal (none was decided for it): audit records no order-book trade here, and says so, as it
            // does where it has no source. The orchestrator gives gateway 1 the endpoint.
            LOG.warn("Audit: gateway 1 records no order-book trade: market.eod.replay-endpoint is not set, where the "
                    + "members' archives send its replays of each shard's output (ADR 063)");
            return null;
        }
        String aeronDirectory = cluster.aeron().context().aeronDirectoryName();
        OutputFollower.Settings read = ClusterSettlementSources.settings(environment, aeronDirectory,
                "audit on a matching cluster (gateway 1)");
        OutputFollower.ForkList forks = OutputFollower.ForkList.parse(
                environment.getProperty("market.output.resume-after-fork", ""));
        return new ClusterAuditSource(() -> read, forks, dates);
    }

    /// Where audit could read matching's executions in this process ([AuditSources#addMatching]).
    ///
    /// @param eventLog matching's event log, where this process reads it (not ROLE_DRIVEN)
    /// @param roleDriven whether the topology is ROLE_DRIVEN
    /// @param outbound whether the outbound poller runs here
    /// @param channelType `market.transport.matching-channel.type`
    /// @param chroniclePath `market.transport.matching-channel.chronicle-path`
    /// @param codecType `market.codec.type`
    record MatchingRoute(@Nullable EventLogTailerSupplier eventLog, boolean roleDriven, boolean outbound,
                         String channelType, String chroniclePath, String codecType) {
    }

    /// The sources the recorder reads, and the pollers' feed once one of them needs it.
    static final class AuditSources {
        private final List<AuditSource> sources = new ArrayList<>();
        private final int feedCapacity;
        private final TradeDateFunction dates;
        private @Nullable AuditFeed feed;

        AuditSources(final int feedCapacityArg, final TradeDateFunction datesArg) {
            this.feedCapacity = feedCapacityArg;
            this.dates = datesArg;
        }

        List<AuditSource> sources() {
            return sources;
        }

        @Nullable AuditFeed feed() {
            return feed;
        }

        /// Matching's executions: from its event log; else, ROLE_DRIVEN with no session layer here,
        /// from the matching transport's Chronicle events queue; else fed by the outbound poller.
        ///
        /// @param route where they could be read
        /// @return whether the outbound poller feeds them
        boolean addMatching(final MatchingRoute route) {
            EventLogTailerSupplier eventLog = route.eventLog();
            if (eventLog != null) {
                sources.add(new MatchingJournalSource(eventLog::openAt, dates));
                LOG.info("Audit: order-book trades from matching's event log");
                return false;
            }
            if (route.roleDriven() && !route.outbound() && "CHRONICLE".equalsIgnoreCase(route.channelType())
                    && !route.chroniclePath().isBlank()) {
                Path events = Path.of(route.chroniclePath()).resolve("events");
                Codec<MatchingCommand, MatchingEvent> codec = "TEXT".equalsIgnoreCase(route.codecType())
                        ? new TextCodec() : new SbeCodec();
                sources.add(new MatchingJournalSource(after -> new ChronicleTransportEventReader(events, codec, after),
                        dates));
                LOG.info("Audit: order-book trades from the matching transport's events queue {}", events);
                return false;
            }
            if (route.outbound()) {
                ensureFeed();
                LOG.info("Audit: order-book trades fed by the outbound poller (not durable across a crash)");
                return true;
            }
            LOG.warn("Audit: this process records no order-book trade: no queue it can tail, and no session layer "
                    + "(audit trade records come from the session process until #367)");
            return false;
        }

        /// The RFQ trade legs and best-execution records: from the RFQ event journal where it is on
        /// disk; else fed by the RFQ response poller where it runs here.
        ///
        /// @param rfq the RFQ stores, where RFQ runs
        /// @param rfqResponses whether the RFQ response poller runs here
        /// @param clientIds the session layer's RFQ ids
        /// @param bestExecutionFeedCapacity `market.audit.best-execution-feed-capacity`
        /// @return the best-execution feed the poller feeds, or `null` where the poller feeds nothing
        @Nullable BestExecutionFeed addRfq(final @Nullable RfqStores rfq, final boolean rfqResponses,
                final RfqClientIds clientIds, final int bestExecutionFeedCapacity) {
            if (rfq != null && rfq.isDurable()) {
                sources.add(new RfqJournalSource(rfq.journal(), dates, clientIds));
                LOG.info("Audit: RFQ trades and best-execution records from the RFQ event journal");
                return null;
            }
            if (!rfqResponses) {
                return null;
            }
            ensureFeed();
            BestExecutionFeed bestExecutionFeed = new BestExecutionFeed(bestExecutionFeedCapacity, dates, clientIds);
            sources.add(bestExecutionFeed);
            LOG.info("Audit: RFQ trades and best-execution records fed by the RFQ response poller "
                    + "(not durable across a crash)");
            return bestExecutionFeed;
        }

        /// The pollers' feed, made and added to the sources once.
        private void ensureFeed() {
            if (feed == null) {
                AuditFeed f = new AuditFeed(feedCapacity, dates);
                feed = f;
                sources.add(f);
            }
        }
    }

    /// T-0309: the session layer's RFQ ids, looked up when the recorder first needs them (the bean is
    /// not brought forward), [RfqClientIds#NONE] where the session layer does not run here.
    private static final class LazyClientIds implements RfqClientIds {
        private final ObjectProvider<RfqIds> provider;
        private volatile @Nullable RfqClientIds delegate;

        LazyClientIds(final ObjectProvider<RfqIds> providerArg) {
            this.provider = providerArg;
        }

        private RfqClientIds ids() {
            RfqClientIds d = delegate;
            if (d == null) {
                RfqIds found = provider.getIfAvailable();
                d = found != null ? new RfqIdsClientIds(found) : RfqClientIds.NONE;
                delegate = d;
            }
            return d;
        }

        @Override
        public @Nullable String requesterCompId(final long rfqId) {
            return ids().requesterCompId(rfqId);
        }

        @Override
        public @Nullable String quoteReqId(final long rfqId) {
            return ids().quoteReqId(rfqId);
        }

        @Override
        public @Nullable String compIdOf(final int participantId) {
            return ids().compIdOf(participantId);
        }

        @Override
        public @Nullable String dealerCompIdOfQuote(final long quoteId) {
            return ids().dealerCompIdOfQuote(quoteId);
        }

        @Override
        public @Nullable String dealerQuoteId(final long quoteId) {
            return ids().dealerQuoteId(quoteId);
        }
    }

    /// T-0307: the recorder, and the pollers' feed when it has one, with which pollers feed it.
    ///
    /// @param recorder the recorder
    /// @param feed the pollers' feed, or `null`
    /// @param feedMatching whether the outbound poller feeds it
    /// @param feedRfq whether the RFQ response poller feeds it
    /// @param bestExecutionFeed T-0309: the RFQ response poller's feed of best-execution records, or
    ///        `null` where audit reads the RFQ journal itself (or no RFQ runs here)
    /// @param clusterSource T-0524: on a matching cluster, gateway 1's source of every shard's output, released once
    ///        the gateway has read its state back; `null` elsewhere
    public record AuditRecording(AuditTradeRecorder recorder, @Nullable AuditFeed feed, boolean feedMatching,
                                 boolean feedRfq, @Nullable BestExecutionFeed bestExecutionFeed,
                                 @Nullable ClusterAuditSource clusterSource) {
    }

    /// Once every bean is made, the pollers feed the recorder (where it takes their feed), before
    /// logons are taken.
    ///
    /// @param recording the recorder and its feed
    /// @param outboundPoller the outbound poller
    /// @param rfqPoller the RFQ response poller
    /// @return the hook
    @Bean
    public SmartInitializingSingleton auditFeedWiring(final AuditRecording recording,
            final ObjectProvider<ArtioOutboundEventPoller> outboundPoller,
            final ObjectProvider<ArtioRfqResponsePoller> rfqPoller) {
        return () -> wireFeeds(recording, outboundPoller.getIfAvailable(), rfqPoller.getIfAvailable());
    }

    /// The pollers feed the recorder, where it takes their feed ([#auditFeedWiring]).
    ///
    /// @param recording the recorder and its feed
    /// @param outbound the outbound poller, where it runs here
    /// @param rfq the RFQ response poller, where it runs here
    static void wireFeeds(final AuditRecording recording, final @Nullable ArtioOutboundEventPoller outbound,
            final @Nullable ArtioRfqResponsePoller rfq) {
        BestExecutionFeed bestExecution = recording.bestExecutionFeed();
        if (bestExecution != null && rfq != null) {
            rfq.addBestExecutionListener(bestExecution::offer);
        }
        AuditFeed feed = recording.feed();
        if (feed == null) {
            return;
        }
        if (recording.feedMatching() && outbound != null) {
            outbound.addExecutionListener(feed::offerMatching);
        }
        if (recording.feedRfq() && rfq != null) {
            rfq.addTradeListener(new RfqTradeListener() {
                @Override
                public void onJournaled(final RfqEvent event, final long position) {
                    feed.offerRfq(event);
                }
            });
        }
    }

    /// Runs the recorder on its own thread from the context's start to its stop, again after each
    /// start (a context stopped and started again: the test framework pauses a cached context).
    ///
    /// @param recording the recorder
    /// @return the lifecycle
    @Bean
    public SmartLifecycle auditTradeRecorderLifecycle(final AuditRecording recording) {
        final AuditTradeRecorder recorder = recording.recorder();
        return new SmartLifecycle() {
            private @Nullable Thread thread;
            // A run whose stop outlasted its wait: the next start waits for it to end first, so that
            // two threads never run the recorder.
            private @Nullable Thread stopping;

            @Override
            public void start() {
                Thread old = stopping;
                if (old != null) {
                    LOG.warn("Audit: waiting for the recorder's last run to end before it runs again");
                    try {
                        old.join();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    stopping = null;
                }
                recorder.resume();
                Thread t = new Thread(recorder, "audit-consumer");
                t.setDaemon(true);
                t.start();
                thread = t;
            }

            @Override
            public void stop() {
                recorder.stop();
                Thread t = thread;
                if (t != null) {
                    try {
                        t.join(TimeUnit.SECONDS.toMillis(5));
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    if (t.isAlive()) {
                        LOG.warn("Audit: the recorder's run has not ended 5 s after its stop");
                        stopping = t;
                    }
                }
                thread = null;
            }

            @Override
            public boolean isRunning() {
                return thread != null;
            }
        };
    }

    private static TradeDateFunction tradeDates(final @Nullable TradingSessions sessions) {
        if (sessions == null) {
            return TradeDateFunction.UTC;
        }
        return (instrumentId, epochMs) -> {
            LocalDate date = sessions.tradingDateAt(instrumentId, Instant.ofEpochMilli(epochMs));
            return date.getYear() * 10_000 + date.getMonthValue() * 100 + date.getDayOfMonth();
        };
    }

}
