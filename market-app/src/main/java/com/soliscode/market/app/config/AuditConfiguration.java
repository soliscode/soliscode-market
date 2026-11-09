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
            final @Value("${market.audit.best-execution-feed-capacity:4096}") int bestExecutionFeedCapacity) {
        // T-0309: the recorder and the admin API's reader choose the store the same way (AuditStores).
        AuditStore store = AuditStores.store(persistence.getIfAvailable(), dataSource.getIfAvailable(), eod);
        TradeDateFunction dates = tradeDates(tradingSessions.getIfAvailable());
        boolean roleDriven = "ROLE_DRIVEN".equalsIgnoreCase(topology);
        List<AuditSource> sources = new ArrayList<>();
        AuditFeed[] feed = new AuditFeed[1];
        boolean feedMatching = false;
        boolean feedRfq = false;

        // Matching's executions.
        EventLogTailerSupplier eventLog = roleDriven ? null : tailers.getIfAvailable();
        boolean outbound = beans.getBeanNamesForType(ArtioOutboundEventPoller.class, false, false).length > 0;
        if (eventLog != null) {
            sources.add(new MatchingJournalSource(eventLog::openAt, dates));
            LOG.info("Audit: order-book trades from matching's event log");
        } else if (roleDriven && !outbound && "CHRONICLE".equalsIgnoreCase(channelType)
                && !chroniclePath.isBlank()) {
            Path events = Path.of(chroniclePath).resolve("events");
            Codec<MatchingCommand, MatchingEvent> codec = "TEXT".equalsIgnoreCase(codecType)
                    ? new TextCodec() : new SbeCodec();
            sources.add(new MatchingJournalSource(after -> new ChronicleTransportEventReader(events, codec, after),
                    dates));
            LOG.info("Audit: order-book trades from the matching transport's events queue {}", events);
        } else if (outbound) {
            feed(feed, feedCapacity, dates, sources);
            feedMatching = true;
            LOG.info("Audit: order-book trades fed by the outbound poller (not durable across a crash)");
        } else {
            LOG.warn("Audit: this process records no order-book trade: no queue it can tail, and no session layer "
                    + "(audit trade records come from the session process until #367)");
        }

        // RFQ trade legs.
        RfqStores rfq = rfqStores.getIfAvailable();
        boolean rfqResponses = beans.getBeanNamesForType(ArtioRfqResponsePoller.class, false, false).length > 0;
        // T-0309: and each RFQ's best-execution record, by the same route.
        RfqClientIds clientIds = new LazyClientIds(rfqIds);
        BestExecutionFeed bestExecutionFeed = null;
        if (rfq != null && rfq.isDurable()) {
            sources.add(new RfqJournalSource(rfq.journal(), dates, clientIds));
            LOG.info("Audit: RFQ trades and best-execution records from the RFQ event journal");
        } else if (rfqResponses) {
            feed(feed, feedCapacity, dates, sources);
            feedRfq = true;
            bestExecutionFeed = new BestExecutionFeed(bestExecutionFeedCapacity, dates, clientIds);
            sources.add(bestExecutionFeed);
            LOG.info("Audit: RFQ trades and best-execution records fed by the RFQ response poller "
                    + "(not durable across a crash)");
        }
        return new AuditRecording(new AuditTradeRecorder(sources, store, new AuditMetrics(), BATCH_SIZE,
                BACKOFF_NANOS), feed[0], feedMatching, feedRfq, bestExecutionFeed);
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
    public record AuditRecording(AuditTradeRecorder recorder, @Nullable AuditFeed feed, boolean feedMatching,
                                 boolean feedRfq, @Nullable BestExecutionFeed bestExecutionFeed) {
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
        return () -> {
            BestExecutionFeed bestExecution = recording.bestExecutionFeed();
            ArtioRfqResponsePoller responses = rfqPoller.getIfAvailable();
            if (bestExecution != null && responses != null) {
                responses.addBestExecutionListener(bestExecution::offer);
            }
            AuditFeed feed = recording.feed();
            if (feed == null) {
                return;
            }
            ArtioOutboundEventPoller outbound = outboundPoller.getIfAvailable();
            if (recording.feedMatching() && outbound != null) {
                outbound.addExecutionListener(feed::offerMatching);
            }
            ArtioRfqResponsePoller rfq = rfqPoller.getIfAvailable();
            if (recording.feedRfq() && rfq != null) {
                rfq.addTradeListener(new RfqTradeListener() {
                    @Override
                    public void onJournaled(final RfqEvent event, final long position) {
                        feed.offerRfq(event);
                    }
                });
            }
        };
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

    private static AuditFeed feed(final AuditFeed[] holder, final int capacity, final TradeDateFunction dates,
                                  final List<AuditSource> sources) {
        AuditFeed f = holder[0];
        if (f == null) {
            f = new AuditFeed(capacity, dates);
            holder[0] = f;
            sources.add(f);
        }
        return f;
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
