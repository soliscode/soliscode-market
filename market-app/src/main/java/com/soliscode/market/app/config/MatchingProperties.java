package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.soliscode.market.api.EntryPolicy;

/// `market.matching.*` configuration tree for the matching engine (T-0145).
///
/// Extracted from the former `MatchingProperties` nested record as
/// part of the per-subsystem properties split. Defaults that previously
/// lived as `DEFAULT_*` constants and null-block fallbacks in
/// `MatchingConfiguration` now live here, in the canonical constructor —
/// an absent `market.matching` block binds to a fully-defaulted instance.
///
/// Boxed `Integer` components distinguish *absent* (null → default) from
/// *explicitly invalid* (e.g. `thread-count: 0` stays `0` so
/// `MarketConfigValidator` can reject it, exactly as before the split).
///
/// `@ConstructorBinding` placed on the canonical constructor per
/// `feedback_record_constructor_binding.md` — without it Spring's
/// nested-record binder silently produces nulls under mixed CLI+YAML
/// sources.
///
/// @param threadCount number of matching threads (default 1)
/// @param cancelReplacePriority cancel-replace priority policy
///        (default `PRESERVE_ON_DECREASE_ONLY`)
/// @param selfMatchPrevention self-match prevention mode (default `NONE`)
/// @param marketOrderNoLiquidity market order behavior when no liquidity
///        (default `CANCEL`)
/// @param marketOrderPriceProtection market order price protection mode
///        (default `NONE`)
/// @param marketOrderCollar market order collar settings; null when
///        protection is `NONE`
/// @param orderStatePoolSize pre-allocated order state pool size
///        (default 10,000)
/// @param poolExhaustionPolicy behavior when pool is exhausted
///        (default `REJECT`)
/// @param maxPriceLevelsPerInstrument max price levels per instrument
///        (default 500)
/// @param maxOrdersPerLevel max resting orders per price level (default 100)
/// @param stopTriggerMode stop order trigger mode; no default — absence
///        deliberately skips the DEFERRED batch-size validation
/// @param stopTriggerBatchSize stop trigger batch size
/// @param stopCascadeDepthLimit max stop cascade depth (default 8)
/// @param stopTriggerFanOutLimit max stop trigger fan-out
/// @param stopMaxLevels max stop-list price levels (default 200)
/// @param stopMaxOrders max stop-list orders (default 2,000)
/// @param bookChangedPoolSize BookChanged buffer pool size (default 256)
/// @param bookChangedMaxDepth BookChanged buffer max depth (default 10)
/// @param engineResultPoolSize pre-allocated per-engine result-event pool
///        (default 1,024); growth past it is allocation on the matching
///        thread and is surfaced via WARN (T-0142)
/// @param iceberg iceberg order settings; null = `SAME_PRIORITY` default
/// @param peg peg order settings (Feature 025); null disables peg orders
/// @param auction auction settings (Feature 035); defaults to STRICT with
///        freezes disabled when absent
@ConfigurationProperties(prefix = "market.matching")
public record MatchingProperties(
        Integer threadCount,
        CancelReplacePriority cancelReplacePriority,
        SelfMatchPrevention selfMatchPrevention,
        MarketOrderNoLiquidity marketOrderNoLiquidity,
        MarketOrderPriceProtection marketOrderPriceProtection,
        @Nullable MarketOrderCollar marketOrderCollar,
        Integer orderStatePoolSize,
        PoolExhaustionPolicy poolExhaustionPolicy,
        Integer maxPriceLevelsPerInstrument,
        Integer maxOrdersPerLevel,
        @Nullable StopTriggerMode stopTriggerMode,
        int stopTriggerBatchSize,
        Integer stopCascadeDepthLimit,
        int stopTriggerFanOutLimit,
        Integer stopMaxLevels,
        Integer stopMaxOrders,
        Integer bookChangedPoolSize,
        Integer bookChangedMaxDepth,
        Integer engineResultPoolSize,
        @Nullable IcebergConfig iceberg,
        @Nullable Peg peg,
        Auction auction
) {
    /// Canonical constructor — applies subsystem defaults for absent keys.
    /// `@ConstructorBinding` is required because the record declares an
    /// additional convenience constructor below.
    @ConstructorBinding
    public MatchingProperties {
        if (threadCount == null) {
            threadCount = 1;
        }
        if (cancelReplacePriority == null) {
            cancelReplacePriority = CancelReplacePriority.PRESERVE_ON_DECREASE_ONLY;
        }
        if (selfMatchPrevention == null) {
            selfMatchPrevention = SelfMatchPrevention.NONE;
        }
        if (marketOrderNoLiquidity == null) {
            marketOrderNoLiquidity = MarketOrderNoLiquidity.CANCEL;
        }
        if (marketOrderPriceProtection == null) {
            marketOrderPriceProtection = MarketOrderPriceProtection.NONE;
        }
        if (orderStatePoolSize == null) {
            orderStatePoolSize = 10_000;
        }
        if (poolExhaustionPolicy == null) {
            poolExhaustionPolicy = PoolExhaustionPolicy.REJECT;
        }
        if (maxPriceLevelsPerInstrument == null) {
            maxPriceLevelsPerInstrument = 500;
        }
        if (maxOrdersPerLevel == null) {
            maxOrdersPerLevel = 100;
        }
        if (stopCascadeDepthLimit == null) {
            stopCascadeDepthLimit = 8;
        }
        if (stopMaxLevels == null) {
            stopMaxLevels = 200;
        }
        if (stopMaxOrders == null) {
            stopMaxOrders = 2_000;
        }
        if (bookChangedPoolSize == null) {
            bookChangedPoolSize = 256;
        }
        if (bookChangedMaxDepth == null) {
            bookChangedMaxDepth = 10;
        }
        if (engineResultPoolSize == null) {
            engineResultPoolSize = 1_024;
        }
        if (auction == null) {
            auction = new Auction();
        }
    }

    /// Convenience constructor producing an all-defaults instance —
    /// equivalent to an absent `market.matching` block.
    public MatchingProperties() {
        this(1,
                CancelReplacePriority.PRESERVE_ON_DECREASE_ONLY,
                SelfMatchPrevention.NONE,
                MarketOrderNoLiquidity.CANCEL,
                MarketOrderPriceProtection.NONE,
                /* marketOrderCollar */ null,
                10_000,
                PoolExhaustionPolicy.REJECT,
                500, 100,
                /* stopTriggerMode */ null,
                /* stopTriggerBatchSize */ 0,
                8,
                /* stopTriggerFanOutLimit */ 0,
                200, 2_000, 256, 10, 1_024,
                /* iceberg */ null, /* peg */ null,
                new Auction());
    }

    /// Cancel-replace time priority policy.
    public enum CancelReplacePriority {
        /// Reset priority on any change.
        RESET_ON_ANY_CHANGE,
        /// Preserve priority on quantity decrease only.
        PRESERVE_ON_DECREASE_ONLY
    }

    /// Self-match prevention mode.
    public enum SelfMatchPrevention {
        /// Disabled.
        NONE,
        /// Cancel the aggressive order.
        CANCEL_AGGRESSIVE,
        /// Cancel the resting order.
        CANCEL_RESTING,
        /// Cancel both orders.
        CANCEL_BOTH
    }

    /// Market order behavior when no liquidity exists.
    public enum MarketOrderNoLiquidity {
        /// Cancel the order.
        CANCEL,
        /// Hold the order on the book.
        HOLD,
        /// Reject if book is empty.
        REJECT_IF_EMPTY
    }

    /// Market order price protection mode.
    public enum MarketOrderPriceProtection {
        /// No protection.
        NONE,
        /// Collar-based protection.
        COLLAR
    }

    /// Behavior when the order state pool is exhausted.
    public enum PoolExhaustionPolicy {
        /// Reject new orders.
        REJECT,
        /// Throw an exception.
        THROW
    }

    /// Stop order trigger evaluation mode.
    public enum StopTriggerMode {
        /// Deferred batch evaluation.
        DEFERRED,
        /// Inline evaluation.
        INLINE
    }

    /// Market order collar settings.
    ///
    /// @param reference collar reference price source
    /// @param widthBps collar width in basis points
    public record MarketOrderCollar(
            @Nullable CollarReference reference,
            int widthBps
    ) {
        /// Collar reference price source.
        public enum CollarReference {
            /// Use last trade price.
            LAST_TRADE,
            /// Use best opposite price.
            BEST_OPPOSITE
        }
    }

    /// Iceberg order configuration.
    ///
    /// @param displayPriorityRule display quantity priority rule
    public record IcebergConfig(
            @Nullable DisplayPriorityRule displayPriorityRule
    ) {
        /// Display quantity priority rule for iceberg orders.
        public enum DisplayPriorityRule {
            /// Same priority as hidden quantity.
            SAME_PRIORITY,
            /// Display quantity gets higher priority.
            DISPLAY_FIRST
        }
    }

    /// Peg order configuration (Feature 025). A setting left out takes its default whether or not
    /// the block's other settings are given (T-0280).
    ///
    /// @param enabled whether peg orders are globally enabled
    /// @param enabledTypes enabled peg type names (BID_PEG, ASK_PEG, MID_PEG, MARKET_PEG); all four
    ///        when left out or empty
    /// @param offsetMode offset restriction policy
    /// @param unavailableReferenceAction action when reference price is unavailable
    /// @param nonContinuousPhaseAction action during non-continuous trading phases
    /// @param repriceCascadeDepthLimit maximum reprice cascade depth, at most 64; 0 or less means the
    ///        default, 8
    /// @param defaultTickSize market-wide default tick size in fixed-point units (10_000 = 1.0000);
    ///        per-instrument tickSize overrides this; 0 means use engine default of 1
    public record Peg(
            boolean enabled,
            List<String> enabledTypes,
            @Nullable OffsetMode offsetMode,
            @Nullable UnavailableReferenceAction unavailableReferenceAction,
            @Nullable NonContinuousPhaseAction nonContinuousPhaseAction,
            int repriceCascadeDepthLimit,
            long defaultTickSize
    ) {
        /// The default of `enabled-types`: every peg type.
        public static final List<String> DEFAULT_ENABLED_TYPES =
                List.of("BID_PEG", "ASK_PEG", "MID_PEG", "MARKET_PEG");
        /// The default of `reprice-cascade-depth-limit`.
        public static final int DEFAULT_REPRICE_CASCADE_DEPTH_LIMIT = 8;

        /// Applies the defaults.
        public Peg {
            enabledTypes = enabledTypes != null && !enabledTypes.isEmpty()
                    ? List.copyOf(enabledTypes) : DEFAULT_ENABLED_TYPES;
            repriceCascadeDepthLimit = repriceCascadeDepthLimit > 0
                    ? repriceCascadeDepthLimit : DEFAULT_REPRICE_CASCADE_DEPTH_LIMIT;
        }

        /// Offset restriction policy for peg orders.
        public enum OffsetMode {
            /// No offset permitted.
            NO_OFFSET,
            /// Only positive (buy-improving) offsets.
            POSITIVE_ONLY,
            /// Any signed offset.
            ANY_OFFSET
        }

        /// Action when the reference price is unavailable.
        public enum UnavailableReferenceAction {
            /// Accept the order and hold it dormant.
            ACCEPT_AND_HOLD,
            /// Reject the order.
            REJECT
        }

        /// Action during non-continuous trading phases.
        public enum NonContinuousPhaseAction {
            /// Hold existing peg orders dormant.
            HOLD_DORMANT,
            /// Reject new peg orders.
            REJECT
        }
    }

    /// Auction settings (Feature 035). Drives the venue-wide auction
    /// entry policy (`STRICT` or `STAGED`), the new-order/cancel freeze
    /// windows, and the per-instrument pending-queue capacity.
    ///
    /// @param entryPolicy           Auction entry policy
    ///                              (`STRICT` or `STAGED`); defaults to
    ///                              `STRICT` when null
    /// @param newOrderFreezeMillis  New-order freeze window in
    ///                              milliseconds before the uncross
    ///                              deadline (`0` disables the gate);
    ///                              must be `>= 0`
    /// @param cancelFreezeMillis    Cancel freeze window in
    ///                              milliseconds before the uncross
    ///                              deadline (`0` disables the gate);
    ///                              must be `>= 0`
    /// @param pendingQueueCapacity  Per-instrument pending-queue
    ///                              capacity used by `STAGED` entry
    ///                              policy; defaults to `4096` when
    ///                              `<= 0`
    public record Auction(
            @Nullable EntryPolicy entryPolicy,
            long newOrderFreezeMillis,
            long cancelFreezeMillis,
            int pendingQueueCapacity
    ) {
        /// Canonical constructor — `@ConstructorBinding` is required
        /// because the record declares an additional convenience
        /// constructor below; without it Spring's record binding
        /// silently produces null under mixed CLI+YAML sources. See
        /// `feedback_record_constructor_binding.md`.
        @ConstructorBinding
        public Auction {
            if (entryPolicy == null) {
                entryPolicy = EntryPolicy.STRICT;
            }
            if (newOrderFreezeMillis < 0) {
                throw new IllegalArgumentException(
                        "market.matching.auction.new-order-freeze-millis must be >= 0, got "
                                + newOrderFreezeMillis);
            }
            if (cancelFreezeMillis < 0) {
                throw new IllegalArgumentException(
                        "market.matching.auction.cancel-freeze-millis must be >= 0, got "
                                + cancelFreezeMillis);
            }
            if (pendingQueueCapacity <= 0) {
                pendingQueueCapacity = 4096;
            }
        }

        /// Convenience constructor returning the default
        /// (`STRICT`, both freezes disabled, queue capacity 4096).
        /// Used by tests and unconfigured deployments.
        public Auction() {
            this(EntryPolicy.STRICT, 0L, 0L, 4096);
        }

        /// Returns the resolved entry policy, never null. The
        /// canonical constructor coerces null to STRICT but
        /// jspecify's `@Nullable` accessor forces an explicit
        /// non-null read here.
        ///
        /// @return the configured entry policy, or STRICT when unset
        public EntryPolicy resolvedEntryPolicy() {
            return entryPolicy != null ? entryPolicy : EntryPolicy.STRICT;
        }
    }
}
