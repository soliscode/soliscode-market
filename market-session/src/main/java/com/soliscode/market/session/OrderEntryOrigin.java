/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// The configured session an order-entry request came on, as the order-entry core needs it
/// (Feature 042 design §4.1, tech design decision 7). One per established connection, reused for
/// each of its requests.
///
/// @param sessionId the venue-internal session id, the one order ids carry
/// @param firmId the session's firm
/// @param participantCompId the participant's CompID (the session's client CompID)
/// @param sink the session's sink, for the reports the core sends itself (a mass cancel's)
public record OrderEntryOrigin(int sessionId, int firmId, String participantCompId, OrderEntrySink sink) {
}
