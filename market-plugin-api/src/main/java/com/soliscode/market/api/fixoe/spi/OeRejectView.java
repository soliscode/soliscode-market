/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// Read-only, dialect-agnostic source view of a `BusinessMessageReject (35=j)`
/// (F-040 / ADR-036). Used for an inbound application message the bound dialect
/// cannot process (Rule DEC-4) — e.g. an unsupported message type.
public interface OeRejectView {

    /// Returns the referenced inbound `MsgType (372)`.
    ///
    /// @return the referenced inbound `MsgType (372)`
    CharSequence refMsgType();

    /// Returns `BusinessRejectReason (380)` code.
    ///
    /// @return `BusinessRejectReason (380)` code
    int businessRejectReason();

    /// Returns whether a referenced `BusinessRejectRefID (379)` applies.
    ///
    /// @return whether a referenced `BusinessRejectRefID (379)` applies
    boolean hasRefId();

    /// Returns `BusinessRejectRefID (379)` (empty if absent).
    ///
    /// @return `BusinessRejectRefID (379)` (empty if absent)
    CharSequence refId();

    /// Returns `Text (58)` (empty if absent).
    ///
    /// @return `Text (58)` (empty if absent)
    CharSequence text();

    /// Returns whether a `Text (58)` applies.
    ///
    /// @return whether a `Text (58)` applies
    boolean hasText();

    /// Returns whether a `RefSeqNum (45)` applies.
    ///
    /// @return whether a `RefSeqNum (45)` applies
    boolean hasRefSeqNum();

    /// Returns `RefSeqNum (45)`: the rejected message's `MsgSeqNum`.
    ///
    /// @return `RefSeqNum (45)` (0 if absent)
    int refSeqNum();
}
