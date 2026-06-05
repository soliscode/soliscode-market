package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.rfq.*` RFQ engine settings (T-0145 — formerly the
/// `MarketProperties.Rfq` nested record).
///
/// @param enabled whether RFQ is enabled
/// @param maxConcurrentRfqs max concurrent RFQ sessions
/// @param maxDealers max dealers per RFQ
/// @param quoteWindow quote window settings
/// @param quoteType quote type settings
/// @param quoteSelection quote selection strategy settings
/// @param anonymization anonymization strategy settings
/// @param executionMode execution mode
/// @param selectionTimeoutSeconds selection timeout
/// @param doneAwayNotification whether to notify done-away dealers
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
        boolean doneAwayNotification
) {
    /// RFQ execution mode.
    public enum ExecutionMode {
        /// Requester explicitly selects a quote.
        EXPLICIT,
        /// Auto-execute best quote.
        AUTO_BEST
    }

    /// Quote collection window settings.
    ///
    /// @param defaultType default window type
    /// @param timerSeconds timer duration in seconds
    /// @param minDealers minimum dealers before close
    public record QuoteWindow(
            WindowType defaultType,
            int timerSeconds,
            int minDealers
    ) {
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
    /// @param defaultValue default quote type
    public record QuoteType(
            QuoteTypeDefault defaultValue
    ) {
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
    /// @param strategy selection strategy
    public record QuoteSelection(
            SelectionStrategy strategy
    ) {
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
    /// @param strategy anonymization strategy
    public record Anonymization(
            AnonymizationStrategy strategy
    ) {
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
