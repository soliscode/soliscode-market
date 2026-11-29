/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// Read-only, dialect-agnostic view of a decoded `OrderMassCancelRequest (35=q)`
/// (F-040 / ADR-036). A dialect that does not support mass cancel (e.g. FIX 4.2)
/// simply omits `q` from its [OeCapabilities] inbound set.
public interface OeMassCancelView {

    /// Returns `ClOrdID (11)` of the mass-cancel request.
    ///
    /// @return `ClOrdID (11)` of the mass-cancel request
    CharSequence clOrdId();

    /// Returns `MassCancelRequestType (530)` (e.g. `1`=instrument, `7`=session).
    ///
    /// @return `MassCancelRequestType (530)` (e.g. `1`=instrument, `7`=session)
    char massCancelRequestType();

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
    default CharSequence securityId() {
        return "";
    }

    /// Feature 041: `SecurityIDSource (22)`, the scheme `SecurityID` belongs to; empty when absent.
    ///
    /// @return the source's FIX value, or empty
    default CharSequence securityIdSource() {
        return "";
    }
}
