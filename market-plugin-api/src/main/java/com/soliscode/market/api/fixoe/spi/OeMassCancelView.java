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

    /// Returns `Side (54)`, parsed once: only the orders on that side are cancelled, or those on both
    /// when it is absent. A field that is in the message is never absent, whatever its value.
    ///
    /// @return `Side (54)`: absent, a side, or invalid
    OeMassCancelSide side();

    /// Returns the one thing the dialect finds wrong with the request. Its
    /// `MassCancelRequestType (530)` comes first when it is missing or too long, because no report
    /// can be written without it. Then comes a malformed or a repeated field, if the dialect refuses
    /// it, then an unsupported field or side, then a field that names the instrument and is empty or
    /// too long, then an unsupported type.
    ///
    /// [#symbol], [#securityId] and [#securityIdSource] give the whole value that was sent, or this
    /// refuses the request. One that was cut short could name another instrument, whose orders would
    /// be cancelled, and the platform cannot tell.
    ///
    /// So that a request never cancels more than the client asked for, this MUST also refuse:
    ///
    /// - a `Symbol`, `SecurityID` or `SecurityIDSource` that was sent empty, because the platform
    ///   cannot tell it from one that is absent;
    /// - any field that the dialect's FIX version defines for the message, that narrows the request
    ///   and that this view has no accessor for, such as `TradingSessionID (336)`. On type 7 these
    ///   include the `Instrument` fields other than those three.
    ///
    /// A field that the dialect cannot read must not hide those after it: the dialect reads on to
    /// the end of the message, or refuses the request.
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
