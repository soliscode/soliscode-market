/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ExecIdGenerator;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.OrderEntryAuthenticationStrategy;
import com.soliscode.market.session.SessionJournal;
import com.soliscode.market.session.SessionOutboundWriter;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import uk.co.real_logic.artio.library.FixLibrary;

/// T-0269 (ADR 043) — an order-entry session process's part in the session replication of
/// Topology D:
///
/// - **The active** writes the session journal ([SessionJournalPublisher]) from its start.
/// - **The cold spare** follows it ([SessionJournalFollower]) and, named active, takes the sessions
///   over ([SessionTakeover]) before it binds its acceptor; from then it writes a journal of its own.
///
/// Metrics: `session.replication.lag.bytes` and `session.replication.lag.ms` (how far the spare's
/// copy is behind the active's journal; 0 on the active), `session.replication.connected` (1 while
/// the spare replays the active's journal, or while the active writes one), and
/// `session.replication.records` (records written, or applied).
///
/// Thread safety: [#start], [#takeOver] and [#close] from Spring and the cold-spare controller.
public final class SessionReplication implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SessionReplication.class);

    private final SessionReplicationArchive archive;
    private final boolean spare;
    private final FixLibrary library;
    private final ArtioMarketAcceptor acceptor;
    private final ArtioOutboundEventPoller poller;
    private final OrderContextStore store;
    private final List<ClusterSessionTransport> shards;
    private final int epoch;
    private final @Nullable FollowingRouting routing;
    private final @Nullable GtdExpiryMonitor gtdExpiryMonitor;
    private final ExecIdGenerator execIdGenerator;
    private final OrderEntryAuthenticationStrategy authentication;
    private volatile @Nullable SessionJournalPublisher publisher;
    private volatile @Nullable SessionJournalFollower follower;
    private volatile @Nullable SessionTakeover takeover;

    /// Creates the replication; [#start] starts it.
    ///
    /// @param archiveArg the process's archive
    /// @param spareArg whether this process is the cold spare
    /// @param libraryArg the order-entry library
    /// @param acceptorArg the order-entry acceptor
    /// @param pollerArg the outbound event poller
    /// @param storeArg the order contexts
    /// @param shardsArg each shard's transport
    /// @param epochArg this process's start time in seconds since the venue's origin, above which its
    ///        ids start; until T-0543 it was also the producer's epoch, which a shard now gives
    /// @param routingArg the poller's routing on a spare; `null` on the active
    /// @param gtdExpiryMonitorArg the good-till-date expiry monitor, if any
    /// @param execIdGeneratorArg issues the `ExecID`s of the reports the session layer makes itself
    /// @param authenticationArg the order-entry Logon authentication (it tells of resets)
    /// @param meterRegistry where the metrics go, if anywhere
    public SessionReplication(final SessionReplicationArchive archiveArg, final boolean spareArg,
            final FixLibrary libraryArg, final ArtioMarketAcceptor acceptorArg,
            final ArtioOutboundEventPoller pollerArg,
            final OrderContextStore storeArg, final List<ClusterSessionTransport> shardsArg, final int epochArg,
            final @Nullable FollowingRouting routingArg, final @Nullable GtdExpiryMonitor gtdExpiryMonitorArg,
            final ExecIdGenerator execIdGeneratorArg, final OrderEntryAuthenticationStrategy authenticationArg,
            final @Nullable MeterRegistry meterRegistry) {
        this.archive = archiveArg;
        this.spare = spareArg;
        this.library = libraryArg;
        this.acceptor = acceptorArg;
        this.poller = pollerArg;
        this.store = storeArg;
        this.shards = shardsArg;
        this.epoch = epochArg;
        this.routing = routingArg;
        this.gtdExpiryMonitor = gtdExpiryMonitorArg;
        this.execIdGenerator = execIdGeneratorArg;
        this.authentication = authenticationArg;
        if (meterRegistry != null) {
            Gauge.builder("session.replication.lag.bytes", this, r -> r.lagBytes())
                    .description("How many bytes of the active's session journal the spare has not applied")
                    .register(meterRegistry);
            Gauge.builder("session.replication.lag.ms", this, r -> r.lagMillis())
                    .description("How long ago the last session journal record the spare applied was written")
                    .register(meterRegistry);
            Gauge.builder("session.replication.connected", this, r -> r.connected() ? 1 : 0)
                    .description("Whether the session journal is written (active) or followed (spare)")
                    .register(meterRegistry);
            Gauge.builder("session.replication.records", this, r -> r.records())
                    .description("Session journal records written (active) or applied (spare)")
                    .register(meterRegistry);
        }
    }

    /// Starts: the active opens its journal; the spare follows the active's.
    public void start() {
        if (!spare) {
            open();
            return;
        }
        FollowingRouting r = routing;
        if (r == null) {
            throw new IllegalStateException("a session spare needs the following routing");
        }
        SessionJournalFollower f = new SessionJournalFollower(archive, library, store, r);
        SessionTakeover t = new SessionTakeover(f, r, shards, library, acceptor, poller, store, gtdExpiryMonitor,
                execIdGenerator, epoch, archive.settings().outboundMargin(), this::openWithoutStart);
        acceptor.setSessionResumption(t::resume);
        authentication.setLogonListener(t::onLogon);
        follower = f;
        takeover = t;
        f.start();
        LOG.info("Session replication: following the active's session journal at {}",
                archive.settings().peerArchiveControlEndpoint());
    }

    /// The spare takes the active's sessions over (before its acceptor is bound). Nothing on the
    /// active.
    public void takeOver() {
        SessionTakeover t = takeover;
        if (t != null) {
            t.run();
        }
    }

    /// The spare's copy's lag in bytes; 0 on the active, -1 if unknown.
    ///
    /// @return the lag
    public long lagBytes() {
        SessionJournalFollower f = follower;
        return f == null || takenOver() ? 0L : f.lagBytes();
    }

    /// The spare's copy's lag in milliseconds; 0 on the active.
    ///
    /// @return the lag
    public long lagMillis() {
        SessionJournalFollower f = follower;
        return f == null || takenOver() ? 0L : f.lagMillis();
    }

    /// Whether the journal is written (active) or followed (spare).
    ///
    /// @return whether connected
    public boolean connected() {
        SessionJournalFollower f = follower;
        return (f == null || takenOver()) ? publisher != null : f.connected();
    }

    /// Records written (active) or applied (spare).
    ///
    /// @return the count
    public long records() {
        SessionJournalPublisher p = publisher;
        if (p != null) {
            return p.records();
        }
        SessionJournalFollower f = follower;
        return f == null ? 0L : f.records();
    }

    /// The spare's copy of the active's journal, once started; `null` on the active.
    ///
    /// @return the follower, or `null`
    @Nullable SessionJournalFollower follower() {
        return follower;
    }

    private boolean takenOver() {
        SessionTakeover t = takeover;
        return t != null && t.takenOver();
    }

    private void open() {
        openWithoutStart().start();
    }

    private SessionJournalPublisher openWithoutStart() {
        SessionJournalPublisher p = new SessionJournalPublisher(archive, library, acceptor::idToSessionMap, shards,
                epoch);
        install(p);
        publisher = p;
        return p;
    }

    private void install(final SessionJournal journal) {
        store.setJournal(journal);
        SessionOutboundWriter.journal(journal);
        poller.setJournal(journal);
    }

    @Override
    public void close() {
        install(SessionJournal.NONE);
        SessionJournalFollower f = follower;
        if (f != null) {
            f.close();
        }
        SessionJournalPublisher p = publisher;
        if (p != null) {
            p.close();
        }
    }
}
