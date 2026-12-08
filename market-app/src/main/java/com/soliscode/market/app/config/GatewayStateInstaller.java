/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntFunction;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.ReadBackProtocol;
import com.soliscode.market.aggregation.ReadBackProtocol.RecordId;
import com.soliscode.market.aggregation.ReadBackProtocol.State;
import com.soliscode.market.aggregation.ReadBackState;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueIds;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.BlockSweep;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.ExecIdGenerator;
import com.soliscode.market.session.FirmOpenOrderTracker;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.LogBlocks;
import com.soliscode.market.session.OpenOrderTrackers;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.PositionFillHandler;
import com.soliscode.market.session.PositionStore;
import com.soliscode.market.session.ReadBackInstaller;
import com.soliscode.market.session.RestingOrderCounts;
import com.soliscode.market.session.WaitingReports;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

/// T-0513 (ADR 056, section 4, step 4, and section 1) — builds a gateway's state from a replica's
/// answer ([ReadBackInstaller]) and sets the ids that the gateway makes:
///
/// - **an order id's count** starts above the producer's highest count in any shard's log, which
///   the answer has;
/// - **a session's number** is above every session number in the orders read back, so that no new
///   session shares one with an order of the gateway before;
/// - **the gateway's own `ExecID`s** are made from the identity of its fence record in its first
///   shard and a count beside it ([ExecIdGenerator#under]).
///
/// It also starts the count of what each session is owed ([WaitingReports]), and, before the
/// shards' output is released, lets the sessions that keep their own reports be given their tails
/// (`beforeRelease`).
///
/// The good-till-date orders are given to the expiry monitor once the shards' output is released:
/// those already due are expired then, before the acceptor is bound.
///
/// Thread safety: the read-back's thread, before the gateway serves.
final class GatewayStateInstaller implements GatewayReadBack.Installer {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayStateInstaller.class);

    private final OrderContextStore store;
    private final @Nullable OpenOrderTrackers exposure;
    private final @Nullable RestingOrderCounts resting;
    private final IntFunction<@Nullable String> symbolOf;
    private final ArtioMarketAcceptor acceptor;
    private final ExecIdGenerator execIds;
    private final @Nullable GtdExpiryMonitor expiries;
    private final @Nullable TradingSessions tradingSessions;
    private final VenueClock clock;
    private final WaitingReports waiting;
    private final Consumer<List<RecordId>> beforeRelease;
    /// T-0523: the take-up's sender and the shards' dates; `null` until set.
    private volatile @Nullable VenueCommandSender venueCommands;
    private volatile @Nullable ShardDays shardDays;
    private volatile @Nullable Runnable afterReadBack;
    private @Nullable ReadBackInstaller built;
    private @Nullable FirmOpenOrderTracker firmExposure;
    private @Nullable PositionStore positions;
    private @Nullable DailyVolumeStore dailyVolumes;
    private @Nullable PositionFillHandler rfqShare;
    private @Nullable BlockSweep sweep;

    GatewayStateInstaller(final OrderContextStore storeArg, final @Nullable OpenOrderTrackers exposureArg,
            final @Nullable RestingOrderCounts restingArg, final IntFunction<@Nullable String> symbolOfArg,
            final ArtioMarketAcceptor acceptorArg, final ExecIdGenerator execIdsArg,
            final @Nullable GtdExpiryMonitor expiriesArg, final @Nullable TradingSessions tradingSessionsArg,
            final VenueClock clockArg, final WaitingReports waitingArg,
            final Consumer<List<RecordId>> beforeReleaseArg) {
        this.store = storeArg;
        this.exposure = exposureArg;
        this.resting = restingArg;
        this.symbolOf = symbolOfArg;
        this.acceptor = acceptorArg;
        this.execIds = execIdsArg;
        this.expiries = expiriesArg;
        this.tradingSessions = tradingSessionsArg;
        this.clock = clockArg;
        this.waiting = waitingArg;
        this.beforeRelease = beforeReleaseArg;
    }

    /// T-0584 (ADR 058, section 4): the stores of the gateway's own share that the read-back seeds
    /// as well: the firms' open exposure, and the positions and daily volumes.
    ///
    /// @param firmExposureArg the firms' open-exposure tracker, or `null`
    /// @param positionsArg the positions, or `null`
    /// @param dailyVolumesArg the daily volumes, or `null`
    void ownShare(final @Nullable FirmOpenOrderTracker firmExposureArg, final @Nullable PositionStore positionsArg,
            final @Nullable DailyVolumeStore dailyVolumesArg) {
        this.firmExposure = firmExposureArg;
        this.positions = positionsArg;
        this.dailyVolumes = dailyVolumesArg;
    }

    /// T-0614 (ADR 066, section 9): what keeps RFQ's share of the positions and daily volumes, which the replicas
    /// do not hold: put back after the stores start again.
    ///
    /// @param fills the fill handler, or `null` where RFQ does not run
    void rfqShare(final @Nullable PositionFillHandler fills) {
        this.rfqShare = fills;
    }

    /// T-0587 (ADR 059, section 6): the sweep, whose [LogBlocks] the read-back installs every shard's
    /// blocks and breach states in, and which then sweeps the orders read back.
    ///
    /// @param sweepArg the sweep, or `null` for none
    void blocks(final @Nullable BlockSweep sweepArg) {
        this.sweep = sweepArg;
    }

    @Override
    public void reset() {
        store.reset();
        final BlockSweep blockSweep = sweep;
        if (blockSweep != null) {
            blockSweep.forget();
            blockSweep.blocks().clear(); // the read-back installs them again
        }
        if (firmExposure != null) {
            firmExposure.reset();
        }
        Runnable ownShare = () -> {
            if (positions != null) {
                positions.resetAll();
            }
            if (dailyVolumes != null) {
                dailyVolumes.resetAll();
            }
        };
        PositionFillHandler fills = rfqShare;
        if (fills != null) {
            fills.resetKeepingRfq(ownShare); // T-0614: the replicas hold no RFQ trade
        } else {
            ownShare.run();
        }
        if (exposure != null) {
            exposure.reset();
        }
        if (resting != null) {
            resting.reset();
        }
        built = null;
        final GtdExpiryMonitor monitor = expiries;
        if (monitor != null) {
            monitor.forget(); // the orders of the state before are registered no more
        }
    }

    /// T-0584: the gateway's own positions and daily volumes, as the replica's rows of its producer
    /// hold them at the answer's place; the daily volumes summed over the shards.
    private void ownTotals(final State state) {
        PositionStore own = positions;
        if (own != null) {
            // Added, not set: [#reset] started the store again with RFQ's share in it (T-0614).
            for (final ReadBackProtocol.OwnPosition row : state.positions()) {
                own.onFill(row.account(), row.instrument(), 0, row.bought());
                own.onFill(row.account(), row.instrument(), 1, row.sold());
            }
        }
        DailyVolumeStore day = dailyVolumes;
        if (day != null) {
            for (final ReadBackProtocol.OwnVolume row : state.volumes()) {
                day.onFill(row.account(), row.instrument(), row.quantity(), row.notional());
            }
        }
    }

    @Override
    public void install(final State state, final List<RecordId> fences) {
        ReadBackInstaller installer = new ReadBackInstaller(store, exposure, resting, symbolOf);
        installer.firmExposure(firmExposure);
        ownTotals(state);
        for (final ReadBackProtocol.Order order : state.orders()) {
            ReadBackState.After now = order.now();
            byte[] block = now.block();
            installer.order(ClientBlock.decode(block, 0, block.length), order.suspended(), now.openQuantity(),
                    now.doneQuantity(), now.fillValue(), now.clOrdId(), now.previousClOrdId());
        }
        // The time that the outbound poller releases closed orders' ClOrdIDs by.
        long nowMillis = RealTime.millis();
        for (final ReadBackProtocol.UsedClOrdId used : state.used()) {
            installer.usedClOrdId(used.clOrdId(), used.orderId(), nowMillis);
        }
        int swept = installBlocks(state);
        installVenueCommands(state);
        acceptor.raiseOrderIdFloor(state.highestCount());
        acceptor.raiseSessionIdFloor(installer.highestSession());
        RecordId fence = fences.get(0);
        execIds.under(VenueIds.execId(fence.incarnation(), 0, fence.recordNumber()));
        // Section 5: the gateway's place in each shard is the state's, and a report at or before
        // its fence record may have been sent by the gateway before it.
        List<RecordId> statePlaces = state.heading().places();
        List<WaitingReports.Place> places = new ArrayList<>();
        long[] fenceRecords = new long[fences.size()];
        for (int shard = 0; shard < fences.size(); shard++) {
            places.add(new WaitingReports.Place(statePlaces.get(shard).incarnation(),
                    statePlaces.get(shard).recordNumber()));
            fenceRecords[shard] = fences.get(shard).recordNumber();
        }
        waiting.start(places, fenceRecords);
        beforeRelease.accept(statePlaces);
        built = installer;
        registerExpiries(installer);
        LOG.info("Read-back: {} open orders built ({} suspended, {} good-till-date), {} used ClOrdIDs kept, "
                + "{} ClOrdID clashes; order ids count from above {}, session numbers from above {}; {} blocks and "
                + "{} breach states installed, {} orders swept",
                installer.orders(), installer.suspended(), installer.goodTillDate().size(),
                installer.usedClOrdIds(), installer.clashes(), state.highestCount(), installer.highestSession(),
                state.blocks().size(), state.breaches().size(), swept);
    }

    /// T-0523 (ADR 061, sections 1 and 3): before the acceptor opens and before any new venue command,
    /// what each shard's date is, and the take-up: the producer's venue commands that some shard has and
    /// another lacks are queued for the shards that lack them, and the count goes on above the highest.
    private void installVenueCommands(final State state) {
        ShardDays known = shardDays;
        if (known != null) {
            for (final ReadBackProtocol.ShardDay day : state.days()) {
                if (day.closedDate() > 0L) {
                    known.seed(day.shard(), new ShardDays.Day(day.closedDate(), day.atStart(), day.startDate(),
                            day.firstClosedDate()));
                }
            }
        }
        VenueCommandSender sender = venueCommands;
        if (sender != null) {
            List<VenueCommandSender.Outstanding> outstanding = new ArrayList<>();
            for (final ReadBackProtocol.VenueCommand each : state.venueCommands()) {
                outstanding.add(new VenueCommandSender.Outstanding(new MutableMatchingCommand()
                        .commandType(each.commandType()).instrumentId(each.instrumentId()).price(each.price())
                        .quantity(each.quantity()).displayQuantity(each.displayQuantity())
                        .minQuantity(each.minQuantity()).sessionId(each.sessionId()).firmId(each.firmId())
                        .accountId(each.accountId()).orderId(each.id()).clOrdId(""), each.missingShards()));
            }
            sender.takeUp(state.highestVenueCount(), outstanding);
        }
    }

    /// T-0523: sets the gateway's venue command sender, for the take-up.
    ///
    /// @param sender the sender, or `null`
    void setVenueCommands(final @Nullable VenueCommandSender sender) {
        this.venueCommands = sender;
    }

    /// T-0523: sets the end-of-day run's view of each shard's date, seeded from the read-back.
    ///
    /// @param days the view, or `null`
    void setShardDays(final @Nullable ShardDays days) {
        this.shardDays = days;
    }

    /// T-0587 (ADR 059, sections 3 and 6): installs every shard's blocks and breach states, then
    /// cancels each open order of a blocked target whose origin in its shard is after the record that
    /// began the block, and ends each suspended order of a firm under `cancel-all` or `halt`: before
    /// the acceptor opens.
    ///
    /// @return how many orders were swept
    private int installBlocks(final State state) {
        final BlockSweep blockSweep = sweep;
        if (blockSweep == null) {
            return 0;
        }
        LogBlocks blocks = blockSweep.blocks();
        for (final ReadBackProtocol.KillSwitchBlock block : state.blocks()) {
            blocks.installBlock(block.shard(), block.scope(), block.target(), block.firstRecord());
        }
        for (final ReadBackProtocol.BreachState breach : state.breaches()) {
            blocks.installBreach(breach.shard(), breach.firm(), breach.limit(), new LogBlocks.Breach(breach.bits(),
                    breach.action(), breach.gapNanos(), breach.operatorLimit(), breach.digest(),
                    breach.latestRecord(), breach.refusingSince()));
        }
        int swept = 0;
        for (final ReadBackProtocol.Order order : state.orders()) {
            if (blockSweep.sweepReadBack(order.orderId(), order.shard(), order.originRecord())) {
                swept++;
            }
        }
        return swept;
    }

    @Override
    public void done() {
        final ReadBackInstaller installer = built;
        if (installer != null) {
            LOG.info("Read-back: the gateway's state is built and the shards' output is released: {} open orders",
                    installer.orders());
        }
        Runnable after = afterReadBack;
        if (after != null) {
            after.run();
        }
    }

    /// T-0523 (ADR 061, section 3): what runs once the gateway has read its state back and holds its
    /// epochs in every shard: the end-of-day run's start-up (a spare that is not yet the gateway sends
    /// nothing before it).
    ///
    /// @param task the task, or `null`
    void setAfterReadBack(final @Nullable Runnable task) {
        this.afterReadBack = task;
    }

    /// The good-till-date orders are registered for expiry, and those already due, or whose last
    /// close has passed, are expired, as after a restart (T-0236, T-0242): before the shards'
    /// output is released, so that an order's end that arrives after it finds the order
    /// registered and takes its expiry away. (Registered only after the release, an order that had
    /// ended meanwhile would have been registered from the state, and expired later though closed:
    /// Codex's finding.) Before any Logon.
    private void registerExpiries(final ReadBackInstaller installer) {
        final GtdExpiryMonitor monitor = expiries;
        if (monitor == null) {
            return;
        }
        acceptor.setOverdueExpiryHold(monitor::overdueExpiryPending);
        final TradingSessions sessions = tradingSessions;
        final Instant now = Instant.ofEpochMilli(clock.millis());
        int expired = monitor.recover(installer.goodTillDate(), instrumentId -> sessions != null
                && sessions.stateAt(instrumentId, now).state() == TradingState.CLOSED);
        if (expired > 0) {
            LOG.info("Read-back: {} good-till-date orders were due, and are expired", expired);
        }
    }
}
