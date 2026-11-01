package com.soliscode.market.systemtest;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;

/// Feature 011's six end-to-end scenarios over the FIX wire, Topology A ([RfqScenarios]; the
/// min-dealer scenario is [RfqMinDealerWindowSystemTest]). The order-entry client requests;
/// ARTIOCLIENT2 and ARTIOCLIENT3 are MSFT's dealers.
///
/// T-0305 (RQ-5): each checks message content, and none is disabled. The done-away scenario used
/// to be `@Disabled` here (T-0131, T-0136): a dealer's next session received notices meant for its
/// previous one (#298), which the RFQ response poller no longer keeps.
class RfqSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Test
    void rfq_createRespondSelectExecute_happyPath() {
        RfqScenarios.happyPath(artioOrderEntryClient, additionalArtioOrderEntryClient("ARTIOCLIENT2"), "MSFT",
                TIMEOUT);
    }

    @Test
    void rfq_cancellationByInitiator() {
        RfqScenarios.cancellationByInitiator(artioOrderEntryClient, additionalArtioOrderEntryClient("ARTIOCLIENT2"),
                "MSFT", TIMEOUT);
    }

    @Test
    void rfq_timeoutWithNoResponses_expired() {
        RfqScenarios.timeoutWithNoResponses(artioOrderEntryClient, additionalArtioOrderEntryClient("ARTIOCLIENT2"),
                "MSFT", TIMEOUT);
    }

    /// AC-RFQ-31: under ANONYMOUS neither side is named to the other.
    @Test
    void rfq_quoteAnonymization() {
        RfqScenarios.anonymization(artioOrderEntryClient, artioOrderEntryClient.senderCompId(),
                additionalArtioOrderEntryClient("ARTIOCLIENT2"), "ARTIOCLIENT2", "MSFT", TIMEOUT);
    }

    /// AC-RFQ-58: Topology A has `selection-timeout-seconds: 0`; quoting closes after 2 s, and the
    /// requester accepts 13 s after it is shown the quote, past the 10 s the setting was once
    /// documented to default to.
    @Test
    void rfq_withNoSelectionTimeout_theRequesterMayHoldTheQuotes() {
        RfqScenarios.noSelectionTimeout(artioOrderEntryClient, additionalArtioOrderEntryClient("ARTIOCLIENT2"),
                "MSFT", Duration.ofSeconds(13), TIMEOUT);
    }

    /// AC-RFQ-36, AC-RFQ-38: with `done-away-notification=true` the other dealer is told it was done
    /// away (QuoteResponse 694=5, ADR 047); the winner only gets its fill.
    @Test
    void rfq_doneAwayResponse_handled() {
        RfqScenarios.doneAway(artioOrderEntryClient, additionalArtioOrderEntryClient("ARTIOCLIENT2"),
                additionalArtioOrderEntryClient("ARTIOCLIENT3"), "MSFT", TIMEOUT);
    }
}
