/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.PublishedTotals;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0584 (ADR 058, sections 4 and 5) — the firm-wide and account checks add the other gateways'
/// published shares to the gateway's own counts (N-2F, R-2's firm layer, N-3, N-4), and a copy older
/// than the bound rejects, under `reject`, an order that adds exposure where such a rule has a limit.
@Tag("unit")
class PreTradeValidatorPublishedTotalsTest {

    /// A price of 1.00: an order of N costs N × 10,000 in notional units.
    private static final long ONE = PriceScale.UNIT;
    private static final long ORDER_ID = (1L << 48) | 1L;
    private static final int FIRM = 10;
    private static final int ACCOUNT = 1;
    private static final int INSTRUMENT = 1;
    private static final long MAX_AGE = 1_000_000_000L;
    private static final long NONE = -1L;
    private static final String STALE = PublishedTotalsGuard.STALE_TEXT;

    private final InMemoryInstrumentService instruments = new InMemoryInstrumentService();
    private final PositionStore positions = new PositionStore();
    private final DailyVolumeStore dailyVolumes = new DailyVolumeStore();
    private final FakeTotals totals = new FakeTotals();
    private final Set<Integer> sharedFirms = new HashSet<>();
    private final long[] clock = {5_000_000_000L};
    private OpenOrderTrackers sessionExposure = new OpenOrderTrackers(-1);
    private FirmOpenOrderTracker firmExposure = new FirmOpenOrderTracker(Map.of());
    private PublishedTotalsGuard.WhenStale whenStale = PublishedTotalsGuard.WhenStale.REJECT;
    /// T-0584: the firm tracker is made with no limits, as on a cluster gateway.
    private boolean trackerKnowsNoFirm;

    @BeforeEach
    void setUp() {
        instruments.applyInstrumentCreated(new Instrument(INSTRUMENT, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER, 0, 0,
                false, null, 0, 0, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        sharedFirms.add(FIRM);
    }

    // ------------------------------------------------------------ the others' values

    @Test
    @DisplayName("N-2F: the other gateways' firm exposure refuses an order that the own count alone admits")
    void othersFirmExposureRefusesN2F() {
        PreTradeValidator validator = validator(limits(NONE, NONE, NONE, 1_000_000L));
        totals.firmExposure = 900_000L;

        assertThat(validate(validator, buy(ONE, 20L))).as("200k own + 900k others > 1M")
                .isEqualTo(PreTradeValidator.FIRM_OPEN_EXPOSURE_EXCEEDED);
        assertThat(firmExposure.exposureOf(FIRM)).isZero();

        totals.firmExposure = 800_000L;
        assertThat(validate(validator, buy(ONE, 20L))).isNull();
        assertThat(firmExposure.exposureOf(FIRM)).as("only the own share is counted").isEqualTo(200_000L);
        assertThat(validator.firmCountedOf(ORDER_ID)).isEqualTo(200_000L);
    }

    @Test
    @DisplayName("N-2F refuses at the resolved limit, though the firm tracker was made knowing no firm (a cluster "
            + "gateway's sessions are mirrored in after it is made)")
    void n2fUsesTheResolvedLimit() {
        trackerKnowsNoFirm = true;
        PreTradeValidator validator = validator(limits(NONE, NONE, NONE, 1_000_000L));

        assertThat(validate(validator, buy(ONE, 110L))).as("1.1M own > the resolved 1M")
                .isEqualTo(PreTradeValidator.FIRM_OPEN_EXPOSURE_EXCEEDED);
        assertThat(validate(validator, buy(ONE, 100L))).isNull();
        assertThat(firmExposure.exposureOf(FIRM)).isEqualTo(1_000_000L);
    }

    @Test
    @DisplayName("R-2: the other gateways' resting orders of the firm refuse at its firm layer")
    void othersRestingOrdersRefuseR2() {
        PreTradeValidator validator = validator(limits(NONE, NONE, NONE, NONE));
        RestingOrderCounts counts = new RestingOrderCounts(0, 3, 0);
        validator.setRestingOrderCounts(counts);
        counts.tryAdd(77L, 1, FIRM);
        totals.firmResting = 2L;

        assertThat(validate(validator, buy(ONE, 1L))).isEqualTo(RestingOrderCounts.Layer.FIRM.refusal());
        assertThat(validator.restingCountedOf(ORDER_ID, false)).isFalse();

        totals.firmResting = 1L;
        assertThat(validate(validator, buy(ONE, 1L))).isNull();
        assertThat(counts.countOfFirm(FIRM)).isEqualTo(2);
        assertThat(validator.restingCountedOf(ORDER_ID, false)).as("the new order's own check").isTrue();
        assertThat(validator.restingCountedOf(ORDER_ID, true)).as("a replace asks the counts").isTrue();
        assertThat(validator.restingCountedOf(99L, true)).isFalse();
    }

    @Test
    @DisplayName("N-3: the other gateways' position of the account counts toward its limits")
    void othersPositionRefusesN3() {
        PreTradeValidator validator = validator(limits(100L, NONE, NONE, NONE));
        positions.onFill(ACCOUNT, INSTRUMENT, 0, 50L);
        totals.position = new PublishedTotals.Pair(40L, 0L);

        assertThat(validate(validator, buy(ONE, 20L))).as("50 own + 40 others + 20 > 100")
                .isEqualTo(PreTradeValidator.POSITION_LIMIT_EXCEEDED);

        totals.position = new PublishedTotals.Pair(40L, 20L);
        assertThat(validate(validator, buy(ONE, 20L))).as("the others sold 20: net 90").isNull();
    }

    @Test
    @DisplayName("N-4: the other gateways' daily quantity and notional count toward the account's limits")
    void othersDailyVolumeRefusesN4() {
        PreTradeValidator validator = validator(new RiskConfig(-1, -1, -1, 100L, 1_000_000L, -1, -1, -1));
        dailyVolumes.onFill(ACCOUNT, INSTRUMENT, 50L, 0L);
        totals.dailyVolume = new PublishedTotals.Pair(40L, 0L);

        assertThat(validate(validator, buy(ONE, 20L))).as("quantity: 50 + 40 + 20 > 100")
                .isEqualTo(PreTradeValidator.DAILY_VOLUME_EXCEEDED);

        totals.dailyVolume = new PublishedTotals.Pair(0L, 900_000L);
        assertThat(validate(validator, buy(ONE, 20L))).as("notional: 200k + 900k others > 1M")
                .isEqualTo(PreTradeValidator.DAILY_VOLUME_EXCEEDED);

        totals.dailyVolume = new PublishedTotals.Pair(30L, 700_000L);
        assertThat(validate(validator, buy(ONE, 20L))).isNull();
    }

    // ------------------------------------------------------------ a stale copy, reject

    @Test
    @DisplayName("stale: a new order for a firm with a session elsewhere under a firm limit is rejected, and the "
            + "exposure counted so far is given back")
    void staleRejectsASharedFirmUnderAFirmLimit() {
        sessionExposure = new OpenOrderTrackers(100_000_000L);
        PreTradeValidator validator = validator(new RiskConfig(-1, -1, -1, -1, -1, 100_000_000L, 1_000_000L, -1));
        PublishedTotalsGuard guard = guard(validator);
        totals.age = MAX_AGE + 1L;

        assertThat(validate(validator, buy(ONE, 20L))).isEqualTo(STALE);

        assertThat(sessionExposure.exposureOf(1)).as("step 24's count given back").isZero();
        assertThat(sessionExposure.notionalOf(ORDER_ID)).isEqualTo(-1L);
        assertThat(firmExposure.exposureOf(FIRM)).isZero();
        assertThat(guard.rejectedCount()).isEqualTo(1L);
        assertThat(guard.stale()).isTrue();
    }

    @Test
    @DisplayName("stale: a firm wholly on this gateway, under only firm limits, is admitted")
    void staleAdmitsAFirmWhollyOnThisGateway() {
        sharedFirms.clear();
        PreTradeValidator validator = validator(limits(NONE, NONE, NONE, 1_000_000L));
        RestingOrderCounts counts = new RestingOrderCounts(0, 5, 0);
        validator.setRestingOrderCounts(counts);
        PublishedTotalsGuard guard = guard(validator);
        totals.age = Long.MAX_VALUE;

        assertThat(validate(validator, buy(ONE, 20L))).isNull();
        assertThat(firmExposure.exposureOf(FIRM)).isEqualTo(200_000L);
        assertThat(counts.countOfFirm(FIRM)).isEqualTo(1);
        assertThat(guard.rejectedCount()).isZero();
    }

    @Test
    @DisplayName("stale: R-2's firm layer rejects for a shared firm, and only when a firm limit is set")
    void staleRejectsAtR2sFirmLayer() {
        PreTradeValidator validator = validator(limits(NONE, NONE, NONE, NONE));
        RestingOrderCounts counts = new RestingOrderCounts(0, 5, 0);
        validator.setRestingOrderCounts(counts);
        totals.age = Long.MAX_VALUE;

        assertThat(validate(validator, buy(ONE, 1L))).isEqualTo(STALE);
        assertThat(counts.total()).isZero();

        validator.setRestingOrderCounts(new RestingOrderCounts(5, 0, 0));
        assertThat(validate(validator, buy(ONE, 1L))).as("a session limit only").isNull();
    }

    @Test
    @DisplayName("stale: any order under an account limit (N-3 or N-4) is rejected, firm or none")
    void staleRejectsUnderAnAccountLimit() {
        totals.age = Long.MAX_VALUE;
        PreTradeValidator positionLimited = validator(limits(100L, NONE, NONE, NONE));
        assertThat(validate(positionLimited, buyFor(ONE, 1L, 0), 0)).isEqualTo(STALE);

        sharedFirms.clear();
        PreTradeValidator volumeLimited = validator(new RiskConfig(-1, -1, -1, 100L, -1, -1, -1, -1));
        assertThat(validate(volumeLimited, buy(ONE, 1L))).as("an account is not a firm's")
                .isEqualTo(STALE);
    }

    @Test
    @DisplayName("stale: an order under no limit of the four rules is admitted")
    void staleAdmitsAnOrderWithNoLimit() {
        totals.age = Long.MAX_VALUE;
        PreTradeValidator validator = validator(limits(NONE, NONE, NONE, NONE));
        validator.setRestingOrderCounts(new RestingOrderCounts(0, 0, 0));

        assertThat(validate(validator, buy(ONE, 1_000L))).isNull();
    }

    @Test
    @DisplayName("stale: a cancel passes")
    void staleLetsACancelThrough() {
        totals.age = Long.MAX_VALUE;
        PreTradeValidator validator = validator(limits(100L, NONE, NONE, 1_000_000L));

        assertThat(validator.validate(buy(ONE, 20L), INSTRUMENT, null, "F", FIRM, "SENDER", 0,
                System.currentTimeMillis())).isNull();
    }

    @Test
    @DisplayName("stale: a replace that raises neither quantity nor counted value passes; one that raises either is "
            + "rejected, a stop order's at its stop price")
    void staleReplaceRule() {
        PreTradeValidator validator = validator(limits(NONE, NONE, NONE, 100_000_000L));
        assertThat(validate(validator, buy(ONE, 40L))).as("fresh").isNull();
        totals.age = Long.MAX_VALUE;

        validator.replacing(40L, ONE, 0L);
        assertThat(replace(validator, buy(ONE, 30L))).as("a smaller quantity").isNull();
        assertThat(firmExposure.exposureOf(FIRM)).isEqualTo(300_000L);
        validator.replacing(30L, ONE, 0L);
        assertThat(replace(validator, buy(ONE, 30L))).as("the same order").isNull();

        validator.replacing(30L, ONE, 0L);
        assertThat(replace(validator, buy(ONE, 31L))).as("a raised quantity").isEqualTo(STALE);
        validator.replacing(30L, ONE, 0L);
        assertThat(replace(validator, buy(2 * ONE, 30L))).as("a raised price, so a raised value").isEqualTo(STALE);
        validator.replacing(30L, ONE, 0L);
        assertThat(replace(validator, buy(2 * ONE, 10L))).as("a raised price on a smaller value").isNull();
        assertThat(firmExposure.notionalOf(ORDER_ID)).isEqualTo(200_000L);

        validator.replacing(10L, 0L, ONE);
        assertThat(replace(validator, stopBuy(2 * ONE, 10L))).as("a stop order's raised stop price")
                .isEqualTo(STALE);

        assertThat(replace(validator, buy(ONE, 10L))).as("a replace whose order was not named is taken to add")
                .isEqualTo(STALE);
    }

    private static OrderContext stopBuy(final long stopPx, final long qty) {
        return new OrderContext(ORDER_ID, "ORD-001", INSTRUMENT, 1, Side.BUY.wireValue(), OrderType.STOP.wireValue(),
                0, 0L, qty, 0L, 0L, ACCOUNT, FIRM, 0L, 0L, null, stopPx, (byte) 0, 0, 0L, 0);
    }

    // ------------------------------------------------------------ continue, and the guard

    @Test
    @DisplayName("stale, with continue: the order is checked against the copy's values as they are")
    void staleWithContinueUsesTheCopy() {
        PreTradeValidator validator = validator(limits(NONE, NONE, NONE, 1_000_000L),
                PublishedTotalsGuard.WhenStale.CONTINUE);
        PublishedTotalsGuard guard = guard(validator);
        totals.age = Long.MAX_VALUE;
        totals.firmExposure = 900_000L;

        assertThat(validate(validator, buy(ONE, 20L))).isEqualTo(PreTradeValidator.FIRM_OPEN_EXPOSURE_EXCEEDED);
        totals.firmExposure = 0L;
        assertThat(validate(validator, buy(ONE, 20L))).isNull();
        assertThat(guard.stale()).as("still reported stale").isTrue();
        assertThat(guard.rejectedCount()).isZero();
    }

    @Test
    @DisplayName("the guard notes each change between fresh and stale, and counts the rejections")
    void theGuardFollowsTheAge() {
        PublishedTotalsGuard guard = new PublishedTotalsGuard(totals, MAX_AGE, PublishedTotalsGuard.WhenStale.REJECT,
                sharedFirms::contains, () -> clock[0]);
        totals.age = MAX_AGE;
        assertThat(guard.rejectsNow()).as("at the bound: fresh").isFalse();
        assertThat(guard.stale()).isFalse();
        assertThat(guard.ageNanos()).isEqualTo(MAX_AGE);
        assertThat(totals.askedAt).as("the guard's own clock").isEqualTo(clock[0]);

        totals.age = MAX_AGE + 1L;
        assertThat(guard.rejectsNow()).isTrue();
        assertThat(guard.stale()).isTrue();
        assertThat(guard.rejectsNow()).isTrue();

        totals.age = 0L;
        assertThat(guard.rejectsNow()).isFalse();
        assertThat(guard.stale()).isFalse();

        guard.rejected();
        guard.rejected();
        assertThat(guard.rejectedCount()).isEqualTo(2L);
        assertThat(guard.firmShared(FIRM)).isTrue();
        assertThat(guard.firmShared(11)).isFalse();
        assertThat(guard.firmShared(0)).as("no firm").isFalse();
        assertThat(guard.copy()).isSameAs(totals);
    }

    @Test
    @DisplayName("with no copy set, every check counts this gateway alone")
    void noCopyCountsTheGatewayAlone() {
        PreTradeValidator validator = validator(limits(NONE, NONE, NONE, 1_000_000L));
        validator.setPublishedTotals(null);
        totals.firmExposure = 999_999_999L;
        totals.age = Long.MAX_VALUE;

        assertThat(validate(validator, buy(ONE, 20L))).isNull();
    }

    @Test
    @DisplayName("notionalBasis is the lookup's, the default without one; firmCountedOf is 0 when not counted")
    void whatTheTrackersHold() {
        PreTradeValidator validator = validator(limits(NONE, NONE, NONE, NONE));
        assertThat(validator.notionalBasis(INSTRUMENT)).isEqualTo(NotionalBasis.DEFAULT);
        assertThat(validate(validator, buy(ONE, 20L))).isNull();
        assertThat(validator.firmCountedOf(ORDER_ID)).as("no firm limit resolved").isZero();
        assertThat(validator.restingCountedOf(ORDER_ID, false)).as("no resting counts").isFalse();

        NotionalBasis par = new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 1_000L);
        validator.setNotionalBasisLookup(new EffectiveConfigLookup() {
            @Override
            public <T> @Nullable T effectiveValue(final int instrumentId, final GroupableField<T> field) {
                return null;
            }

            @Override
            public NotionalBasis notionalBasis(final int instrumentId) {
                return instrumentId == INSTRUMENT ? par : NotionalBasis.DEFAULT;
            }
        });
        assertThat(validator.notionalBasis(INSTRUMENT)).isEqualTo(par);
        assertThat(validator.notionalBasis(2)).isEqualTo(NotionalBasis.DEFAULT);
    }

    // ------------------------------------------------------------ helpers

    /// The four limits: net long (N-3), daily quantity (N-4), session exposure (N-2), firm exposure.
    private static RiskConfig limits(final long maxNetLong, final long maxDailyQty, final long maxOpenExposure,
            final long maxFirmExposure) {
        return new RiskConfig(maxNetLong, -1, -1, maxDailyQty, -1, maxOpenExposure, maxFirmExposure, -1);
    }

    private PublishedTotalsGuard guard(final PreTradeValidator validator) {
        PublishedTotalsGuard guard = new PublishedTotalsGuard(totals, MAX_AGE, whenStale, sharedFirms::contains,
                () -> clock[0]);
        validator.setPublishedTotals(guard);
        return guard;
    }

    private PreTradeValidator validator(final RiskConfig risk) {
        return validator(risk, PublishedTotalsGuard.WhenStale.REJECT);
    }

    private PreTradeValidator validator(final RiskConfig risk, final PublishedTotalsGuard.WhenStale when) {
        MarketStateManager market = new MarketStateManager();
        market.open();
        SessionTradingStateCache states = new SessionTradingStateCache();
        states.setState(INSTRUMENT, TradingState.CONTINUOUS);
        SessionRegistry sessions = new SessionRegistry();
        sessions.register(new SessionRegistry.SessionInfo("SENDER", "TARGET", 0,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        sessions.bindSessionId(1, Objects.requireNonNull(sessions.get("SENDER", "TARGET")));
        InMemorySystemConfigService config = new InMemorySystemConfigService();
        for (final LimitType type : LimitType.values()) {
            config.applyReplayed(Objects.requireNonNull(RiskKeys.BY_LIMIT_TYPE.get(type)), risk.limitFor(type));
        }
        long firmLimit = risk.limitFor(LimitType.MAX_FIRM_OPEN_EXPOSURE);
        firmExposure = new FirmOpenOrderTracker(firmLimit > 0 && !trackerKnowsNoFirm ? Map.of(FIRM, firmLimit)
                : Map.of());
        PreTradeValidator validator = new PreTradeValidator(instruments, new LastTradePriceCache(16),
                new BestPriceCache(16), market, states, sessions, new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                positions, dailyVolumes, sessionExposure, firmExposure, new LimitResolver(config),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
        whenStale = when;
        guard(validator);
        return validator;
    }

    private static OrderContext buy(final long price, final long qty) {
        return buyFor(price, qty, FIRM);
    }

    private static OrderContext buyFor(final long price, final long qty, final int firmId) {
        return new OrderContext(ORDER_ID, "ORD-001", INSTRUMENT, 1, Side.BUY.wireValue(), OrderType.LIMIT.wireValue(),
                0, price, qty, 0L, 0L, ACCOUNT, firmId, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private static @Nullable String validate(final PreTradeValidator validator, final OrderContext ctx) {
        return validate(validator, ctx, FIRM);
    }

    private static @Nullable String validate(final PreTradeValidator validator, final OrderContext ctx,
            final int firmId) {
        return validator.validate(ctx, INSTRUMENT, null, "D", firmId, "SENDER", 0, System.currentTimeMillis());
    }

    private static @Nullable String replace(final PreTradeValidator validator, final OrderContext ctx) {
        return validator.validate(ctx, INSTRUMENT, null, "G", FIRM, "SENDER", 0, System.currentTimeMillis());
    }

    /// A copy whose values and age a test sets.
    static final class FakeTotals implements PublishedTotals {
        long firmExposure;
        long firmResting;
        Pair position = Pair.ZERO;
        Pair dailyVolume = Pair.ZERO;
        long age;
        long askedAt = Long.MIN_VALUE;

        @Override
        public Pair firm(final int firmId) {
            return new Pair(firmExposure, firmResting);
        }

        @Override
        public Pair position(final int accountId, final int instrumentId) {
            return position;
        }

        @Override
        public Pair dailyVolume(final int accountId, final int instrumentId) {
            return dailyVolume;
        }

        @Override
        public long ageNanos(final long nowNanos) {
            askedAt = nowNanos;
            return age;
        }
    }
}
