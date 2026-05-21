package com.soliscode.market.rfq;

import com.soliscode.market.api.RfqCommand;

/// Validates QuoteType (tag 537) on incoming Quote messages per QT-1.
///
/// If require-dealer-specification is true and QuoteType is absent,
/// returns -1 (rejection). If require-dealer-specification is false and
/// QuoteType is absent, applies the configured default.
///
/// Thread safety: NOT thread-safe. Called exclusively from the RFQ consumer thread.
public class QuoteTypeEnforcer {

    private final boolean requireSpecification;
    private final int defaultQuoteType; // 0=INDICATIVE, 1=TRADEABLE

    /// Creates an enforcer with the given policy.
    ///
    /// @param requireSpecificationArg if `true`, reject quotes missing QuoteType
    /// @param defaultQuoteTypeArg default value when absent and not required
    public QuoteTypeEnforcer(final boolean requireSpecificationArg, final int defaultQuoteTypeArg) {
        this.requireSpecification = requireSpecificationArg;
        this.defaultQuoteType = defaultQuoteTypeArg;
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
