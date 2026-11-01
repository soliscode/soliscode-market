package com.soliscode.market.systemtest;

import java.time.Duration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;

/// Topology C port of [RfqSystemTest] (Feature 011): the same scenarios ([RfqScenarios]) with the
/// order-entry client requesting and ARTIOCCLIENT2 and ARTIOCCLIENT3 (Firm Beta) as MSFT's dealers.
/// The dealer clients are cached by the harness.
@Tag("system")
class TopologyCRfqSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Test
    void rfq_createRespondSelectExecute_happyPath() {
        RfqScenarios.happyPath(artioOrderEntryClient, additionalArtioOrderEntryClient("ARTIOCCLIENT2"), "MSFT",
                TIMEOUT);
    }

    @Test
    void rfq_cancellationByInitiator() {
        RfqScenarios.cancellationByInitiator(artioOrderEntryClient,
                additionalArtioOrderEntryClient("ARTIOCCLIENT2"), "MSFT", TIMEOUT);
    }

    @Test
    void rfq_timeoutWithNoResponses_expired() {
        RfqScenarios.timeoutWithNoResponses(artioOrderEntryClient,
                additionalArtioOrderEntryClient("ARTIOCCLIENT2"), "MSFT", TIMEOUT);
    }

    @Test
    void rfq_quoteAnonymization() {
        RfqScenarios.anonymization(artioOrderEntryClient, artioOrderEntryClient.senderCompId(),
                additionalArtioOrderEntryClient("ARTIOCCLIENT2"), "ARTIOCCLIENT2", "MSFT", TIMEOUT);
    }

    @Test
    void rfq_doneAwayResponse_handled() {
        RfqScenarios.doneAway(artioOrderEntryClient, additionalArtioOrderEntryClient("ARTIOCCLIENT2"),
                additionalArtioOrderEntryClient("ARTIOCCLIENT3"), "MSFT", TIMEOUT);
    }
}
