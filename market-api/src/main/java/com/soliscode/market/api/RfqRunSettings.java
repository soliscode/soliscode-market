/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// ADR 065 (T-0310): the venue settings an RFQ run decides by, carried in the run's start command
/// ([RfqCommandType#VENUE_RESTARTED], [RfqCommand#runSettings]), so that a replay applies each run's
/// settings from that run's start command. Codes are this record's constants.
///
/// @param restartMode `market.rfq.restart.open-rfqs`: [#RESTART_END] or [#RESTART_REBUILD]
/// @param maxConcurrentRfqs `market.rfq.max-concurrent-rfqs`, the registry's capacity
/// @param maxDealers `market.rfq.max-dealers`, the most dealers on one RFQ
/// @param maxPerRequesterInstrument `market.rfq.max-concurrent-rfqs-per-requester-instrument`, 0 for no limit
/// @param bestExecutionMaxQuotes the most quotes a best-execution record lists
///     (`market.rfq.best-execution.max-quotes`, resolved)
/// @param maxTimerSeconds `market.rfq.quote-window.max-timer-seconds`: the window's maximum, the cap on
///     a request's ExpireTime and on every RFQ timer
/// @param minWindowSeconds `market.rfq.quote-window.min-timer-seconds`: the window's minimum
/// @param quoteTimerHorizonMs the furthest ahead a quote's expiry timer is armed, milliseconds
/// @param selectionTimeoutSeconds `market.rfq.selection-timeout-seconds`, 0 for none
/// @param negotiationTimeoutSeconds `market.rfq.negotiation-timeout-seconds`, 0 for none
/// @param riskAnswerTimeoutMs `market.rfq.risk.answer-timeout`, milliseconds
/// @param allowNegotiation `market.rfq.allow-negotiation`
/// @param allowDealerQuoteUpdate `market.rfq.allow-dealer-quote-update`
/// @param quantityMatchingPolicy `market.rfq.quantity-matching`: [#QUANTITY_EXACT],
///     [#QUANTITY_DEALER_QUANTITY] or [#QUANTITY_MINIMUM]
/// @param executionMode `market.rfq.execution-mode`: [#EXECUTION_EXPLICIT] or [#EXECUTION_AUTO_BEST]
/// @param requireQuoteTypeSpecification `market.rfq.quote-type.require-dealer-specification`: a quote must
///     name its QuoteType
/// @param defaultQuoteType `market.rfq.quote-type.default`, a quote's QuoteType when it names none: 0
///     indicative, 1 tradeable
/// @param requestDefaultQuoteType `market.rfq.quote-type.request-default`, what a QuoteRequest without
///     QuoteType asks for: 0 indicative, 1 tradeable
/// @param selectionStrategy `market.rfq.quote-selection.strategy`: [#SELECTION_BEST_PRICE],
///     [#SELECTION_BEST_PRICE_AND_SIZE] or [#SELECTION_WEIGHTED]
/// @param priceWeight the WEIGHTED strategy's weight on price; 0 for another strategy
/// @param sizeWeight the WEIGHTED strategy's weight on size; 0 for another strategy
/// @param listRejectWholeList `market.rfq.list.*`: a list with an invalid line is refused whole
/// @param listWholeListInvitation `market.rfq.list.invitation` is WHOLE_LIST
/// @param listQuoteWindowSeconds a list's quote window, seconds; 0 for the single request's
/// @param listSelectionTimeoutSeconds a list's selection timeout, seconds; -1 for the single request's
/// @param rememberedRfqs how many RFQs back a disconnect's ended records and the clients' ids are kept
/// @param trackDealerSessions whether only dealers logged on are invited
/// @param dealerLimitAction `market.rfq.risk.dealer-limit-refusal`: [#DEALER_LIMIT_KEEP_QUOTE] or
///     [#DEALER_LIMIT_WITHDRAW_QUOTE]
public record RfqRunSettings(int restartMode, int maxConcurrentRfqs, int maxDealers, int maxPerRequesterInstrument,
                             int bestExecutionMaxQuotes, long maxTimerSeconds, long minWindowSeconds,
                             long quoteTimerHorizonMs, int selectionTimeoutSeconds, int negotiationTimeoutSeconds,
                             long riskAnswerTimeoutMs, boolean allowNegotiation, boolean allowDealerQuoteUpdate,
                             int quantityMatchingPolicy, int executionMode, boolean requireQuoteTypeSpecification,
                             int defaultQuoteType, int requestDefaultQuoteType, int selectionStrategy,
                             double priceWeight, double sizeWeight, boolean listRejectWholeList,
                             boolean listWholeListInvitation, int listQuoteWindowSeconds,
                             int listSelectionTimeoutSeconds, long rememberedRfqs, boolean trackDealerSessions,
                             int dealerLimitAction) {

    /// Under END, each RFQ open at the start ends, "Venue restarted".
    public static final int RESTART_END = 0;
    /// Under REBUILD, the RFQs open at the start go on.
    public static final int RESTART_REBUILD = 1;

    /// A quote's size must equal the request's.
    public static final int QUANTITY_EXACT = 0;
    /// The trade is for the dealer's size.
    public static final int QUANTITY_DEALER_QUANTITY = 1;
    /// The trade is for the smaller of the two.
    public static final int QUANTITY_MINIMUM = 2;

    /// The requester accepts a quote.
    public static final int EXECUTION_EXPLICIT = 0;
    /// The venue trades the best quote itself.
    public static final int EXECUTION_AUTO_BEST = 1;

    /// The best price wins.
    public static final int SELECTION_BEST_PRICE = 0;
    /// The best price wins, then the larger size.
    public static final int SELECTION_BEST_PRICE_AND_SIZE = 1;
    /// A weighted score of price and size wins.
    public static final int SELECTION_WEIGHTED = 2;

    /// A dealer's limit refusal leaves its quote live.
    public static final int DEALER_LIMIT_KEEP_QUOTE = 0;
    /// A dealer's limit refusal withdraws its quote.
    public static final int DEALER_LIMIT_WITHDRAW_QUOTE = 1;
}
