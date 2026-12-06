/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.alloc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import com.soliscode.market.aggregation.Totals;
import com.soliscode.market.aggregation.TotalsCopy;
import com.soliscode.market.aggregation.TotalsProtocol;
import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.cluster.ShardFreshness;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.refdata.InMemorySystemConfigService;
import com.soliscode.market.session.BestPriceCache;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.FirmOpenOrderTracker;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.LastTradePriceCache;
import com.soliscode.market.session.LimitResolver;
import com.soliscode.market.session.LimitType;
import com.soliscode.market.session.LogBlocks;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.MessageWeightTable;
import com.soliscode.market.session.OpenOrderTrackers;
import com.soliscode.market.session.PositionStore;
import com.soliscode.market.session.PreTradeValidator;
import com.soliscode.market.session.PublishedTotalsGuard;
import com.soliscode.market.session.RateLimitChecker;
import com.soliscode.market.session.RateLimitSettings;
import com.soliscode.market.session.RiskConfig;
import com.soliscode.market.session.RiskKeys;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionTradingStateCache;

/// T-0584 (ADR 058, acceptance box 4) — what the published totals add to a gateway's checks of a new
/// order: [PreTradeValidator#validate] with the four rules that cross a session on (N-2F, N-3, N-4,
/// and N-2 beside them), without a copy of the other gateways' totals (`none`, as on one gateway) and
/// with one (`copy`: the gateway's [TotalsCopy], holding another gateway's rows of 10,000 firms and
/// 10,000 accounts, and fresh). The age is read at each check, against one shard's evidence.
///
/// T-0587 (ADR 059, section 5) adds `levels`: with no breach level (`none`, like for like with
/// T-0584's runs); with the gateway's [LogBlocks] holding breach states of 10,000 other firms, half at
/// `throttle` and half at `reject-new` (`others`), so that step 0's lookup hits a populated map; and
/// the same with the benchmarked firm itself at `throttle` with a 1 ns gap (`throttled`), so that each
/// order is admitted and the throttle's bookkeeping (the clock read and the firm's last time) runs.
///
/// Each operation checks one new order and then gives back what the checks counted for it, so that
/// every operation finds the same state. Run with `-prof gc` for the bytes allocated per operation.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 2)
public class FirmTotalsCheckBenchmark {

    private static final int FIRM = 10;
    private static final int ROWS = 10_000;
    private static final long ORDER_ID = (1L << 48) | 1L;

    /// Without a copy (`none`) or with one (`copy`).
    @Param({"none", "copy"})
    private String totals = "none";

    /// No breach level (`none`), other firms' (`others`), or those and the firm's own throttle
    /// (`throttled`).
    @Param({"none", "others", "throttled"})
    private String levels = "none";

    private final KillSwitchRegistry killSwitches = new KillSwitchRegistry();
    private final PreTradeValidator validator;
    private final OpenOrderTrackers sessions;
    private final FirmOpenOrderTracker firms;
    private final OrderContext order;

    /// Builds the checks and their limits.
    public FirmTotalsCheckBenchmark() {
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER, 0, 0, false,
                null, 0, 0, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        MarketStateManager market = new MarketStateManager();
        market.open();
        SessionTradingStateCache tradingStates = new SessionTradingStateCache();
        tradingStates.setState(1, TradingState.CONTINUOUS);
        SessionRegistry registry = new SessionRegistry();
        registry.register(new SessionRegistry.SessionInfo("SENDER", "TARGET", FIRM,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        registry.bindSessionId(1, Objects.requireNonNull(registry.get("SENDER", "TARGET")));
        long large = 1_000_000_000_000_000L;
        RiskConfig limits = new RiskConfig(large, large, large, large, large, large, large, -1L);
        InMemorySystemConfigService config = new InMemorySystemConfigService();
        for (final LimitType type : LimitType.values()) {
            config.applyReplayed(Objects.requireNonNull(RiskKeys.BY_LIMIT_TYPE.get(type)), limits.limitFor(type));
        }
        sessions = new OpenOrderTrackers(large);
        firms = new FirmOpenOrderTracker(Map.of(FIRM, large));
        validator = new PreTradeValidator(instruments, new LastTradePriceCache(16), new BestPriceCache(16), market,
                tradingStates, registry, killSwitches, new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(false)),
                new PositionStore(), new DailyVolumeStore(), sessions, firms, new LimitResolver(config),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
        order = new OrderContext(ORDER_ID, "ORD-1", 1, 1, Side.BUY.wireValue(), OrderType.LIMIT.wireValue(), 0,
                PriceScale.UNIT, 10L, 0L, 0L, 1, FIRM, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    /// For `copy`, gives the checks the copy.
    @Setup(Level.Trial)
    public void setUp() {
        if ("copy".equals(totals)) {
            // The age is read at every check; a bound that it never reaches keeps the order admitted for the
            // whole run (the copy is applied once, so its silence grows).
            validator.setPublishedTotals(new PublishedTotalsGuard(copy(), Long.MAX_VALUE / 2,
                    PublishedTotalsGuard.WhenStale.REJECT, firm -> true, System::nanoTime));
        }
        if (!"none".equals(levels)) {
            breachLevels(killSwitches.logBlocks(), "throttled".equals(levels));
        }
        String answer = check();
        if (answer != null) {
            throw new IllegalStateException("the benchmark's order must be admitted, not: " + answer);
        }
    }

    /// Breach states of [#ROWS] firms other than [#FIRM] in one shard, half `throttle` (1 ms gap) and
    /// half `reject-new`; with `ownThrottle`, also [#FIRM] at `throttle` with a 1 ns gap.
    private static void breachLevels(final LogBlocks blocks, final boolean ownThrottle) {
        long record = 1L;
        for (int i = 1; i <= ROWS; i++) {
            int firm = FIRM + i;
            boolean throttle = (i & 1) == 0;
            blocks.breach(0, firm, BreachLimit.FIRM_OPEN_EXPOSURE, 1L,
                    throttle ? BreachAction.THROTTLE : BreachAction.REJECT_NEW, throttle ? 1_000_000L : 0L, 0L, 0L,
                    record++);
        }
        if (ownThrottle) {
            blocks.breach(0, FIRM, BreachLimit.FIRM_OPEN_EXPOSURE, 1L, BreachAction.THROTTLE, 1L, 0L, 0L, record);
        }
    }

    /// A gateway's copy holding the other gateway's rows of [#ROWS] firms and accounts, fresh.
    private static TotalsCopy copy() {
        TotalsCopy copy = new TotalsCopy(List.of(new ShardFreshness()));
        List<TotalsProtocol.FirmRow> firmRows = new ArrayList<>(ROWS);
        List<TotalsProtocol.PositionRow> positions = new ArrayList<>(ROWS);
        List<TotalsProtocol.VolumeRow> volumes = new ArrayList<>(ROWS);
        for (int i = 1; i <= ROWS; i++) {
            firmRows.add(new TotalsProtocol.FirmRow(new Totals.FirmKey(i, 2), new Totals.Values(i, 1L)));
            positions.add(new TotalsProtocol.PositionRow(new Totals.PositionKey(i, 1, 2), new Totals.Values(i, i)));
            volumes.add(new TotalsProtocol.VolumeRow(new Totals.VolumeKey(i, 1, 2, 0), new Totals.Values(i, i)));
        }
        copy.applyWhole(new TotalsProtocol.Body(false, new long[] {0L}, new long[] {0L}, firmRows, positions, volumes),
                System.nanoTime());
        return copy;
    }

    /// Checks one new order, then gives back what it counted.
    ///
    /// @return the check's answer, `null` when admitted
    @Benchmark
    public @Nullable String check() {
        String answer = validator.validate(order, 1, null, "D", FIRM, "SENDER", 0, 0L);
        sessions.removeOrder(ORDER_ID);
        firms.removeOrder(ORDER_ID);
        return answer;
    }
}
