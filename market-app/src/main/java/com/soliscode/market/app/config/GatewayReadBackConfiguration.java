/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.aggregation.ReadBackClient;
import com.soliscode.market.aggregation.ReadBackProtocol.Answer;
import com.soliscode.market.aggregation.ReadBackProtocol.Heading;
import com.soliscode.market.aggregation.ReadBackProtocol.RecordId;
import com.soliscode.market.aggregation.ReadBackProtocol.State;
import com.soliscode.market.aggregation.ReadBackProtocol.TailReport;
import com.soliscode.market.aggregation.TotalsClient;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.cluster.ShardFreshness;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.ExecIdGenerator;
import com.soliscode.market.session.FirmOpenOrderTracker;
import com.soliscode.market.session.GatewayAssignment;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.OpenOrderTrackers;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.PositionFillHandler;
import com.soliscode.market.session.PositionStore;
import com.soliscode.market.session.PreTradeValidator;
import com.soliscode.market.session.RestingOrderCounts;
import com.soliscode.market.session.SessionOutboundWriter;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.WaitingReports;

import io.aeron.Aeron;
import io.micrometer.core.instrument.MeterRegistry;
import uk.co.real_logic.artio.session.Session;

/// T-0513 (ADR 056, section 4) — a gateway on a matching cluster reads its state back from an
/// aggregation replica before it binds an acceptor: at its start, and, for a cold spare, when it is
/// named active ([GatewayReadBack]).
///
/// | Key | Default | |
/// |-----|---------|---|
/// | `market.session.read-back.replicas` | none: required | each replica's endpoint for gateways, `host:port,...` |
/// | `market.session.read-back.allow-incomplete` | `false` | whether an incomplete replica may be read |
/// | `market.session.read-back.kept-records` | 1,000,000 | the most events of a shard kept during the read-back |
/// | `market.session.after-gateway-loss` | `reset` | what a session does after its gateway is lost; the only value |
///
/// The orchestrator's `ManifestHostResolver` sets the replicas for both session roles.
@Configuration
@Profile("session-active")
@ConditionalOnProperty(name = "market.transport.matching-channel.type", havingValue = "CLUSTER")
public class GatewayReadBackConfiguration {

    static final String PREFIX = "market.session.read-back.";
    static final String AFTER_LOSS = "market.session.after-gateway-loss";
    /// How long one request to a replica may take: a state of a million orders is some hundred megabytes.
    private static final long ANSWER_NANOS = TimeUnit.SECONDS.toNanos(60);
    /// How long a Logon waits for its session's reports before it is refused.
    private static final Duration TAIL_TIMEOUT = Duration.ofSeconds(5);
    private static final long GIVE_SECONDS = 30;
    /// How many times a FIXP session's tail is asked for at the start, each for [#GIVE_SECONDS].
    private static final int GIVE_TRIES = 3;
    /// The threads that fetch the sessions' tails at their Logons.
    private static final int TAIL_THREADS = 8;
    private static final Logger LOG = LoggerFactory.getLogger(GatewayReadBackConfiguration.class);

    /// Creates the configuration.
    public GatewayReadBackConfiguration() {
    }

    /// The read-back. It needs the outbound poller, whose thread polls the shards' output.
    ///
    /// @param environment the venue's configuration
    /// @param cluster the connection to the matching shards
    /// @param poller the outbound event poller (running)
    /// @param store the gateway's order contexts
    /// @param exposure the sessions' open exposure, where it is tracked
    /// @param resting the resting-order counts, where they are kept
    /// @param instruments the instruments (an order's symbol)
    /// @param acceptor the order-entry acceptor
    /// @param execIds the `ExecID`s of the gateway's own reports
    /// @param expiries the good-till-date expiry monitor, where there is one
    /// @param tradingSessions the schedules and the calendar, where there are any
    /// @param clock the venue clock
    /// @param guard tells whether the process is stopping, where there is one
    /// @param logonAuthentication the order-entry engine's Logon authentication
    /// @param sessionRegistry the configured sessions (which of them keep their own reports)
    /// @param firmExposure T-0584: the firms' open exposure, which the read-back seeds
    /// @param positions T-0584: the positions, which the read-back seeds
    /// @param fills T-0614: the fill handler, which keeps RFQ's share of the positions and volumes
    /// @param dailyVolumes T-0584: the daily volumes, which the read-back seeds
    /// @param validator T-0584: the pre-trade checks, which read the published totals
    /// @param meters T-0584: where the copy's gauges go, where there is a registry
    /// @param breachDecision T-0587: the breach levels' decider, on gateway 1
    /// @param venueCommands T-0523: the gateway's venue command sender, for the take-up
    /// @param shardDays T-0523: what the end-of-day run knows of each shard's date
    /// @param endOfDayRun T-0523: the end-of-day run, whose start-up follows the read-back on a cluster
    /// @param auditRecording T-0524: audit, whose source of the shards' output (gateway 1) starts after the read-back
    /// @return the read-back
    @Bean(destroyMethod = "close")
    @DependsOn("instrumentBootstrap") // an open order's symbol is its instrument's
    public GatewayReadBack gatewayReadBack(final Environment environment, final MatchingChannelCluster cluster,
            final ArtioOutboundEventPoller poller, final OrderContextStore store,
            final ObjectProvider<OpenOrderTrackers> exposure, final ObjectProvider<RestingOrderCounts> resting,
            final InstrumentService instruments,
            final @Qualifier("artioMarketAcceptor") ArtioMarketAcceptor acceptor, final ExecIdGenerator execIds,
            final ObjectProvider<GtdExpiryMonitor> expiries, final ObjectProvider<TradingSessions> tradingSessions,
            final VenueClock clock, final ObjectProvider<AeronClientTerminationGuard> guard,
            final OeLogonAuthenticationRef logonAuthentication, final SessionRegistry sessionRegistry,
            final ObjectProvider<FirmOpenOrderTracker> firmExposure, final ObjectProvider<PositionStore> positions,
            final ObjectProvider<PositionFillHandler> fills,
            final ObjectProvider<DailyVolumeStore> dailyVolumes, final ObjectProvider<PreTradeValidator> validator,
            final ObjectProvider<MeterRegistry> meters, final ObjectProvider<BreachDecision> breachDecision,
            final ObjectProvider<VenueCommandSender> venueCommands, final ObjectProvider<ShardDays> shardDays,
            final ObjectProvider<EndOfDayRun> endOfDayRun,
            final ObjectProvider<AuditConfiguration.AuditRecording> auditRecording) {
        requireReset(environment);
        String answerHost = answerHost(cluster.settings().egressChannel());
        Aeron aeron = cluster.aeron();
        List<GatewayReadBack.Shard> shards = new ArrayList<>();
        for (final ClusterSessionTransport transport : cluster.shardTransports()) {
            shards.add(new TransportShard(transport));
        }
        AeronClientTerminationGuard stop = guard.getIfAvailable();
        IntFunction<@Nullable String> symbolOf =
                id -> instruments.findInstrument(id).map(Instrument::symbol).orElse(null);
        WaitingReports waiting = new WaitingReports(shards.size());
        AtomicReference<GatewayReadBack> made = new AtomicReference<>();
        // Several Logons' tails are fetched at once: none waits behind another's replica.
        AtomicInteger threads = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(TAIL_THREADS, runnable -> {
            Thread thread = new Thread(runnable, "gateway-waiting-reports-" + threads.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        GatewayLogons logons = new GatewayLogons(waiting,
                (compId, places, deadline) -> Objects.requireNonNull(made.get(), "read-back")
                        .tail(compId, places, deadline),
                poller, poller::betweenEvents, executor,
                // A Logon's time-out: a short task, run by the JVM's shared delayed executor.
                (delay, task) -> CompletableFuture.delayedExecutor(delay.toNanos(), TimeUnit.NANOSECONDS)
                        .execute(task),
                symbolOf,
                (compId, connectionId, text) -> logout(acceptor, compId, connectionId, text), TAIL_TIMEOUT);
        GatewayStateInstaller installer = new GatewayStateInstaller(store, exposure.getIfAvailable(),
                resting.getIfAvailable(), symbolOf, acceptor, execIds, expiries.getIfAvailable(),
                tradingSessions.getIfAvailable(), clock, waiting,
                places -> giveOwnReports(sessionRegistry, waiting, logons, poller, places));
        installer.ownShare(firmExposure.getIfUnique(), positions.getIfUnique(), dailyVolumes.getIfUnique()); // T-0584
        installer.rfqShare(fills.getIfUnique()); // T-0614: RFQ's share, which the replicas do not hold
        installer.blocks(poller.blockSweep()); // T-0587: the shards' blocks, and the sweep of the orders read back
        installer.setVenueCommands(venueCommands.getIfAvailable()); // T-0523: the take-up
        installer.setShardDays(shardDays.getIfAvailable()); // T-0523: each shard's date at start
        // T-0523: the end of day's start-up once the gateway is the gateway (not while it waits as a spare)
        installer.setAfterReadBack(() -> {
            endOfDayRun.ifAvailable(EndOfDayRun::catchUpLater);
            releaseAudit(auditRecording.getIfAvailable());
        });
        List<@Nullable ShardFreshness> evidence = new ArrayList<>();
        cluster.shardTransports().forEach(transport -> evidence.add(transport.freshness()));
        BreachDecision provided = breachDecision.getIfAvailable();
        BreachDecision decision = provided != null ? provided : BreachDecision.none();
        // T-0587 (ADR 059, section 2): the decider takes up the shards' breach states once they are read back.
        decision.setReady(() -> {
            GatewayReadBack done = made.get();
            return done != null && done.result() != null;
        });
        TotalsClient totals = GatewayTotals.start(environment, aeron, evidence, replicas(environment),
                answerHost, cluster.settings().producerId(), sessionRegistry, validator.getIfUnique(),
                meters.getIfAvailable(), decision);
        if (totals == null) {
            decision.startOwnThread(); // one gateway: no totals thread
        }
        GatewayReadBack readBack = new GatewayReadBack(shards, replicas(environment),
                endpoint -> new ClientReplica(new ReadBackClient(aeron, endpoint, answerHost), ANSWER_NANOS),
                installer,
                cluster.settings().producerId(),
                environment.getProperty(PREFIX + "allow-incomplete", Boolean.class, Boolean.FALSE),
                Duration.ofMillis(200), Duration.ofSeconds(10),
                () -> cluster.fenced() || (stop != null && stop.isTerminating()));
        made.set(readBack);
        readBack.onClose(executor::shutdownNow);
        if (totals != null) {
            readBack.onClose(totals::close);
        }
        // Section 5: the sessions' reports wait in the replica, not in the gateway.
        poller.setWaitingReports(waiting);
        poller.setSendFailureListener(logons::notTaken);
        acceptor.setSessionReports(logons);
        OrderEntryLogonAuthenticationStrategy authentication = logonAuthentication.get();
        if (authentication != null) {
            authentication.setGatewayLogons(logons);
            // T-0522 (ADR 057, section 5): the sessions of this gateway, its producer id.
            authentication.setGatewayAssignment(assignment(sessionRegistry, cluster.settings().producerId()));
        }
        return readBack;
    }

    /// T-0522 (ADR 057, section 5): the sessions that gateway `gateway` serves, from reference data.
    ///
    /// @param sessions the session registry
    /// @param gateway the gateway's number, its producer id
    /// @return the assignment
    static GatewayAssignment assignment(final SessionRegistry sessions, final int gateway) {
        return new GatewayAssignment(gateway, compId -> {
            SessionRegistry.SessionInfo info = sessions.findByTargetCompId(compId);
            return info == null ? 0 : info.gateway();
        });
    }

    /// Logs a participant's session out, with a text, if it is still the session of that connection:
    /// a connection that took its place is left alone.
    private static void logout(final ArtioMarketAcceptor acceptor, final String compId, final long connectionId,
            final String text) {
        Session session = acceptor.sessionForParticipant(compId);
        if (session == null || session.connectionId() != connectionId) {
            return;
        }
        if (SessionOutboundWriter.logoutAndDisconnect(session, text) < 0L) {
            // The Logout was not taken either (the same back-pressure, most likely): the
            // connection is ended without it, so that the session does not stay on without its reports.
            LOG.warn("The Logout of {} was not taken: its connection is ended", compId);
            SessionOutboundWriter.requestDisconnect(session);
        }
    }

    /// Section 5, FIXP sessions: a session that keeps its own reports whether or not it is connected
    /// is given its tail before the gateway's first event, so that its store holds what the gateway
    /// before this one may not have delivered. Its store was not continued, and its client
    /// negotiates again.
    ///
    /// @param sessionRegistry the configured sessions
    /// @param waiting what each session is owed
    /// @param logons fetches a tail
    /// @param poller the outbound poller, on whose thread the reports are given
    /// @param statePlaces the place of the gateway's state in each shard
    static void giveOwnReports(final SessionRegistry sessionRegistry, final WaitingReports waiting,
            final GatewayLogons logons, final ArtioOutboundEventPoller poller, final List<RecordId> statePlaces) {
        List<WaitingReports.Place> places = new ArrayList<>();
        for (final RecordId place : statePlaces) {
            places.add(new WaitingReports.Place(place.incarnation(), place.recordNumber()));
        }
        for (final SessionRegistry.SessionInfo info : sessionRegistry.sessions()) {
            if (info.protocol() != SessionProtocol.FIXP) {
                continue;
            }
            String compId = info.targetCompId();
            List<WaitingReports.Report> tail = null;
            for (int tries = 0; tail == null && tries < GIVE_TRIES; tries++) {
                tail = logons.fetch(compId, places, System.nanoTime() + TimeUnit.SECONDS.toNanos(GIVE_SECONDS));
            }
            if (tail == null) {
                // The session's store is empty, and a FIXP Logon fetches nothing: without its tail
                // its client would never get the reports up to the state's place.
                throw new IllegalStateException("Read-back: no replica gave the waiting reports of the FIXP "
                        + "session " + compId + " in " + GIVE_TRIES + " tries: the gateway does not start "
                        + "without them");
            }
            final List<WaitingReports.Report> reports = tail;
            CountDownLatch given = new CountDownLatch(1);
            AtomicBoolean taken = new AtomicBoolean();
            // On the poller's thread, which owns what a session is owed: the session's reports are
            // always given to it from here on, its tail first.
            poller.betweenEvents(() -> waiting.alwaysOn(compId));
            poller.giveTailBetweenEvents(compId, reports, all -> {
                taken.set(all);
                given.countDown();
            });
            try {
                if (!given.await(GIVE_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Read-back: the waiting reports of the FIXP session " + compId
                            + " were not given in " + GIVE_SECONDS + " s: the gateway does not start without them");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Read-back: interrupted while the FIXP session " + compId
                        + " was given its waiting reports", e);
            }
            if (!taken.get()) {
                // The output is not released over a store that lacks them: no Logon of a FIXP
                // session fetches them again.
                throw new IllegalStateException("Read-back: the FIXP session " + compId + " did not take all of "
                        + "its waiting reports into its store: the gateway does not start without them. If the "
                        + "store is too small for them, raise market.order-entry.fixp.retention.memory-max-bytes "
                        + "or market.order-entry.fixp.retention.max-messages");
            }
        }
    }

    /// The replicas' endpoints, which a gateway on a matching cluster must be given.
    ///
    /// @param environment the venue's configuration
    /// @return the endpoints
    /// @throws IllegalStateException if none is given
    static List<String> replicas(final Environment environment) {
        List<String> endpoints = new ArrayList<>();
        for (final String endpoint : environment.getProperty(PREFIX + "replicas", "").split(",", -1)) {
            if (!endpoint.isBlank()) {
                endpoints.add(endpoint.trim());
            }
        }
        if (endpoints.isEmpty()) {
            throw new IllegalStateException("a gateway on a matching cluster reads its state back from an "
                    + "aggregation replica at every start (ADR 056): set " + PREFIX + "replicas to the replicas' "
                    + "endpoints for gateways (market.aggregation.gateway-endpoint of each)");
        }
        return endpoints;
    }

    /// `market.session.after-gateway-loss` has one value, `reset`: each session starts again at 1.
    ///
    /// @param environment the venue's configuration
    /// @throws IllegalStateException for any other value
    static void requireReset(final Environment environment) {
        String value = environment.getProperty(AFTER_LOSS, "reset");
        if (!"reset".equalsIgnoreCase(value.trim())) {
            throw new IllegalStateException(AFTER_LOSS + "=" + value + ": the only value is reset (after a gateway "
                    + "is lost or restarted, each of its sessions starts again at 1)");
        }
    }

    /// The host of the cluster clients' answer channel, which a replica answers on too.
    ///
    /// @param egressChannel `aeron:udp?endpoint=host:port`
    /// @return the host
    static String answerHost(final String egressChannel) {
        int at = egressChannel.indexOf("endpoint=");
        if (at < 0) {
            return "localhost";
        }
        String endpoint = egressChannel.substring(at + "endpoint=".length());
        int end = endpoint.indexOf('|');
        endpoint = end < 0 ? endpoint : endpoint.substring(0, end);
        int colon = endpoint.lastIndexOf(':');
        return colon < 0 ? endpoint : endpoint.substring(0, colon);
    }

    /// A shard's transport, as the read-back uses it.
    private record TransportShard(ClusterSessionTransport transport) implements GatewayReadBack.Shard {

        @Override
        public void openEpoch(final long timeoutNanos) {
            transport.openEpoch(timeoutNanos);
        }

        @Override
        public long fenceRecord() {
            return transport.fenceRecord();
        }

        @Override
        public long fenceIncarnation() {
            return transport.fenceIncarnation();
        }

        @Override
        public void holdFrom(final long afterRecord) {
            transport.holdFrom(afterRecord);
        }

        @Override
        public void holdFromNextRecord() {
            transport.holdFromNextRecord();
        }

        @Override
        public long heldAfter() {
            return transport.heldAfter();
        }

        @Override
        public boolean heldLost() {
            return transport.heldOverflowed();
        }

        @Override
        public void release(final long place) {
            transport.release(place);
        }

        @Override
        public boolean holding() {
            return transport.holding();
        }
    }

    /// A replica's client, as the read-back asks it.
    private record ClientReplica(ReadBackClient client, long timeoutNanos) implements GatewayReadBack.Replica {

        @Override
        public Answer<Heading> heading() {
            return client.heading(Math.min(timeoutNanos, TimeUnit.SECONDS.toNanos(2)));
        }

        @Override
        public Answer<State> state(final int producerId, final List<RecordId> fences) {
            return client.state(producerId, fences, timeoutNanos);
        }

        @Override
        public Answer<List<TailReport>> tail(final String senderCompId, final List<RecordId> places,
                final long tailNanos) {
            // What is left of the Logon's time: a replica that does not answer holds it no longer.
            return client.tail(senderCompId, places, Math.min(timeoutNanos, tailNanos));
        }

        @Override
        public void close() {
            client.close();
        }
    }

    /// T-0524 (ADR 063, section 2): gateway 1's audit reads every shard's output once it is the gateway; T-0617 (ADR
    /// 067, section 4): and RFQ's output, where gateway 1 records RFQ.
    ///
    /// @param recording audit's recording, where audit records here
    static void releaseAudit(final AuditConfiguration.@Nullable AuditRecording recording) {
        if (recording == null) {
            return;
        }
        ClusterAuditSource audit = recording.clusterSource();
        if (audit != null) {
            audit.release();
        }
        RfqAuditSource rfqAudit = recording.rfqSource();
        if (rfqAudit != null) {
            rfqAudit.release();
        }
    }
}
