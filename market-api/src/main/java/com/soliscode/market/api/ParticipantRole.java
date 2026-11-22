/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// RFQ role for DealerRouter eligibility.
public enum ParticipantRole {
    /// Participant may only send RFQ requests.
    REQUESTER,
    /// Participant may only respond to RFQ requests as a dealer.
    DEALER,
    /// Participant may act as both requester and dealer.
    BOTH
}
