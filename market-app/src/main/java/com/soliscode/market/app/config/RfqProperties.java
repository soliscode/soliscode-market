package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.soliscode.market.api.QuotePresentation;

/// `market.rfq.*` RFQ engine settings (T-0145 — formerly the
/// `MarketProperties.Rfq` nested record).
///
/// A setting left out takes its default whether or not the other settings of its block are given
/// (T-0280).
///
/// @param enabled whether RFQ is enabled
/// @param maxConcurrentRfqs max concurrent RFQ sessions; 0 or less means the default, 1024
/// @param maxDealers max dealers per RFQ; 0 or less means the default, 64
/// @param quoteWindow quote window settings
/// @param quoteType quote type settings
/// @param quoteSelection quote selection strategy settings
/// @param anonymization anonymization strategy settings
/// @param executionMode execution mode
/// @param selectionTimeoutSeconds selection timeout
/// @param doneAwayNotification whether to notify done-away dealers
/// @param quotePresentation T-0303: when requesters are shown the quotes, `LIVE` (the default, as each
///        arrives) or `SEALED` (together when quoting closes); an instrument or its group may override it
@ConfigurationProperties(prefix = "market.rfq")
public record RfqProperties(
        boolean enabled,
        int maxConcurrentRfqs,
        int maxDealers,
        @Nullable QuoteWindow quoteWindow,
        @Nullable QuoteType quoteType,
        @Nullable QuoteSelection quoteSelection,
        @Nullable Anonymization anonymization,
        @Nullable ExecutionMode executionMode,
        int selectionTimeoutSeconds,
        boolean doneAwayNotification,
        @Nullable QuotePresentation quotePresentation
) {
    /// The default of `max-concurrent-rfqs`.
    public static final int DEFAULT_MAX_CONCURRENT_RFQS = 1024;
    /// The default of `max-dealers`.
    public static final int DEFAULT_MAX_DEALERS = 64;

    /// Applies the defaults.
    @ConstructorBinding
    public RfqProperties {
        maxConcurrentRfqs = maxConcurrentRfqs > 0 ? maxConcurrentRfqs : DEFAULT_MAX_CONCURRENT_RFQS;
        maxDealers = maxDealers > 0 ? maxDealers : DEFAULT_MAX_DEALERS;
    }

    /// The settings before T-0303: quotes are presented LIVE.
    ///
    /// @param enabledArg                 whether RFQ is enabled
    /// @param maxConcurrentRfqsArg       max concurrent RFQ sessions
    /// @param maxDealersArg              max dealers per RFQ
    /// @param quoteWindowArg             quote window settings
    /// @param quoteTypeArg               quote type settings
    /// @param quoteSelectionArg          quote selection strategy settings
    /// @param anonymizationArg           anonymization strategy settings
    /// @param executionModeArg           execution mode
    /// @param selectionTimeoutSecondsArg selection timeout
    /// @param doneAwayNotificationArg    whether to notify done-away dealers
    public RfqProperties(final boolean enabledArg, final int maxConcurrentRfqsArg, final int maxDealersArg,
                         final @Nullable QuoteWindow quoteWindowArg, final @Nullable QuoteType quoteTypeArg,
                         final @Nullable QuoteSelection quoteSelectionArg,
                         final @Nullable Anonymization anonymizationArg,
                         final @Nullable ExecutionMode executionModeArg, final int selectionTimeoutSecondsArg,
                         final boolean doneAwayNotificationArg) {
        this(enabledArg, maxConcurrentRfqsArg, maxDealersArg, quoteWindowArg, quoteTypeArg, quoteSelectionArg,
                anonymizationArg, executionModeArg, selectionTimeoutSecondsArg, doneAwayNotificationArg, null);
    }

    /// RFQ execution mode.
    public enum ExecutionMode {
        /// Requester explicitly selects a quote.
        EXPLICIT,
        /// Auto-execute best quote.
        AUTO_BEST
    }

    /// Quote collection window settings.
    ///
    /// @param defaultType default window type; TIMER when left out
    /// @param timerSeconds timer duration in seconds; 0 or less means the default, 15
    /// @param minDealers minimum dealers before close; 0 or less means 1
    public record QuoteWindow(
            WindowType defaultType,
            int timerSeconds,
            int minDealers
    ) {
        /// The default of `timer-seconds`.
        public static final int DEFAULT_TIMER_SECONDS = 15;

        /// Applies the defaults.
        public QuoteWindow {
            defaultType = defaultType != null ? defaultType : WindowType.TIMER;
            timerSeconds = timerSeconds > 0 ? timerSeconds : DEFAULT_TIMER_SECONDS;
            minDealers = Math.max(1, minDealers);
        }

        /// The block's settings when it is left out.
        ///
        /// @return the defaults
        public static QuoteWindow defaults() {
            return new QuoteWindow(WindowType.TIMER, DEFAULT_TIMER_SECONDS, 1);
        }

        /// Quote window close strategy.
        public enum WindowType {
            /// Fixed timer.
            TIMER,
            /// Close when min dealers reached.
            MIN_DEALER,
            /// Requester controls close.
            REQUESTER_CLOSE,
            /// Close on first response.
            FIRST_RESPONSE
        }
    }

    /// Quote type settings.
    ///
    /// @param defaultValue default quote type, for a Quote without QuoteType (tag 537); TRADEABLE when
    ///        left out, as the RFQ requirements state (T-0280)
    public record QuoteType(
            QuoteTypeDefault defaultValue
    ) {
        /// Applies the default.
        public QuoteType {
            defaultValue = defaultValue != null ? defaultValue : QuoteTypeDefault.TRADEABLE;
        }

        /// The block's settings when it is left out.
        ///
        /// @return the defaults
        public static QuoteType defaults() {
            return new QuoteType(QuoteTypeDefault.TRADEABLE);
        }

        /// Default quote type.
        public enum QuoteTypeDefault {
            /// Indicative (non-binding) quotes.
            INDICATIVE,
            /// Tradeable (firm) quotes.
            TRADEABLE
        }
    }

    /// Quote selection strategy settings.
    ///
    /// @param strategy selection strategy; BEST_PRICE when left out
    public record QuoteSelection(
            SelectionStrategy strategy
    ) {
        /// Applies the default.
        public QuoteSelection {
            strategy = strategy != null ? strategy : SelectionStrategy.BEST_PRICE;
        }

        /// Quote selection strategy.
        public enum SelectionStrategy {
            /// Select by best price.
            BEST_PRICE,
            /// Select by best price and size.
            BEST_PRICE_AND_SIZE,
            /// Weighted scoring.
            WEIGHTED
        }
    }

    /// Anonymization strategy settings.
    ///
    /// @param strategy anonymization strategy; ANONYMOUS when left out
    public record Anonymization(
            AnonymizationStrategy strategy
    ) {
        /// Applies the default.
        public Anonymization {
            strategy = strategy != null ? strategy : AnonymizationStrategy.ANONYMOUS;
        }

        /// Counterparty anonymization strategy.
        public enum AnonymizationStrategy {
            /// Full disclosure of counterparties.
            FULL_DISCLOSURE,
            /// Fully anonymous.
            ANONYMOUS,
            /// Disclosed after trade.
            POST_TRADE
        }
    }
}
