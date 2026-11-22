/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import com.soliscode.market.api.QuotePresentation;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;

/// `market.rfq.*` RFQ engine settings (T-0145 — formerly the
/// `MarketProperties.Rfq` nested record).
///
/// A setting left out takes its default whether or not the other settings of its block are given
/// (T-0280).
///
/// @param enabled whether RFQ is enabled
/// @param maxConcurrentRfqs max concurrent RFQ sessions; 0 or less means the default, 1024
/// @param maxDealers max dealers per RFQ, at most 1,024 (T-0309: the most a best-execution record lists;
///     refused at start-up above); 0 or less means the default, 64
/// @param quoteWindow quote window settings
/// @param quoteType quote type settings
/// @param quoteSelection quote selection strategy settings
/// @param anonymization anonymization strategy settings
/// @param executionMode execution mode: EXPLICIT (the default), the requester accepts a quote, or AUTO_BEST,
///        the venue executes the best tradeable quote when quoting closes
/// @param selectionTimeoutSeconds selection timeout
/// @param dealerFeedback T-0314 (RQ-14): what losing dealers learn when an RFQ trades, the venue's level:
///        `NONE`, `TRADED_AWAY` (the default), `COVER` or `BEST`; an instrument or its group may override
///        it. Replaces `done-away-notification`, which start-up refuses
/// @param quotePresentation T-0303: when requesters are shown the quotes, `LIVE` (the default, as each
///        arrives) or `SEALED` (together when quoting closes); an instrument or its group may override it
/// @param allowNegotiation T-0304 (Feature 011 Rule NEG-0): whether a requester may counter a quote
///        (QuoteResponse QuoteRespType 2); false, the default, refuses a counter. Start-up fails if it is
///        true with execution-mode AUTO_BEST
/// @param negotiationTimeoutSeconds T-0304 (Feature 011 Rule NEG): seconds a counter may wait for the
///        dealer's answer; 0, the default, sets no limit. Any other value fails start-up until the
///        negotiation timer is built (T-0318)
/// @param quantityMatching T-0304 (Feature 011 Rule TE-4): how a quote's size is matched against the
///        request: EXACT (the default) refuses a quote of another size; DEALER_QUANTITY trades the
///        quote's size; MINIMUM trades the smaller of the two
/// @param timerBatchSize T-0304: the most RFQ timers (window, selection and quote expiries) the timer
///        thread fires per tick; the rest fire on the next ticks. 0 or less means the default, 50
/// @param expiryBatchSize T-0304: the most quote expiries (ValidUntilTime) the timer thread fires per
///        tick; the rest fire on the next ticks. 0 or less means the default, 50
/// @param noDealerList T-0352: what a QuoteRequest on an instrument that names no dealer list (nor
///        its `rfq_dealer_allowlist` rows, nor its group) gets: EVERYONE (the default) invites every
///        dealer logged on; REJECT refuses it (QuoteRequestReject 658=8)
/// @param showSizeToDealers T-0312 (RQ-12): whether the venue's RFQ invitations carry the size, `true` (the
///        default) or `false`; an instrument or its group may override it
/// @param minQuoteSize T-0358: the smallest size a quote may state and an acceptance take, below the size
///        asked, the venue's; 0 (the default) sets none. An instrument or its group may override it; a
///        negative value fails start-up
/// @param quoteLife T-0361: whether a quote's ValidUntilTime may fall after quoting closes, the venue's:
///        PAST_CLOSE (the default) or END_AT_CLOSE; an instrument or its group may override it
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
        @Nullable RfqDealerFeedback dealerFeedback,
        @Nullable QuotePresentation quotePresentation,
        boolean allowNegotiation,
        int negotiationTimeoutSeconds,
        @Nullable QuantityMatching quantityMatching,
        int timerBatchSize,
        int expiryBatchSize,
        @Nullable NoDealerList noDealerList,
        @Nullable Boolean showSizeToDealers,
        long minQuoteSize,
        @Nullable RfqQuoteLife quoteLife
) {
    /// The default of `max-concurrent-rfqs`.
    public static final int DEFAULT_MAX_CONCURRENT_RFQS = 1024;
    /// The default of `max-dealers`.
    public static final int DEFAULT_MAX_DEALERS = 64;
    /// The default of `timer-batch-size` and `expiry-batch-size` (T-0304).
    public static final int DEFAULT_BATCH_SIZE = 50;
    /// T-0309: the quotes an RFQ's best-execution record lists when `market.rfq.max-dealers` is lower.
    public static final int DEFAULT_BEST_EXECUTION_MAX_QUOTES = 64;

    /// Applies the defaults.
    @ConstructorBinding
    public RfqProperties {
        maxConcurrentRfqs = positiveOr(maxConcurrentRfqs, DEFAULT_MAX_CONCURRENT_RFQS);
        maxDealers = positiveOr(maxDealers, DEFAULT_MAX_DEALERS);
        // T-0304: left out, the requester accepts (Feature 011's default).
        executionMode = orElse(executionMode, ExecutionMode.EXPLICIT);
        quantityMatching = orElse(quantityMatching, QuantityMatching.EXACT);
        timerBatchSize = positiveOr(timerBatchSize, DEFAULT_BATCH_SIZE);
        expiryBatchSize = positiveOr(expiryBatchSize, DEFAULT_BATCH_SIZE);
        noDealerList = orElse(noDealerList, NoDealerList.EVERYONE);
        showSizeToDealers = orElse(showSizeToDealers, Boolean.TRUE);
        dealerFeedback = orElse(dealerFeedback, RfqDealerFeedback.TRADED_AWAY);
        quoteLife = orElse(quoteLife, RfqQuoteLife.PAST_CLOSE);
    }

    /// The settings before T-0361: a quote may stay good after quoting closes.
    ///
    /// @param enabledArg whether RFQ is enabled
    /// @param maxConcurrentRfqsArg max concurrent RFQ sessions; 0 or less means the default, 1024
    /// @param maxDealersArg max dealers per RFQ, at most 1,024 (T-0309: the most a best-execution record lists;
    /// @param quoteWindowArg quote window settings
    /// @param quoteTypeArg quote type settings
    /// @param quoteSelectionArg quote selection strategy settings
    /// @param anonymizationArg anonymization strategy settings
    /// @param executionModeArg execution mode: EXPLICIT (the default), the requester accepts a quote, or AUTO_BEST,
    /// @param selectionTimeoutSecondsArg selection timeout
    /// @param dealerFeedbackArg T-0314 (RQ-14): what losing dealers learn when an RFQ trades, the venue's level:
    /// @param quotePresentationArg T-0303: when requesters are shown the quotes, `LIVE` (the default, as each
    /// @param allowNegotiationArg T-0304 (Feature 011 Rule NEG-0): whether a requester may counter a quote
    /// @param negotiationTimeoutSecondsArg T-0304 (Feature 011 Rule NEG): seconds a counter may wait for the
    /// @param quantityMatchingArg T-0304 (Feature 011 Rule TE-4): how a quote's size is matched against the
    /// @param timerBatchSizeArg T-0304: the most RFQ timers (window, selection and quote expiries) the timer
    /// @param expiryBatchSizeArg T-0304: the most quote expiries (ValidUntilTime) the timer thread fires per
    /// @param noDealerListArg T-0352: what a QuoteRequest on an instrument that names no dealer list (nor
    /// @param showSizeToDealersArg T-0312 (RQ-12): whether the venue's RFQ invitations carry the size
    /// @param minQuoteSizeArg T-0358: the smallest size a quote may state and an acceptance take
    public RfqProperties(final boolean enabledArg,
                         final int maxConcurrentRfqsArg,
                         final int maxDealersArg,
                         final @Nullable QuoteWindow quoteWindowArg,
                         final @Nullable QuoteType quoteTypeArg,
                         final @Nullable QuoteSelection quoteSelectionArg,
                         final @Nullable Anonymization anonymizationArg,
                         final @Nullable ExecutionMode executionModeArg,
                         final int selectionTimeoutSecondsArg,
                         final @Nullable RfqDealerFeedback dealerFeedbackArg,
                         final @Nullable QuotePresentation quotePresentationArg,
                         final boolean allowNegotiationArg,
                         final int negotiationTimeoutSecondsArg,
                         final @Nullable QuantityMatching quantityMatchingArg,
                         final int timerBatchSizeArg,
                         final int expiryBatchSizeArg,
                         final @Nullable NoDealerList noDealerListArg,
                         final @Nullable Boolean showSizeToDealersArg,
                         final long minQuoteSizeArg) {
        this(enabledArg, maxConcurrentRfqsArg, maxDealersArg, quoteWindowArg, quoteTypeArg, quoteSelectionArg,
                anonymizationArg, executionModeArg, selectionTimeoutSecondsArg, dealerFeedbackArg,
                quotePresentationArg, allowNegotiationArg, negotiationTimeoutSecondsArg, quantityMatchingArg,
                timerBatchSizeArg, expiryBatchSizeArg, noDealerListArg, showSizeToDealersArg, minQuoteSizeArg,
                null);
    }

    /// The settings before T-0358: no minimum quote size.
    ///
    /// @param enabledArg whether RFQ is enabled
    /// @param maxConcurrentRfqsArg max concurrent RFQ sessions; 0 or less means the default, 1024
    /// @param maxDealersArg max dealers per RFQ, at most 1,024 (T-0309: the most a best-execution record lists;
    /// @param quoteWindowArg quote window settings
    /// @param quoteTypeArg quote type settings
    /// @param quoteSelectionArg quote selection strategy settings
    /// @param anonymizationArg anonymization strategy settings
    /// @param executionModeArg execution mode: EXPLICIT (the default), the requester accepts a quote, or AUTO_BEST,
    /// @param selectionTimeoutSecondsArg selection timeout
    /// @param dealerFeedbackArg T-0314 (RQ-14): what losing dealers learn when an RFQ trades, the venue's level:
    /// @param quotePresentationArg T-0303: when requesters are shown the quotes, `LIVE` (the default, as each
    /// @param allowNegotiationArg T-0304 (Feature 011 Rule NEG-0): whether a requester may counter a quote
    /// @param negotiationTimeoutSecondsArg T-0304 (Feature 011 Rule NEG): seconds a counter may wait for the
    /// @param quantityMatchingArg T-0304 (Feature 011 Rule TE-4): how a quote's size is matched against the
    /// @param timerBatchSizeArg T-0304: the most RFQ timers (window, selection and quote expiries) the timer
    /// @param expiryBatchSizeArg T-0304: the most quote expiries (ValidUntilTime) the timer thread fires per
    /// @param noDealerListArg T-0352: what a QuoteRequest on an instrument that names no dealer list (nor
    /// @param showSizeToDealersArg T-0312 (RQ-12): whether the venue's RFQ invitations carry the size
    public RfqProperties(final boolean enabledArg,
                         final int maxConcurrentRfqsArg,
                         final int maxDealersArg,
                         final @Nullable QuoteWindow quoteWindowArg,
                         final @Nullable QuoteType quoteTypeArg,
                         final @Nullable QuoteSelection quoteSelectionArg,
                         final @Nullable Anonymization anonymizationArg,
                         final @Nullable ExecutionMode executionModeArg,
                         final int selectionTimeoutSecondsArg,
                         final @Nullable RfqDealerFeedback dealerFeedbackArg,
                         final @Nullable QuotePresentation quotePresentationArg,
                         final boolean allowNegotiationArg,
                         final int negotiationTimeoutSecondsArg,
                         final @Nullable QuantityMatching quantityMatchingArg,
                         final int timerBatchSizeArg,
                         final int expiryBatchSizeArg,
                         final @Nullable NoDealerList noDealerListArg,
                         final @Nullable Boolean showSizeToDealersArg) {
        this(enabledArg, maxConcurrentRfqsArg, maxDealersArg, quoteWindowArg, quoteTypeArg, quoteSelectionArg,
                anonymizationArg, executionModeArg, selectionTimeoutSecondsArg, dealerFeedbackArg,
                quotePresentationArg, allowNegotiationArg, negotiationTimeoutSecondsArg, quantityMatchingArg,
                timerBatchSizeArg, expiryBatchSizeArg, noDealerListArg, showSizeToDealersArg, 0L);
    }

    /// The settings before T-0312: invitations carry the size.
    ///
    /// @param enabledArg whether RFQ is enabled
    /// @param maxConcurrentRfqsArg max concurrent RFQ sessions; 0 or less means the default, 1024
    /// @param maxDealersArg max dealers per RFQ, at most 1,024 (T-0309: the most a best-execution record lists;
    /// @param quoteWindowArg quote window settings
    /// @param quoteTypeArg quote type settings
    /// @param quoteSelectionArg quote selection strategy settings
    /// @param anonymizationArg anonymization strategy settings
    /// @param executionModeArg execution mode: EXPLICIT (the default), the requester accepts a quote, or AUTO_BEST,
    /// @param selectionTimeoutSecondsArg selection timeout
    /// @param dealerFeedbackArg T-0314 (RQ-14): what losing dealers learn when an RFQ trades, the venue's level:
    /// @param quotePresentationArg T-0303: when requesters are shown the quotes, `LIVE` (the default, as each
    /// @param allowNegotiationArg T-0304 (Feature 011 Rule NEG-0): whether a requester may counter a quote
    /// @param negotiationTimeoutSecondsArg T-0304 (Feature 011 Rule NEG): seconds a counter may wait for the
    /// @param quantityMatchingArg T-0304 (Feature 011 Rule TE-4): how a quote's size is matched against the
    /// @param timerBatchSizeArg T-0304: the most RFQ timers (window, selection and quote expiries) the timer
    /// @param expiryBatchSizeArg T-0304: the most quote expiries (ValidUntilTime) the timer thread fires per
    /// @param noDealerListArg T-0352: what a QuoteRequest on an instrument that names no dealer list (nor
    public RfqProperties(final boolean enabledArg,
                         final int maxConcurrentRfqsArg,
                         final int maxDealersArg,
                         final @Nullable QuoteWindow quoteWindowArg,
                         final @Nullable QuoteType quoteTypeArg,
                         final @Nullable QuoteSelection quoteSelectionArg,
                         final @Nullable Anonymization anonymizationArg,
                         final @Nullable ExecutionMode executionModeArg,
                         final int selectionTimeoutSecondsArg,
                         final @Nullable RfqDealerFeedback dealerFeedbackArg,
                         final @Nullable QuotePresentation quotePresentationArg,
                         final boolean allowNegotiationArg,
                         final int negotiationTimeoutSecondsArg,
                         final @Nullable QuantityMatching quantityMatchingArg,
                         final int timerBatchSizeArg,
                         final int expiryBatchSizeArg,
                         final @Nullable NoDealerList noDealerListArg) {
        this(enabledArg, maxConcurrentRfqsArg, maxDealersArg, quoteWindowArg, quoteTypeArg, quoteSelectionArg,
                anonymizationArg, executionModeArg, selectionTimeoutSecondsArg, dealerFeedbackArg,
                quotePresentationArg, allowNegotiationArg, negotiationTimeoutSecondsArg, quantityMatchingArg,
                timerBatchSizeArg, expiryBatchSizeArg, noDealerListArg, null);
    }

    /// The settings before T-0352: an instrument with no dealer list is quoted by every dealer.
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
    /// @param dealerFeedbackArg          what losing dealers learn; null for the default
    /// @param quotePresentationArg       when requesters are shown the quotes
    /// @param allowNegotiationArg        whether a requester may counter a quote
    /// @param negotiationTimeoutSecondsArg seconds a counter may wait for the dealer's answer
    /// @param quantityMatchingArg        how a quote's size is matched against the request
    /// @param timerBatchSizeArg          the most RFQ timers fired per tick
    /// @param expiryBatchSizeArg         the most quote expiries fired per tick
    public RfqProperties(final boolean enabledArg, final int maxConcurrentRfqsArg, final int maxDealersArg,
                         final @Nullable QuoteWindow quoteWindowArg, final @Nullable QuoteType quoteTypeArg,
                         final @Nullable QuoteSelection quoteSelectionArg,
                         final @Nullable Anonymization anonymizationArg,
                         final @Nullable ExecutionMode executionModeArg, final int selectionTimeoutSecondsArg,
                         final @Nullable RfqDealerFeedback dealerFeedbackArg,
                         final @Nullable QuotePresentation quotePresentationArg, final boolean allowNegotiationArg,
                         final int negotiationTimeoutSecondsArg,
                         final @Nullable QuantityMatching quantityMatchingArg, final int timerBatchSizeArg,
                         final int expiryBatchSizeArg) {
        this(enabledArg, maxConcurrentRfqsArg, maxDealersArg, quoteWindowArg, quoteTypeArg, quoteSelectionArg,
                anonymizationArg, executionModeArg, selectionTimeoutSecondsArg, dealerFeedbackArg,
                quotePresentationArg, allowNegotiationArg, negotiationTimeoutSecondsArg, quantityMatchingArg,
                timerBatchSizeArg, expiryBatchSizeArg, null);
    }

    /// The settings before T-0304: negotiation off, EXACT quantities, the default batch sizes.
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
    /// @param dealerFeedbackArg          what losing dealers learn; null for the default
    /// @param quotePresentationArg       when requesters are shown the quotes
    public RfqProperties(final boolean enabledArg, final int maxConcurrentRfqsArg, final int maxDealersArg,
                         final @Nullable QuoteWindow quoteWindowArg, final @Nullable QuoteType quoteTypeArg,
                         final @Nullable QuoteSelection quoteSelectionArg,
                         final @Nullable Anonymization anonymizationArg,
                         final @Nullable ExecutionMode executionModeArg, final int selectionTimeoutSecondsArg,
                         final @Nullable RfqDealerFeedback dealerFeedbackArg,
                         final @Nullable QuotePresentation quotePresentationArg) {
        this(enabledArg, maxConcurrentRfqsArg, maxDealersArg, quoteWindowArg, quoteTypeArg, quoteSelectionArg,
                anonymizationArg, executionModeArg, selectionTimeoutSecondsArg, dealerFeedbackArg,
                quotePresentationArg, false, 0, null, 0, 0);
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
    /// @param dealerFeedbackArg          what losing dealers learn; null for the default
    public RfqProperties(final boolean enabledArg, final int maxConcurrentRfqsArg, final int maxDealersArg,
                         final @Nullable QuoteWindow quoteWindowArg, final @Nullable QuoteType quoteTypeArg,
                         final @Nullable QuoteSelection quoteSelectionArg,
                         final @Nullable Anonymization anonymizationArg,
                         final @Nullable ExecutionMode executionModeArg, final int selectionTimeoutSecondsArg,
                         final @Nullable RfqDealerFeedback dealerFeedbackArg) {
        this(enabledArg, maxConcurrentRfqsArg, maxDealersArg, quoteWindowArg, quoteTypeArg, quoteSelectionArg,
                anonymizationArg, executionModeArg, selectionTimeoutSecondsArg, dealerFeedbackArg,
                (QuotePresentation) null);
    }

    /// T-0309: the quotes an RFQ's best-execution record lists: the larger of 64 and
    /// `market.rfq.max-dealers` unless set.
    ///
    /// @param maxDealers `market.rfq.max-dealers`
    /// @param configured `market.rfq.best-execution.max-quotes`, or 0 when unset
    /// @return the value
    public static int bestExecutionMaxQuotes(final int maxDealers, final int configured) {
        return configured > 0 ? configured : Math.max(DEFAULT_BEST_EXECUTION_MAX_QUOTES, maxDealers);
    }

    private static int positiveOr(final int value, final int fallback) {
        return value > 0 ? value : fallback;
    }

    private static <T> T orElse(final @Nullable T value, final T fallback) {
        return value != null ? value : fallback;
    }

    /// T-0352: what a QuoteRequest gets on an instrument that names no dealer list.
    public enum NoDealerList {
        /// Every dealer logged on is invited (other than the requester).
        EVERYONE,
        /// The request is refused: QuoteRequestReject 658=8, "No dealer list for this instrument".
        REJECT
    }

    /// T-0304 (Feature 011 Rule TE-4): how a quote's size is matched against the request.
    public enum QuantityMatching {
        /// The quote's size must equal the request's; the requested quantity trades.
        EXACT,
        /// Any size above 0; the quote's size trades.
        DEALER_QUANTITY,
        /// Any size above 0; the smaller of the quote's and the request's trades.
        MINIMUM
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
    /// @param timerSeconds timer duration in seconds; 0 or less means the default, 30 (T-0304: was 15)
    /// @param minDealers the MIN_DEALER window's threshold: quoting closes once this many dealers have
    ///        a tradeable quote (Feature 011 Rule W-2); 0 or less means the default, 2 (T-0304: was 1)
    public record QuoteWindow(
            WindowType defaultType,
            int timerSeconds,
            int minDealers
    ) {
        /// The default of `timer-seconds`.
        public static final int DEFAULT_TIMER_SECONDS = 30;
        /// The default of `min-dealers` (T-0304).
        public static final int DEFAULT_MIN_DEALERS = 2;

        /// Applies the defaults.
        public QuoteWindow {
            defaultType = defaultType != null ? defaultType : WindowType.TIMER;
            timerSeconds = timerSeconds > 0 ? timerSeconds : DEFAULT_TIMER_SECONDS;
            minDealers = minDealers > 0 ? minDealers : DEFAULT_MIN_DEALERS;
        }

        /// The block's settings when it is left out.
        ///
        /// @return the defaults
        public static QuoteWindow defaults() {
            return new QuoteWindow(WindowType.TIMER, DEFAULT_TIMER_SECONDS, DEFAULT_MIN_DEALERS);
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

    /// The venue's RFQ disclosure model and anonymous minimum (T-0313, Feature 011 "Disclosure models"):
    /// the venue tier of two group-able fields, which an instrument or its group may override.
    ///
    /// @param strategy   the disclosure model, `market.rfq.anonymization.strategy`: `FULL_DISCLOSURE`,
    ///                   `ANONYMOUS` or `POST_TRADE`; ANONYMOUS when left out
    /// @param minDealers the fewest dealer firms an anonymous request must reach,
    ///                   `market.rfq.anonymization.min-dealers`, from 1 to `market.rfq.max-dealers`; 1
    ///                   when left out (a value out of range is kept, for the start-up check to refuse)
    public record Anonymization(
            RfqDisclosure strategy,
            @DefaultValue("1") int minDealers
    ) {
        /// The default of `min-dealers`.
        public static final int DEFAULT_MIN_DEALERS = 1;

        /// Applies the default model. `@ConstructorBinding` is required because the record declares a
        /// convenience constructor; without it Spring binds nothing.
        @ConstructorBinding
        public Anonymization {
            strategy = strategy != null ? strategy : RfqDisclosure.ANONYMOUS;
        }

        /// The settings before T-0313: a model and the default minimum.
        ///
        /// @param strategyArg the disclosure model
        public Anonymization(final RfqDisclosure strategyArg) {
            this(strategyArg, DEFAULT_MIN_DEALERS);
        }

        /// The block's settings when it is left out.
        ///
        /// @return ANONYMOUS, with a minimum of 1
        public static Anonymization defaults() {
            return new Anonymization(RfqDisclosure.ANONYMOUS, DEFAULT_MIN_DEALERS);
        }
    }
}
