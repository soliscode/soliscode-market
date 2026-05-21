package com.soliscode.market.session;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.ValidationResult;
import com.soliscode.market.api.Validator;

/// Typed `ConfigKey` constants for venue-wide risk limits.
///
/// Phase 1 (Feature 031) declared three demo keys; Phase 2 extends the
/// catalog to cover every `LimitType` so `RiskConfigReloader` can route
/// all eight risk limits through the typed `SystemConfigService` API.
///
/// All risk keys require `ConfigRole.RISK_ADMIN` — `VENUE_OPERATOR`
/// implicitly satisfies every role and remains able to mutate them.
///
/// Keys use the same dotted-path names as `LimitType.configKey()` so
/// the legacy `ConfigProvider` bridge transparently surfaces them for
/// `LimitResolver` reads (that consumer is still on the legacy API).
public final class RiskKeys {

    /// Maximum net long position per account (units). Feature 018 Rule N-1.
    public static final ConfigKey<Long> MAX_NET_LONG_POSITION = new ConfigKey<>(
            "risk.max-net-long-position",
            Long.class,
            /*default=*/1_000_000L,
            Mutability.LIVE,
            TakesEffect.PER_ORDER,
            ConfigRole.RISK_ADMIN,
            positiveLong("MAX_NET_LONG_POSITION"));

    /// Maximum net short position per account (units).
    public static final ConfigKey<Long> MAX_NET_SHORT_POSITION = new ConfigKey<>(
            "risk.max-net-short-position",
            Long.class,
            /*default=*/1_000_000L,
            Mutability.LIVE,
            TakesEffect.PER_ORDER,
            ConfigRole.RISK_ADMIN,
            positiveLong("MAX_NET_SHORT_POSITION"));

    /// Maximum gross position per account (units).
    public static final ConfigKey<Long> MAX_GROSS_POSITION = new ConfigKey<>(
            "risk.max-gross-position",
            Long.class,
            /*default=*/2_000_000L,
            Mutability.LIVE,
            TakesEffect.PER_ORDER,
            ConfigRole.RISK_ADMIN,
            positiveLong("MAX_GROSS_POSITION"));

    /// Maximum daily cumulative quantity per account. Feature 018 Rule N-3.
    public static final ConfigKey<Long> MAX_DAILY_QTY = new ConfigKey<>(
            "risk.max-daily-qty",
            Long.class,
            /*default=*/1_000_000L,
            Mutability.LIVE,
            TakesEffect.PER_ORDER,
            ConfigRole.RISK_ADMIN,
            positiveLong("MAX_DAILY_QTY"));

    /// Maximum daily cumulative notional per account.
    public static final ConfigKey<Long> MAX_DAILY_NOTIONAL = new ConfigKey<>(
            "risk.max-daily-notional",
            Long.class,
            /*default=*/100_000_000_000L,
            Mutability.LIVE,
            TakesEffect.PER_ORDER,
            ConfigRole.RISK_ADMIN,
            positiveLong("MAX_DAILY_NOTIONAL"));

    /// Maximum open exposure per account.
    public static final ConfigKey<Long> MAX_OPEN_EXPOSURE = new ConfigKey<>(
            "risk.max-open-exposure",
            Long.class,
            /*default=*/10_000_000_000L,
            Mutability.LIVE,
            TakesEffect.PER_ORDER,
            ConfigRole.RISK_ADMIN,
            positiveLong("MAX_OPEN_EXPOSURE"));

    /// Maximum open exposure per firm.
    public static final ConfigKey<Long> MAX_FIRM_OPEN_EXPOSURE = new ConfigKey<>(
            "risk.max-firm-open-exposure",
            Long.class,
            /*default=*/100_000_000_000L,
            Mutability.LIVE,
            TakesEffect.PER_ORDER,
            ConfigRole.RISK_ADMIN,
            positiveLong("MAX_FIRM_OPEN_EXPOSURE"));

    /// Maximum notional value per single order (fixed-point × 10,000).
    /// Feature 018 Rule N-4. Validated PER_ORDER at pre-trade check.
    public static final ConfigKey<Long> MAX_ORDER_NOTIONAL = new ConfigKey<>(
            "risk.max-order-notional",
            Long.class,
            /*default=*/10_000_000_000_000L,
            Mutability.LIVE,
            TakesEffect.PER_ORDER,
            ConfigRole.RISK_ADMIN,
            positiveLong("MAX_ORDER_NOTIONAL"));

    /// Lookup from `LimitType` to the typed `ConfigKey<Long>`. Built once
    /// at class load; reused by `RiskConfigReloader` and any consumer
    /// that needs to cross-reference the two enumerations.
    public static final Map<LimitType, ConfigKey<Long>> BY_LIMIT_TYPE;

    static {
        EnumMap<LimitType, ConfigKey<Long>> map = new EnumMap<>(LimitType.class);
        map.put(LimitType.MAX_NET_LONG_POSITION, MAX_NET_LONG_POSITION);
        map.put(LimitType.MAX_NET_SHORT_POSITION, MAX_NET_SHORT_POSITION);
        map.put(LimitType.MAX_GROSS_POSITION, MAX_GROSS_POSITION);
        map.put(LimitType.MAX_DAILY_QTY, MAX_DAILY_QTY);
        map.put(LimitType.MAX_DAILY_NOTIONAL, MAX_DAILY_NOTIONAL);
        map.put(LimitType.MAX_OPEN_EXPOSURE, MAX_OPEN_EXPOSURE);
        map.put(LimitType.MAX_FIRM_OPEN_EXPOSURE, MAX_FIRM_OPEN_EXPOSURE);
        map.put(LimitType.MAX_ORDER_NOTIONAL, MAX_ORDER_NOTIONAL);
        BY_LIMIT_TYPE = Collections.unmodifiableMap(map);
    }

    private RiskKeys() {}

    private static Validator<Long> positiveLong(final String name) {
        return (v, snap) -> v == null || v <= 0L
                ? ValidationResult.reject(
                        "OUT_OF_RANGE",
                        name + " must be positive; got " + v)
                : ValidationResult.OK;
    }
}
