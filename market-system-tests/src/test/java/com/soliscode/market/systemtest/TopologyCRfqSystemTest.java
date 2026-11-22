/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("rfq create respond select execute happy path")
    void rfqCreateRespondSelectExecuteHappyPath() {
        RfqScenarios.happyPath(artioOrderEntryClient, additionalArtioOrderEntryClient("ARTIOCCLIENT2"), "MSFT",
                TIMEOUT);
    }

    @Test
    @DisplayName("rfq cancellation by initiator")
    void rfqCancellationByInitiator() {
        RfqScenarios.cancellationByInitiator(artioOrderEntryClient,
                additionalArtioOrderEntryClient("ARTIOCCLIENT2"), "MSFT", TIMEOUT);
    }

    @Test
    @DisplayName("rfq timeout with no responses expired")
    void rfqTimeoutWithNoResponsesExpired() {
        RfqScenarios.timeoutWithNoResponses(artioOrderEntryClient,
                additionalArtioOrderEntryClient("ARTIOCCLIENT2"), "MSFT", TIMEOUT);
    }

    @Test
    @DisplayName("rfq quote anonymization")
    void rfqQuoteAnonymization() {
        RfqScenarios.anonymization(artioOrderEntryClient, artioOrderEntryClient.senderCompId(),
                additionalArtioOrderEntryClient("ARTIOCCLIENT2"), "ARTIOCCLIENT2", "MSFT", TIMEOUT);
    }

    @Test
    @DisplayName("rfq done away response handled")
    void rfqDoneAwayResponseHandled() {
        RfqScenarios.doneAway(artioOrderEntryClient, additionalArtioOrderEntryClient("ARTIOCCLIENT2"),
                additionalArtioOrderEntryClient("ARTIOCCLIENT3"), "MSFT", TIMEOUT);
    }
}
