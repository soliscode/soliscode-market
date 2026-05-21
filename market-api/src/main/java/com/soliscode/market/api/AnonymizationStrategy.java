package com.soliscode.market.api;

/// Controls whether and when dealer identities are disclosed to the requester.
///
/// Thread safety: single-threaded access within the RFQ consumer thread.
public interface AnonymizationStrategy {

    /// Returns the identifier to present to the requester for the given dealer.
    ///
    /// In full-disclosure mode, returns the dealer's session identity.
    /// In anonymous mode, returns an opaque identifier. In post-trade mode,
    /// returns an opaque identifier during quote presentation; the real
    /// identity is disclosed only after trade execution.
    ///
    /// @param dealerSessionId the dealer's real session identity
    /// @param quoteId the quote identity (used as the opaque key)
    ///
    /// @return the identifier to present to the requester
    int anonymize(int dealerSessionId, long quoteId);

    /// Returns whether the real dealer identity should be disclosed at this stage.
    ///
    /// @param stage the current RFQ lifecycle stage
    ///
    /// @return `true` if real identities should be disclosed
    boolean shouldDisclose(RfqStage stage);
}
