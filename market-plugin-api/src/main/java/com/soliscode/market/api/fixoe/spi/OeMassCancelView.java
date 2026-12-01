/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import org.jspecify.annotations.Nullable;

/// Read-only, dialect-agnostic view of a decoded `OrderMassCancelRequest (35=q)`
/// (F-040 / ADR-036). A dialect that does not support mass cancel (e.g. FIX 4.2)
/// simply omits `q` from its [OeCapabilities] inbound set.
public interface OeMassCancelView {

    /// Returns `ClOrdID (11)` of the mass-cancel request.
    ///
    /// @return `ClOrdID (11)` of the mass-cancel request
    CharSequence clOrdId();

    /// Returns `MassCancelRequestType (530)` (e.g. `1`=instrument, `7`=session), parsed once.
    ///
    /// @return `MassCancelRequestType (530)`: missing, its one character, or too long
    OeMassCancelRequestType massCancelRequestType();

    /// Returns the one thing the dialect finds wrong with the request. Its
    /// `MassCancelRequestType (530)` comes first when it is missing or too long, because no report
    /// can be written without it, then an unsupported field, then an unsupported type.
    ///
    /// @return the problem, or `null` for none
    @Nullable OeRequestProblem problem();

    /// Returns whether a `Symbol (55)` was present (instrument-scoped cancel).
    ///
    /// @return whether a `Symbol (55)` was present (instrument-scoped cancel)
    boolean hasSymbol();

    /// Returns `Symbol (55)` (empty if session-scoped).
    ///
    /// @return `Symbol (55)` (empty if session-scoped)
    CharSequence symbol();

    /// Feature 041: `SecurityID (48)`, an alternative to `Symbol (55)`; empty when absent.
    ///
    /// @return the security id, or empty
    CharSequence securityId();

    /// Feature 041: `SecurityIDSource (22)`, the scheme `SecurityID` belongs to; empty when absent.
    ///
    /// @return the source's FIX value, or empty
    CharSequence securityIdSource();
}
