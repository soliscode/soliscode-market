/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.File;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.RfqClusterMember;
import com.soliscode.market.cluster.RfqClusterTransport;
import com.soliscode.market.cluster.RfqClusteredService;
import com.soliscode.market.cluster.RfqCommandWriter;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.cluster.ShardMember;
import com.soliscode.market.marketdata.MdEventPump;
import com.soliscode.market.matching.InMemoryLeaseManager;
import com.soliscode.market.rfq.QuoteTypeEnforcer;
import com.soliscode.market.rfq.RfqCommandConsumer;
import com.soliscode.market.rfq.RfqEngine;
import com.soliscode.market.rfq.RfqEventPublisher;
import com.soliscode.market.rfq.RfqLeaseHolder;
import com.soliscode.market.rfq.RfqProcessorPool;
import com.soliscode.market.rfq.RfqTradeReporter;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.MutableRfqCommand;

/// T-0614 (ADR 066, section 7): RFQ on a cluster of its own.
///
/// - **A member** (`market.rfq.cluster.mode` `LOCAL` in the application's Topologies B and C, `MEMBER` in an
///   orchestrated `rfq-member` process): [RfqClusterMember] runs [RfqClusteredService], the engine of ADR 065
///   inside it, built here for every service and detached copy ([#engineFactory]).
/// - **A gateway** (`LOCAL` and `REMOTE`): its RFQ commands go to the cluster through [RfqClusterTransport], as
///   its producer; once its epoch is open it sends the start command with the run's settings; its copy of RFQ's
///   output ([RfqOutputCopier]) feeds its journal, which its response poller reads. A request longer than the
///   cluster takes is refused before it is sent.
@Configuration
@Profile({"rfq-active", "rfq-member"})
@ConditionalOnProperty(name = "market.rfq.enabled", havingValue = "true")
public class RfqClusterConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(RfqClusterConfiguration.class);
    /// The stream of the leader's answers to a gateway's RFQ client, beside matching's (`4260 + shard`).
    private static final int EGRESS_STREAM_ID = 4290;
    /// How long a gateway waits for the cluster's epoch, and for its copy to catch up, at its start.
    private static final long START_TIMEOUT_NANOS = TimeUnit.MINUTES.toNanos(2);

    /// Creates the configuration.
    public RfqClusterConfiguration() {
    }

    /// RFQ's cluster as this process sees it.
    ///
    /// @param environment the settings
    /// @param persistence the persistence settings, for a `LOCAL` member's directory
    /// @return the settings
    @Bean
    @Conditional(RfqClusterSettings.Clustered.class)
    public RfqClusterSettings rfqClusterSettings(final Environment environment,
            final PersistenceProperties persistence) {
        return RfqClusterSettings.from(environment, persistence.eventLogPath());
    }

    /// An orchestrated gateway's media driver for RFQ's cluster.
    ///
    /// @param settings RFQ's cluster
    /// @return the driver, launched
    @Bean(destroyMethod = "close")
    @Conditional(RfqClusterSettings.Remote.class)
    public RfqClientDriver rfqClientDriver(final RfqClusterSettings settings) {
        return new RfqClientDriver(settings);
    }

    /// An orchestrated gateway's RFQ lease: always held. RFQ's cluster has no standby engine; the gateway's prints
    /// (gateway 1's) and its risk answers need no lease. The topologies' configurations make it elsewhere.
    ///
    /// @return the lease
    @Bean(name = "rfqLeaseManager")
    @Conditional(RfqClusterSettings.Remote.class)
    public LeaseManager rfqLeaseManager() {
        return new InMemoryLeaseManager();
    }

    /// This process's member of RFQ's cluster.
    ///
    /// @param settings RFQ's cluster
    /// @param rfq the RFQ properties: the engine's capacities
    /// @param environment the settings: the idle strategy
    /// @return the member, started
    @Bean(destroyMethod = "close")
    @Conditional(RfqClusterSettings.Member.class)
    public RfqClusterMember rfqClusterMember(final RfqClusterSettings settings, final RfqProperties rfq,
            final Environment environment) {
        File dir = settings.dir();
        if (dir == null) {
            throw new IllegalStateException("An RFQ cluster member needs its directory");
        }
        ShardMember.Spec spec = new ShardMember.Spec(settings.memberId(), settings.hosts(), settings.basePort(), dir,
                false, environment.getProperty(RfqClusterSettings.PREFIX + "idle", "backoff"),
                settings.leaderHeartbeatTimeoutMs());
        RfqClusteredService service = new RfqClusteredService(engineFactory(rfq),
                "aeron:udp?control-mode=manual", List.of(), ClusterProtocol.OUTPUT_STREAM_ID, settings.outputRing());
        LOG.info("RFQ cluster member {} of {} (base port {}, dir {})", settings.memberId(), settings.hosts(),
                settings.basePort(), dir);
        // ADR 066 (section 1): the consensus module keeps the system's clock (its elections, heartbeats and session
        // timeouts run on it); the service reads the log's time through the venue clock's mapping, which each
        // gateway's start command carries.
        return RfqClusterMember.launch(spec, service);
    }

    /// The engine a member's service runs: its capacities from this process's settings; the run's settings come
    /// with each gateway's start command, and the snapshot.
    ///
    /// @param rfq the RFQ properties
    /// @return the factory
    static RfqClusteredService.EngineFactory engineFactory(final RfqProperties rfq) {
        return (journal, timers) -> {
            QuoteTypeEnforcer quoteTypes = new QuoteTypeEnforcer(false, 1, 1);
            InMemoryLeaseManager held = new InMemoryLeaseManager();
            RfqEngine engine = new RfqEngine(new RfqProcessorPool(rfq.maxConcurrentRfqs(), rfq.maxDealers(),
                    quoteTypes), new RfqCommandConsumer((handler, limit) -> 0), new RfqEventPublisher(journal, held),
                    new BestPriceStrategy(), RfqTradeReporter.none(), new RfqLeaseHolder(held), timers, quoteTypes,
                    rfq.maxConcurrentRfqs(), true, rfq.allowNegotiation(), 0, 0, 0, 0,
                    RfqConfiguration.DEFAULT_MAX_TIMER_SECONDS);
            engine.setClustered(true);
            return engine;
        };
    }

    /// A gateway's RFQ commands to RFQ's cluster: connected, its epoch given, and the start command sent with the
    /// run's settings. Named as Topology A's in-process transport is, so that every sender uses it.
    ///
    /// @param settings RFQ's cluster
    /// @param member this process's member, when the gateway runs one (`LOCAL`): its media driver is used
    /// @param driver an orchestrated gateway's media driver (`REMOTE`)
    /// @param runSettings the run's settings
    /// @param venueClock the venue clock, whose mapping the start command carries (the system's where none is made)
    /// @return the transport
    @Bean(name = "rfqTransport", destroyMethod = "close")
    @Conditional(RfqClusterSettings.Gateway.class)
    public RfqClusterTransport rfqTransport(final RfqClusterSettings settings,
            final ObjectProvider<RfqClusterMember> member, final ObjectProvider<RfqClientDriver> driver,
            final RfqRunSettings runSettings, final ObjectProvider<VenueClock> venueClock) {
        String aeronDirectory = aeronDirectory(member, driver);
        RfqClusterTransport transport = RfqClusterTransport.connect(aeronDirectory, settings.ingressEndpoints(),
                "aeron:udp?endpoint=" + settings.host() + ":0", EGRESS_STREAM_ID, settings.producerId());
        if (!transport.awaitEpoch(START_TIMEOUT_NANOS)) {
            transport.close();
            throw new IllegalStateException("RFQ's cluster gave producer " + settings.producerId()
                    + " no epoch in time");
        }
        VenueClock clock = venueClock.getIfAvailable(() -> VenueClock.SYSTEM);
        if (!transport.send(startCommand(settings.producerId(), runSettings, clock))) {
            throw new IllegalStateException("RFQ's cluster did not take the start command");
        }
        // A clock moved or sped up while the venue runs: the mapping is sent again with the run's settings.
        clock.onAdjust(() -> {
            if (!transport.send(startCommand(settings.producerId(), runSettings, clock))) {
                LOG.error("RFQ's cluster did not take the venue clock's new mapping: RFQ's times follow the old one "
                        + "until the gateway's next start");
            }
        });
        LOG.info("RFQ gateway: producer {} of RFQ's cluster {}, epoch {}", settings.producerId(),
                settings.ingressEndpoints(), transport.epoch());
        return transport;
    }

    /// ADR 066 (sections 1 and 5): a gateway's start command: its producer (in the session), the run's settings (their
    /// restart mode decides how a new epoch's sessions are cleared) and the venue clock's mapping now (the venue time
    /// at this real instant, the instant, and the rate), through which RFQ's service reads the log's time.
    ///
    /// @param producer the gateway's producer id
    /// @param runSettings the run's settings
    /// @param clock the venue clock
    /// @return the command
    static MutableRfqCommand startCommand(final int producer, final RfqRunSettings runSettings,
            final VenueClock clock) {
        long realMs = RealTime.millis();
        MutableRfqCommand start = new MutableRfqCommand().commandType(RfqCommandType.VENUE_RESTARTED.wireValue())
                .sessionId(producer << 16).runSettings(runSettings);
        start.bidPrice(clock.venueMillisAt(realMs)).askPrice(realMs).quantity(Double.doubleToRawLongBits(clock.rate()));
        return start;
    }

    /// The gateway's refusal of a request longer than RFQ's cluster takes, before it is sent (ADR 066, section 3).
    ///
    /// @param acceptor the acceptor
    /// @param transport the gateway's transport, made first
    /// @return the limit, set on the acceptor
    @Bean
    @Conditional(RfqClusterSettings.Gateway.class)
    public RfqRequestLimit rfqRequestLimit(final ArtioMarketAcceptor acceptor, final RfqClusterTransport transport) {
        acceptor.setRfqRequestLimit(command -> {
            int length = ClusterProtocol.HEADER_LENGTH + RfqCommandWriter.bodyLength(command);
            return length > RfqProtocol.MAX_REQUEST_LENGTH ? length : 0;
        }, RfqProtocol.MAX_REQUEST_LENGTH);
        return new RfqRequestLimit(RfqProtocol.MAX_REQUEST_LENGTH);
    }

    /// The longest RFQ request a gateway sends RFQ's cluster.
    ///
    /// @param bytes the length, header included
    public record RfqRequestLimit(int bytes) {
    }

    /// The gateway's copy of RFQ's output, caught up before the response poller starts; gateway 1 prints RFQ's
    /// trades to market data.
    ///
    /// @param settings RFQ's cluster
    /// @param member this process's member (`LOCAL`): its media driver is used
    /// @param driver an orchestrated gateway's media driver (`REMOTE`)
    /// @param rfqStores the gateway's journal
    /// @param tradeReporter the market-data prints
    /// @param transport the gateway's transport, connected first
    /// @param mdEventPump the market-data pump, where market data runs in this process: RFQ's prints go to it
    /// @return the copier, caught up
    @Bean(destroyMethod = "close")
    @Conditional(RfqClusterSettings.Gateway.class)
    RfqOutputCopier rfqOutputCopier(final RfqClusterSettings settings, final ObjectProvider<RfqClusterMember> member,
            final ObjectProvider<RfqClientDriver> driver, final RfqStores rfqStores,
            final RfqTradeReporter tradeReporter, final RfqClusterTransport transport,
            final ObjectProvider<MdEventPump> mdEventPump) {
        String aeronDirectory = aeronDirectory(member, driver);
        RfqOutputCopier copier = new RfqOutputCopier(RfqOutputCopier.followerSettings(settings, aeronDirectory),
                rfqStores.journal(), printsFor(settings.producerId(), tradeReporter, mdEventPump.getIfAvailable()));
        copier.start();
        awaitCopy(copier::caughtUp, copier::failure, copier::close, START_TIMEOUT_NANOS);
        // A new gateway's poller reports from the copy's end: what came before was the venue's before it.
        rfqStores.recoveredTail(rfqStores.journal().lastPosition());
        LOG.info("RFQ gateway: {} event(s) of RFQ's output copied at the start", copier.copied());
        return copier;
    }

    /// Where a gateway prints RFQ trades: gateway 1, into its market-data pump; nowhere on the others. Gateway 1
    /// says so where market data runs in another process (T-0617).
    ///
    /// @param producerId the gateway's number
    /// @param tradeReporter the trade reporter
    /// @param mdEventPump the market-data pump in this process, or `null`
    /// @return the reporter the copier prints with
    static RfqTradeReporter printsFor(final int producerId, final RfqTradeReporter tradeReporter,
            final @Nullable MdEventPump mdEventPump) {
        if (producerId != 1) {
            return RfqTradeReporter.none();
        }
        if (mdEventPump == null) {
            LOG.warn("RFQ trades are not printed to market data: market data runs in another process, which reads no "
                    + "RFQ output until T-0617");
        }
        return tradeReporter;
    }

    /// Waits for the copy to catch up, refusing the start if it fails (before or as it catches up) or takes longer
    /// than the time-out.
    ///
    /// @param caughtUp whether the copy has caught up
    /// @param failure why the copy stopped, or `null`
    /// @param close closes the copy, before the start is refused
    /// @param timeoutNanos the time-out
    static void awaitCopy(final BooleanSupplier caughtUp, final Supplier<@Nullable String> failure,
            final Runnable close, final long timeoutNanos) {
        long deadline = System.nanoTime() + timeoutNanos;
        while (!caughtUp.getAsBoolean() && failure.get() == null && System.nanoTime() - deadline < 0) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        String stopped = failure.get();
        if (stopped != null || !caughtUp.getAsBoolean()) {
            close.run();
            throw new IllegalStateException("RFQ's output was not copied: "
                    + (stopped != null ? stopped : "not caught up in time"));
        }
    }

    private static String aeronDirectory(final ObjectProvider<RfqClusterMember> member,
            final ObjectProvider<RfqClientDriver> driver) {
        RfqClusterMember local = member.getIfAvailable();
        if (local != null) {
            return local.spec().aeronDirectory();
        }
        RfqClientDriver own = driver.getIfAvailable();
        if (own == null) {
            throw new IllegalStateException("An RFQ gateway with no media driver: neither a member nor its own");
        }
        return own.directory();
    }
}
