/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import com.soliscode.market.api.RfqCommand;

/// Validates QuoteType (tag 537) on incoming Quote messages per QT-1.
///
/// If require-dealer-specification is true and QuoteType is absent,
/// returns -1 (rejection). If require-dealer-specification is false and
/// QuoteType is absent, applies the configured default.
///
/// T-0342: also gives the QuoteType a QuoteRequest asks for: the request's own, else the configured
/// request default (`market.rfq.quote-type.request-default`, TRADEABLE unless set).
///
/// Thread safety: NOT thread-safe. Called exclusively from the RFQ consumer thread.
public class QuoteTypeEnforcer {

    private boolean requireSpecification;
    private int defaultQuoteType; // 0=INDICATIVE, 1=TRADEABLE
    /// T-0342: what a QuoteRequest without QuoteType asks for: 0 indicative, 1 tradeable.
    private int requestDefaultQuoteType;

    /// Creates an enforcer with the given policy; a request without QuoteType asks for tradeable
    /// quotes.
    ///
    /// @param requireSpecificationArg if `true`, reject quotes missing QuoteType
    /// @param defaultQuoteTypeArg default value when absent and not required
    public QuoteTypeEnforcer(final boolean requireSpecificationArg, final int defaultQuoteTypeArg) {
        this(requireSpecificationArg, defaultQuoteTypeArg, 1);
    }

    /// Creates an enforcer with the given policy.
    ///
    /// @param requireSpecificationArg if `true`, reject quotes missing QuoteType
    /// @param defaultQuoteTypeArg default value when absent and not required
    /// @param requestDefaultQuoteTypeArg what a QuoteRequest without QuoteType asks for: 0
    ///     indicative, 1 tradeable
    public QuoteTypeEnforcer(final boolean requireSpecificationArg, final int defaultQuoteTypeArg,
                             final int requestDefaultQuoteTypeArg) {
        this.requireSpecification = requireSpecificationArg;
        this.defaultQuoteType = defaultQuoteTypeArg;
        this.requestDefaultQuoteType = requestDefaultQuoteTypeArg == 0 ? 0 : 1;
    }

    /// ADR 065 (T-0310): sets the quote type rules for the run, from the start command's settings; on the
    /// RFQ consumer thread only.
    ///
    /// @param requireSpecificationArg whether a quote must name its QuoteType
    /// @param defaultQuoteTypeArg a quote's QuoteType when it names none: 0 indicative, 1 tradeable
    /// @param requestDefaultQuoteTypeArg what a QuoteRequest without QuoteType asks for: 0 or 1
    public void configure(final boolean requireSpecificationArg, final int defaultQuoteTypeArg,
                          final int requestDefaultQuoteTypeArg) {
        this.requireSpecification = requireSpecificationArg;
        this.defaultQuoteType = defaultQuoteTypeArg;
        this.requestDefaultQuoteType = requestDefaultQuoteTypeArg == 0 ? 0 : 1;
    }

    /// ADR 065: whether a quote must name its QuoteType.
    ///
    /// @return `true` when required
    public boolean requiresSpecification() {
        return requireSpecification;
    }

    /// ADR 065: a quote's QuoteType when it names none: 0 indicative, 1 tradeable.
    ///
    /// @return the QuoteType
    public int defaultQuoteType() {
        return defaultQuoteType;
    }

    /// ADR 065: what a QuoteRequest without QuoteType asks for: 0 indicative, 1 tradeable.
    ///
    /// @return the QuoteType
    public int requestDefaultQuoteType() {
        return requestDefaultQuoteType;
    }

    /// T-0342: the QuoteType a QuoteRequest asks for: 0 when it lets dealers send indicative quotes
    /// as well, 1 when it asks for tradeable ones only.
    ///
    /// @param request the QuoteRequest command
    /// @return 0 or 1
    public int requestedQuoteType(final RfqCommand request) {
        int raw = extractQuoteType(request);
        if (raw < 0) {
            return requestDefaultQuoteType;
        }
        return raw == 0 ? 0 : 1;
    }

    /// Enforces QuoteType policy.
    ///
    /// @param command the inbound RFQ command
    /// @return the effective QuoteType (0 or 1), or -1 if rejected
    public int enforceQuoteType(final RfqCommand command) {
        int quoteType = extractQuoteType(command);
        if (quoteType < 0) {
            if (requireSpecification) {
                return -1;
            }
            return defaultQuoteType;
        }
        return quoteType;
    }

    private int extractQuoteType(final RfqCommand command) {
        int raw = command.quoteType(); // reads uint8 from RfqCommand
        if (raw == 0xFF) {
            return -1; // 255 = absent from FIX message
        }
        return raw;
    }
}
