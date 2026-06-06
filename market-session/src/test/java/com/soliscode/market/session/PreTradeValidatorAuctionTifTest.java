package com.soliscode.market.session;

import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 035 (Chunk 3): PreTradeValidator auction TIF / OrdType
/// coherence and phase-acceptance gates.
@Tag("unit")
class PreTradeValidatorAuctionTifTest {

    private SessionTradingStateCache stateCache;
    private InMemoryInstrumentService instrumentService;
    private InMemoryMembershipService membershipService;
    private SessionRegistry sessionRegistry;
    private MarketStateManager marketStateManager;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        membershipService = new InMemoryMembershipService();
        marketStateManager = new MarketStateManager();
        marketStateManager.open();
        stateCache = new SessionTradingStateCache();
        sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1,
                Objects.requireNonNull(sessionRegistry.get("MARKET", "CLIENT1")));
    }

    @Test
    void should_rejectIncoherentMooWithDay_with_OrdRejReason11() {
        PreTradeValidator validator = newValidator(EntryPolicy.STRICT);
        stateCache.setState(1, TradingState.PRE_OPEN);
        OrderContext ctx = ctx(OrderType.MOO.wireValue(), TimeInForce.DAY.wireValue(), 0L);

        String result = validator.validate(ctx, 1, null, "D", 0, "CLIENT1", 0,
                System.currentTimeMillis());

        assertThat(result).isEqualTo("Incoherent OrdType/TIF combination");
    }

    @Test
    void should_rejectIncoherentMocWithIoc_with_OrdRejReason11() {
        PreTradeValidator validator = newValidator(EntryPolicy.STRICT);
        stateCache.setState(1, TradingState.PRE_CLOSE);
        OrderContext ctx = ctx(OrderType.MOC.wireValue(), TimeInForce.IOC.wireValue(), 0L);

        String result = validator.validate(ctx, 1, null, "D", 0, "CLIENT1", 0,
                System.currentTimeMillis());

        assertThat(result).isEqualTo("Incoherent OrdType/TIF combination");
    }

    @Test
    void should_rejectMooWithPrice_with_OrdRejReason11() {
        PreTradeValidator validator = newValidator(EntryPolicy.STRICT);
        stateCache.setState(1, TradingState.PRE_OPEN);
        OrderContext ctx = ctx(OrderType.MOO.wireValue(), TimeInForce.OPG.wireValue(), 50_0000L);

        String result = validator.validate(ctx, 1, null, "D", 0, "CLIENT1", 0,
                System.currentTimeMillis());

        assertThat(result).isEqualTo("MOO requires no Price");
    }

    @Test
    void should_rejectLooWithoutPrice_with_OrdRejReason11() {
        PreTradeValidator validator = newValidator(EntryPolicy.STRICT);
        stateCache.setState(1, TradingState.PRE_OPEN);
        OrderContext ctx = ctx(OrderType.LOO.wireValue(), TimeInForce.OPG.wireValue(), 0L);

        String result = validator.validate(ctx, 1, null, "D", 0, "CLIENT1", 0,
                System.currentTimeMillis());

        assertThat(result).isEqualTo("LOO requires Price");
    }

    @Test
    void should_rejectMocWithPrice_with_OrdRejReason11() {
        PreTradeValidator validator = newValidator(EntryPolicy.STRICT);
        stateCache.setState(1, TradingState.PRE_CLOSE);
        OrderContext ctx = ctx(OrderType.MOC.wireValue(), TimeInForce.CLO.wireValue(), 50_0000L);

        String result = validator.validate(ctx, 1, null, "D", 0, "CLIENT1", 0,
                System.currentTimeMillis());

        assertThat(result).isEqualTo("MOC requires no Price");
    }

    @Test
    void should_rejectLocWithoutPrice_with_OrdRejReason11() {
        PreTradeValidator validator = newValidator(EntryPolicy.STRICT);
        stateCache.setState(1, TradingState.PRE_CLOSE);
        OrderContext ctx = ctx(OrderType.LOC.wireValue(), TimeInForce.CLO.wireValue(), 0L);

        String result = validator.validate(ctx, 1, null, "D", 0, "CLIENT1", 0,
                System.currentTimeMillis());

        assertThat(result).isEqualTo("LOC requires Price");
    }

    @Test
    void should_rejectMooOutsidePreOpen_under_STRICT_with_OrdRejReason4() {
        PreTradeValidator validator = newValidator(EntryPolicy.STRICT);
        stateCache.setState(1, TradingState.CONTINUOUS);
        OrderContext ctx = ctx(OrderType.MOO.wireValue(), TimeInForce.OPG.wireValue(), 0L);

        String result = validator.validate(ctx, 1, null, "D", 0, "CLIENT1", 0,
                System.currentTimeMillis());

        assertThat(result).isEqualTo("Auction TIF not valid in current trading phase");
    }

    @Test
    void should_acceptMooDuringPreOpen_under_STRICT() {
        PreTradeValidator validator = newValidator(EntryPolicy.STRICT);
        stateCache.setState(1, TradingState.PRE_OPEN);
        OrderContext ctx = ctx(OrderType.MOO.wireValue(), TimeInForce.OPG.wireValue(), 0L);

        String result = validator.validate(ctx, 1, null, "D", 0, "CLIENT1", 0,
                System.currentTimeMillis());

        assertThat(result).isNull();
    }

    @Test
    void should_acceptMooDuringContinuous_under_STAGED() {
        PreTradeValidator validator = newValidator(EntryPolicy.STAGED);
        // CONTINUOUS would normally reject MOO under STRICT, but STAGED
        // delegates routing to the matching layer so the phase gate is
        // a no-op here.
        stateCache.setState(1, TradingState.CONTINUOUS);
        OrderContext ctx = ctx(OrderType.MOO.wireValue(), TimeInForce.OPG.wireValue(), 0L);

        String result = validator.validate(ctx, 1, null, "D", 0, "CLIENT1", 0,
                System.currentTimeMillis());

        assertThat(result).isNull();
    }

    @Test
    void should_acceptMooDuringOpeningAuctionCollecting_under_STRICT() {
        PreTradeValidator validator = newValidator(EntryPolicy.STRICT);
        stateCache.updateFromPhaseChange(1, TradingState.OPENING_AUCTION,
                AuctionSubPhase.COLLECTING, 0L, System.nanoTime());
        OrderContext ctx = ctx(OrderType.MOO.wireValue(), TimeInForce.OPG.wireValue(), 0L);

        String result = validator.validate(ctx, 1, null, "D", 0, "CLIENT1", 0,
                System.currentTimeMillis());

        assertThat(result).isNull();
    }

    @Test
    void should_rejectMooDuringOpeningAuctionUncrossing_under_STRICT() {
        PreTradeValidator validator = newValidator(EntryPolicy.STRICT);
        stateCache.updateFromPhaseChange(1, TradingState.OPENING_AUCTION,
                AuctionSubPhase.UNCROSSING, 0L, System.nanoTime());
        OrderContext ctx = ctx(OrderType.MOO.wireValue(), TimeInForce.OPG.wireValue(), 0L);

        String result = validator.validate(ctx, 1, null, "D", 0, "CLIENT1", 0,
                System.currentTimeMillis());

        assertThat(result).isEqualTo("Auction TIF not valid in current trading phase");
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private PreTradeValidator newValidator(final EntryPolicy policy) {
        return new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                marketStateManager, stateCache, sessionRegistry,
                new KillSwitchRegistry(),
                membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                null, null, null, null, null,
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE,
                policy);
    }

    private static OrderContext ctx(final int orderType, final int timeInForce, final long price) {
        return new OrderContext(
                (1L << 48) | 1L, "AUC-001", 1, 1,
                0, orderType, timeInForce,
                price, 100L, 0L, 0L, 0, 0, 0L, 0L, null,
                0L, (byte) 0, 0, 0L, 0);
    }
}
