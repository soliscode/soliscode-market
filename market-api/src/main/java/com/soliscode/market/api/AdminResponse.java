/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// A response from a target market process to the admin layer.
///
/// Returned synchronously by AdminCommandHandler.handle().
public interface AdminResponse {

    /// Status per `AdminResponseStatus` wire values: 0=OK, 1=Error, etc.
    ///
    /// @return the status wire value
    int status();

    /// Correlation ID matching the originating `AdminCommand.correlationId()`.
    ///
    /// @return the correlation ID
    long correlationId();

    /// Sequence number assigned by the sequencer for state-mutating commands; 0 for queries.
    ///
    /// @return the sequence number, or 0 for queries
    long sequenceNumber();

    /// Payload string up to 256 bytes; contains JSON or human-readable detail.
    /// Empty string if no payload.
    ///
    /// @return the payload string, possibly empty
    String payload();
}
