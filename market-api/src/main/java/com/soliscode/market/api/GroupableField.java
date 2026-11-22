/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Duration;
import java.util.Set;

/// The closed enumerated set of configuration fields that participate in
/// three-tier (instrument → group → venue) resolution.
///
/// Each constant carries the runtime `Class<T>` of its value type, which
/// the resolver's typed accessor (`InstrumentEffectiveConfigResolver
/// .effectiveValue(int, GroupableField<T>)`) uses for an unchecked cast
/// guarded by the per-field invariant declared here.
///
/// Adding a new group-able field is a one-line spec amendment plus an
/// addition to `InstrumentGroup`, `InstrumentEffectiveConfig`, and the
/// resolver's `resolve(int)` switch.
///
/// @param <T> the value type of the resolved field
public final class GroupableField<T> {

    /// Trading-schedule override, carried as opaque JSON at the
    /// `market-api` layer (the structured `TradingScheduleConfig` lives
    /// in `market-app`). Consumers that interpret the schedule deserialize
    /// the JSON themselves.
    public static final GroupableField<String> TRADING_SCHEDULE_JSON =
            new GroupableField<>("TRADING_SCHEDULE_JSON", String.class);

    /// RFQ quote-window duration override.
    public static final GroupableField<Duration> RFQ_QUOTE_WINDOW =
            new GroupableField<>("RFQ_QUOTE_WINDOW", Duration.class);

    /// RFQ dealer allow-list override (set of CompId strings). The cast
    /// to `Class<Set<String>>` is unchecked at runtime; consumer code
    /// is type-safe in practice because the constant is the only producer.
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static final GroupableField<Set<String>> RFQ_DEALERS =
            new GroupableField<>("RFQ_DEALERS", (Class) Set.class);

    /// Price-band parameters override, carried as opaque JSON.
    public static final GroupableField<String> PRICE_BAND_JSON =
            new GroupableField<>("PRICE_BAND_JSON", String.class);

    /// Risk-limit override (placeholder shape; F-018 owns the schema).
    public static final GroupableField<RiskLimitsConfig> RISK_LIMITS =
            new GroupableField<>("RISK_LIMITS", RiskLimitsConfig.class);

    /// Session-type eligibility override (set of `TradingMode` values).
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static final GroupableField<Set<TradingMode>> SESSION_TYPE_ELIGIBILITY =
            new GroupableField<>("SESSION_TYPE_ELIGIBILITY", (Class) Set.class);

    /// RFQ quote-window close-strategy override (T-0161).
    public static final GroupableField<RfqWindowType> RFQ_QUOTE_WINDOW_TYPE =
            new GroupableField<>("RFQ_QUOTE_WINDOW_TYPE", RfqWindowType.class);

    /// RFQ `MIN_DEALER` threshold override (T-0161).
    public static final GroupableField<Integer> RFQ_MIN_DEALERS =
            new GroupableField<>("RFQ_MIN_DEALERS", Integer.class);

    /// What the instrument's price is a price of, for its notional (T-0289).
    public static final GroupableField<PriceBasis> PRICE_BASIS =
            new GroupableField<>("PRICE_BASIS", PriceBasis.class);

    /// The contract multiplier in the instrument's notional, 1 or more (T-0289).
    public static final GroupableField<Long> CONTRACT_MULTIPLIER =
            new GroupableField<>("CONTRACT_MULTIPLIER", Long.class);

    /// When an RFQ's requester is shown the quotes: LIVE or SEALED (T-0303).
    public static final GroupableField<QuotePresentation> RFQ_QUOTE_PRESENTATION =
            new GroupableField<>("RFQ_QUOTE_PRESENTATION", QuotePresentation.class);

    /// The fewest dealer firms an RFQ must reach, 1 or more (T-0311, RQ-11).
    public static final GroupableField<Integer> RFQ_DEALERS_PER_REQUEST_MIN =
            new GroupableField<>("RFQ_DEALERS_PER_REQUEST_MIN", Integer.class);

    /// The most dealer firms an RFQ may name, from the minimum to `market.rfq.max-dealers`
    /// (T-0311, RQ-11).
    public static final GroupableField<Integer> RFQ_DEALERS_PER_REQUEST_MAX =
            new GroupableField<>("RFQ_DEALERS_PER_REQUEST_MAX", Integer.class);

    /// Which RFQ messages name the other side: FULL_DISCLOSURE, ANONYMOUS or POST_TRADE (T-0313,
    /// RQ-13).
    public static final GroupableField<RfqDisclosure> RFQ_DISCLOSURE =
            new GroupableField<>("RFQ_DISCLOSURE", RfqDisclosure.class);

    /// The fewest dealer firms an anonymous RFQ must reach, from 1 to `market.rfq.max-dealers`
    /// (T-0313, RQ-13).
    public static final GroupableField<Integer> RFQ_ANONYMOUS_MIN_DEALERS =
            new GroupableField<>("RFQ_ANONYMOUS_MIN_DEALERS", Integer.class);

    /// What losing dealers learn when an RFQ trades: NONE, TRADED_AWAY, COVER or BEST (T-0314,
    /// RQ-14).
    public static final GroupableField<RfqDealerFeedback> RFQ_DEALER_FEEDBACK =
            new GroupableField<>("RFQ_DEALER_FEEDBACK", RfqDealerFeedback.class);

    /// Whether an RFQ's invitations tell dealers the requested size (T-0312, RQ-12).
    public static final GroupableField<Boolean> RFQ_SHOW_SIZE_TO_DEALERS =
            new GroupableField<>("RFQ_SHOW_SIZE_TO_DEALERS", Boolean.class);

    /// The smallest size an RFQ quote may state and an acceptance take, below the size asked (T-0358);
    /// 0, none.
    public static final GroupableField<Long> RFQ_MIN_QUOTE_SIZE =
            new GroupableField<>("RFQ_MIN_QUOTE_SIZE", Long.class);

    /// Whether an RFQ quote's ValidUntilTime may fall after quoting closes (T-0361); PAST_CLOSE by default.
    public static final GroupableField<RfqQuoteLife> RFQ_QUOTE_LIFE =
            new GroupableField<>("RFQ_QUOTE_LIFE", RfqQuoteLife.class);

    private final String name;
    private final Class<T> type;

    private GroupableField(final String nameArg, final Class<T> typeArg) {
        this.name = nameArg;
        this.type = typeArg;
    }

    /// Returns the field's stable name (used in `sourceTier` JSON, audit
    /// logs, and admin tooling).
    ///
    /// @return the stable field name
    public String name() {
        return name;
    }

    /// Returns the runtime class of values this field carries.
    ///
    /// @return the value type
    public Class<T> type() {
        return type;
    }

    @Override
    public String toString() {
        return name;
    }
}
