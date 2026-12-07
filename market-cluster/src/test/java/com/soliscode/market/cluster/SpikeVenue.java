/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.IntStream;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.CircuitBreakerReference;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.UnavailableRefAction;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.matching.ArrayDequePool;
import com.soliscode.market.matching.AuctionManager;
import com.soliscode.market.matching.BookChangedBufferPool;
import com.soliscode.market.matching.CancelReplacePriority;
import com.soliscode.market.matching.CircuitBreakerMonitor;
import com.soliscode.market.matching.ClobMatchingEngine;
import com.soliscode.market.matching.ClosingPriceStore;
import com.soliscode.market.matching.CollarReference;
import com.soliscode.market.matching.DormantEntryPool;
import com.soliscode.market.matching.DormantPegList;
import com.soliscode.market.matching.FillEntryPool;
import com.soliscode.market.matching.IcebergDisplayChangePriority;
import com.soliscode.market.matching.IcebergHiddenChangePriority;
import com.soliscode.market.matching.IcebergPriorityMode;
import com.soliscode.market.matching.InstrumentProcessor;
import com.soliscode.market.matching.InstrumentStateStore;
import com.soliscode.market.matching.MarketOrderNoLiquidity;
import com.soliscode.market.matching.MarketOrderPriceProtection;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.matching.MaxVolumeAuctionStrategy;
import com.soliscode.market.matching.OrderEntry;
import com.soliscode.market.matching.OrderEntryPool;
import com.soliscode.market.matching.OrderManager;
import com.soliscode.market.matching.OrderStatePool;
import com.soliscode.market.matching.PostCloseManager;
import com.soliscode.market.matching.SelfMatchPrevention;
import com.soliscode.market.matching.SelfMatchPreventionKey;
import com.soliscode.market.matching.StopEntryPool;
import com.soliscode.market.matching.StopList;

/// The spike's venue: real matching processors for instruments 1..`instruments`, each with pegs,
/// icebergs, stops, auctions and a circuit breaker, sized for `capacity` orders per instrument, and
/// an admin processor holding the bustable-fill index. Built the same way on every member, and for
/// the baseline (today's matching channel), so both measure the same engine.
public final class SpikeVenue implements MatchingVenue.Factory {

    private final int[] instrumentIds;
    private final int capacity;
    private final int shard;
    /// T-0266: whether the processors write market data to the output stream.
    private boolean marketData;

    /// A venue factory.
    ///
    /// @param instrumentCountArg how many instruments (ids 1..n)
    /// @param capacityArg orders per instrument
    public SpikeVenue(final int instrumentCountArg, final int capacityArg) {
        this(IntStream.rangeClosed(1, instrumentCountArg).toArray(), capacityArg, 0);
    }

    /// A venue factory for one shard of several (T-0092): it creates the given instruments at start
    /// and any other when one arrives from another shard; its fills carry the shard's id.
    ///
    /// @param instrumentIdsArg the shard's instruments
    /// @param capacityArg orders per instrument
    /// @param shardArg the shard's id
    public SpikeVenue(final int[] instrumentIdsArg, final int capacityArg, final int shardArg) {
        this.instrumentIds = instrumentIdsArg.clone();
        this.capacity = capacityArg;
        this.shard = shardArg;
    }

    /// T-0266: the processors write their books, trades and trading states to the output stream
    /// ([SpikeMarketData]).
    ///
    /// @return this venue
    SpikeVenue withMarketData() {
        this.marketData = true;
        return this;
    }

    /// T-0524: the shard whose fills this venue numbers, which its cluster's records carry too.
    ///
    /// @return the shard
    int shard() {
        return shard;
    }

    @Override
    public MatchingVenue create(final Transport<Object, Object> output) {
        return create(output, null);
    }

    @Override
    public MatchingVenue create(final Transport<Object, Object> output, final @Nullable MarketDataOutput out) {
        SpikeMarketData md = marketData && out != null ? new SpikeMarketData(out) : null;
        MatchingInstruments instruments = new MatchingInstruments(id -> processor(id, output, md));
        AdminCommandProcessor admin = new AdminCommandProcessor(instruments, new FillEntryPool(capacity),
                capacity, null);
        instruments.setInitializer(processor -> {
            processor.setAdminCommandProcessor(admin);
            if (md != null) {
                processor.setMatchingEventListener(md.listener());
            }
        });
        instruments.fillIdShard(shard);
        for (final int id : instrumentIds) {
            instruments.getOrCreate(id);
        }
        return new MatchingVenue(instruments, admin);
    }

    @SuppressWarnings("unchecked")
    private InstrumentProcessor processor(final int instrumentId, final Transport<Object, Object> output,
            final @Nullable SpikeMarketData md) {
        BookChangedBufferPool books = new BookChangedBufferPool(64, 5);
        int levels = 1024;
        StopList stopList = new StopList(levels, capacity, new StopEntryPool(capacity),
                new ArrayDequePool<>(levels, 8), 8);
        OrderManager orderManager = new OrderManager(capacity, new OrderStatePool(capacity), stopList);
        ClosingPriceStore closingPriceStore = new ClosingPriceStore(4);
        ClobMatchingEngine engine = new ClobMatchingEngine(levels, 64,
                CancelReplacePriority.PRESERVE_ON_DECREASE, IcebergPriorityMode.DISPLAY_FIRST,
                IcebergDisplayChangePriority.RESET, IcebergHiddenChangePriority.PRESERVE,
                SelfMatchPrevention.NONE, SelfMatchPreventionKey.ACCOUNT, MarketOrderNoLiquidity.CANCEL,
                MarketOrderPriceProtection.NONE, 0, CollarReference.LAST_TRADE,
                new OrderEntryPool(capacity), new ArrayDequePool<OrderEntry>(levels, 8));
        engine.preSizeResultPool(256);
        Transport<MatchingCommand, MatchingEvent>[] sessions = new Transport[256];
        Arrays.fill((Object[]) sessions, output);
        Transport<MatchingCommand, MatchingEvent> inbound =
                (Transport<MatchingCommand, MatchingEvent>) (Transport<?, ?>) output;
        InstrumentProcessor processor = new InstrumentProcessor(
                instrumentId, orderManager, engine, stopList,
                books,
                new InstrumentStateStore(instrumentId, TradingState.CONTINUOUS, 0L, 0L, true),
                new AuctionManager(MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, instrumentId),
                new CircuitBreakerMonitor(instrumentId, 5_000, CircuitBreakerReference.LAST_TRADE, 0, 0),
                new PostCloseManager(PostCloseMode.NO_ENTRY, closingPriceStore), closingPriceStore,
                PostCloseMode.NO_ENTRY, inbound, sessions, md != null ? md.books(books) : null, null,
                new SpikeSyntheticCommand(), null, null,
                null, EntryPolicy.STRICT, 256);
        processor.initPegSupport(new PegConfig(true,
                Set.of(PegType.BID_PEG.wireValue(), PegType.ASK_PEG.wireValue(), PegType.MID_PEG.wireValue(),
                        PegType.MARKET_PEG.wireValue()),
                OffsetMode.NO_OFFSET, UnavailableRefAction.ACCEPT_AND_HOLD, NonContPhaseAction.HOLD_DORMANT, 8),
                new DormantPegList(capacity, new DormantEntryPool(capacity)), capacity, 1L);
        return processor;
    }
}
