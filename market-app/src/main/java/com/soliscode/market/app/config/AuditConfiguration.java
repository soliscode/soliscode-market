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
import java.util.function.Supplier;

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
import com.soliscode.market.audit.TradeDateFunction;
import com.soliscode.market.cluster.RfqClusterMember;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ArtioRfqResponsePoller;
import com.soliscode.market.session.RfqIds;
import com.soliscode.market.session.RfqIdsClientIds;
import com.soliscode.market.session.RfqTradeListener;
import com.soliscode.market.transport.chronicle.ChronicleTransportEventReader;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.text.TextCodec;

import io.aeron.driver.MediaDriver;

/// T-0307 (ADR 049 §4): the audit trade recorder, which writes one record per side of every trade,
/// order book and RFQ, in every topology. One process of a venue records (`market.audit.record`,
/// default `true`; the orchestrator sets it so that one does).
///
/// Each mechanism's executions come from one source:
///
///   - **a queue on disk** this process can tail, with a durable position: matching's event log
///     (persistence, a process that is not orchestrated), or, in an orchestrated process with no
///     session layer, the matching transport's Chronicle events queue;
///   - **a cluster's recorded output,** keyed by each record's identity: every shard's on a matching cluster
///     ([ClusterAuditSource], T-0524), and RFQ's on RFQ's cluster ([RfqAuditSource], T-0617: gateway 1, or the
///     one-host `audit` role with `market.audit.rfq.record`);
///   - else **the pollers' feed** ([AuditFeed]), where this process runs the session layer: the
///     outbound poller's executions, the RFQ response poller's trade legs (Topology A only for RFQ). It never
///     makes them wait; a crash loses what it still holds;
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
    /// @param rfqCluster T-0617: RFQ's cluster as a gateway sees it, where this process is one
    /// @param rfqMember T-0617: this process's member of RFQ's cluster (`LOCAL`): its media driver
    /// @param rfqDriver T-0617: an orchestrated gateway's media driver for RFQ's cluster (`REMOTE`)
    /// @return the recorder and its feeds
    @Bean(destroyMethod = "close")
    public AuditRecording auditTradeRecorder(
            final ObjectProvider<PersistenceProperties> persistence,
            final EodProperties eod,
            final ObjectProvider<DataSource> dataSource,
            final ObjectProvider<EventLogTailerSupplier> tailers,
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
            final ObjectProvider<MatchingChannelCluster> matchingCluster,
            final ObjectProvider<RfqClusterSettings> rfqCluster,
            final ObjectProvider<RfqClusterMember> rfqMember,
            final ObjectProvider<RfqClientDriver> rfqDriver) {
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

        // RFQ trade legs, and (T-0309) each RFQ's best-execution record. T-0617 (ADR 067, section 4): on RFQ's
        // cluster from RFQ's output, by gateway 1 or the audit role; Topology A's from its response poller's feed.
        RfqRoute rfq = rfqRoute(environment, beans);
        BestExecutionFeed bestExecutionFeed = sources.addRfq(rfq == RfqRoute.FEED, new LazyClientIds(rfqIds),
                bestExecutionFeedCapacity);
        RfqOutputReading rfqOutput = null;
        if (rfq == RfqRoute.GATEWAY || rfq == RfqRoute.ROLE) {
            OutputFollower.ForkList forks = OutputFollower.ForkList.parse(
                    environment.getProperty("market.output.resume-after-fork", ""));
            RfqOutputReading reading = rfq == RfqRoute.GATEWAY
                    ? new RfqOutputReading(() -> RfqOutputEvents.settings(rfqCluster.getObject(),
                            RfqClusterConfiguration.aeronDirectory(rfqMember, rfqDriver)))
                    : new RfqOutputReading(environment);
            RfqAuditSource source = new RfqAuditSource(RfqAuditSource.readersOf(reading::settings), forks, dates);
            sources.sources().add(source);
            rfqOutput = reading.withSource(source);
            if (cluster == null) {
                source.release(); // on a matching cluster, once gateway 1 has read its state back
            }
            LOG.info("Audit: RFQ's trades and best-execution records from RFQ's output ({})",
                    rfq == RfqRoute.GATEWAY ? "gateway 1" : "the audit role");
        } else if (rfq == RfqRoute.NONE) {
            LOG.info("Audit: this process records no RFQ trade");
        }
        return new AuditRecording(new AuditTradeRecorder(sources.sources(), store, new AuditMetrics(), BATCH_SIZE,
                BACKOFF_NANOS), sources.feed(), feedMatching, bestExecutionFeed != null, bestExecutionFeed,
                clusterSource, rfqOutput);
    }

    /// T-0617 (ADR 067, section 4): where audit reads RFQ's trades in this process: the one-host `audit` role given
    /// `market.audit.rfq.record`, from RFQ's output; gateway 1 of RFQ's cluster, from RFQ's output; Topology A's
    /// session process, from its response poller; nowhere else (another gateway of RFQ's cluster: gateway 1 records
    /// them all).
    ///
    /// @param environment the settings
    /// @param beans the beans, for the response poller
    /// @return the route
    static RfqRoute rfqRoute(final Environment environment, final ListableBeanFactory beans) {
        if (environment.getProperty("market.audit.rfq.record", Boolean.class, Boolean.FALSE)) {
            return RfqRoute.ROLE;
        }
        if (beans.getBeanNamesForType(ArtioRfqResponsePoller.class, false, false).length == 0) {
            return RfqRoute.NONE;
        }
        RfqClusterSettings.Mode mode = RfqClusterSettings.modeOf(environment);
        if (!mode.clustered()) {
            return RfqRoute.FEED;
        }
        boolean gateway = mode == RfqClusterSettings.Mode.LOCAL || mode == RfqClusterSettings.Mode.REMOTE;
        return gateway && environment.getProperty(RfqClusterSettings.PREFIX + "producer-id", Integer.class, 1) == 1
                ? RfqRoute.GATEWAY : RfqRoute.NONE;
    }

    /// T-0614, T-0617: where audit reads RFQ's trades.
    enum RfqRoute {
        /// The response poller's feed (Topology A).
        FEED,
        /// RFQ's output, with the gateway's cluster settings and media driver (gateway 1 of RFQ's cluster).
        GATEWAY,
        /// RFQ's output, with `market.rfq.output.*` and a media driver of its own (the one-host `audit` role).
        ROLE,
        /// Not here.
        NONE
    }

    /// T-0617: audit's reader of RFQ's output: its settings, read when it first reads, and the media driver of its
    /// own, launched then, where it has one (the `audit` role).
    static final class RfqOutputReading implements AutoCloseable {
        private static final String ROLE = "The audit role (market.audit.rfq.record)";

        private final Supplier<OutputFollower.Settings> settings;
        /// The settings of the `audit` role, whose reader has a media driver of its own; `null` in a gateway.
        private final @Nullable Environment ownDriver;
        private @Nullable RfqAuditSource source;
        private @Nullable MediaDriver driver;
        private OutputFollower.@Nullable Settings read;

        /// A gateway's reading, with its cluster settings and media driver.
        ///
        /// @param settingsArg the reader's settings, read when it first reads
        RfqOutputReading(final Supplier<OutputFollower.Settings> settingsArg) {
            this.settings = settingsArg;
            this.ownDriver = null;
        }

        /// The `audit` role's reading: `market.rfq.output.*`, and a media driver of its own launched when it first
        /// reads.
        ///
        /// @param environment the settings
        /// @throws IllegalStateException if a required `market.rfq.output.*` setting is missing
        RfqOutputReading(final Environment environment) {
            RfqOutputReaderSettings.follower(environment, "unchecked", ROLE); // refused at the start
            this.ownDriver = environment;
            this.settings = () -> {
                MediaDriver launched = RfqOutputReaderSettings.launchDriver(environment, "audit");
                driver = launched;
                return RfqOutputReaderSettings.follower(environment, launched.aeronDirectoryName(), ROLE);
            };
        }

        RfqOutputReading withSource(final RfqAuditSource sourceArg) {
            this.source = sourceArg;
            return this;
        }

        /// The source of RFQ's trades.
        ///
        /// @return the source
        @Nullable RfqAuditSource source() {
            return source;
        }

        /// Whether the reader has a media driver of its own.
        ///
        /// @return whether it has
        boolean ownDriver() {
            return ownDriver != null;
        }

        /// The reader's settings, read (and the media driver of its own launched) the first time.
        ///
        /// @return the settings
        synchronized OutputFollower.Settings settings() {
            OutputFollower.Settings known = read;
            if (known == null) {
                known = settings.get();
                read = known;
            }
            return known;
        }

        @Override
        public synchronized void close() {
            MediaDriver launched = driver;
            driver = null;
            if (launched != null) {
                launched.close();
            }
        }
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

        /// The RFQ trade legs and best-execution records: fed by the RFQ response poller where it runs here.
        ///
        /// @param rfqResponses whether the RFQ response poller runs here
        /// @param clientIds the session layer's RFQ ids
        /// @param bestExecutionFeedCapacity `market.audit.best-execution-feed-capacity`
        /// @return the best-execution feed the poller feeds, or `null` where the poller feeds nothing
        @Nullable BestExecutionFeed addRfq(final boolean rfqResponses, final RfqClientIds clientIds,
                final int bestExecutionFeedCapacity) {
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
    /// @param rfqOutput T-0617: audit's reader of RFQ's output, where it records RFQ from it; `null` elsewhere
    public record AuditRecording(AuditTradeRecorder recorder, @Nullable AuditFeed feed, boolean feedMatching,
                                 boolean feedRfq, @Nullable BestExecutionFeed bestExecutionFeed,
                                 @Nullable ClusterAuditSource clusterSource, @Nullable RfqOutputReading rfqOutput) {

        /// T-0617: audit's source of RFQ's output, released with the matching cluster's.
        ///
        /// @return the source, or `null`
        @Nullable RfqAuditSource rfqSource() {
            RfqOutputReading reading = rfqOutput;
            return reading == null ? null : reading.source();
        }

        /// Closes the media driver of audit's own, if it has one (the recorder's sources close with its run).
        public void close() {
            RfqOutputReading reading = rfqOutput;
            if (reading != null) {
                reading.close();
            }
        }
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
