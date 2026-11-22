/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.builder;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.artiogen.builder.OrderMassCancelRequestEncoder;

/// Artio-native fluent builder for FIX 4.4 `OrderMassCancelRequest (35=q)`
/// messages covering the minimum field set used by the system-test suite:
/// `ClOrdID (11)`, `MassCancelRequestType (530)`, optional `Symbol (55)`
/// (per-security scope, type `'1'`) and optional `Side (54)`.
///
/// T-0131 — outbound half of the MassCancel test-harness Artio migration.
/// API-compatible with the QFJ-shape so the standalone MassCancel system
/// tests (`MassCancelConfirmedSystemTest`, `MassCancelDispatchedSystemTest`)
/// can switch over via a class rename.
public final class ArtioOrderMassCancelRequestBuilder {

    private static final DateTimeFormatter UTC_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");

    private String clOrdId = "";
    private char massCancelRequestType;
    private @Nullable String symbol;
    private char side;

    private ArtioOrderMassCancelRequestBuilder() { }

    /// Creates a fresh builder.
    /// @return a new builder
    public static ArtioOrderMassCancelRequestBuilder create() {
        return new ArtioOrderMassCancelRequestBuilder();
    }

    /// `ClOrdID (11)` — caller-supplied identifier for the mass-cancel request.
    /// Echoed back on the `OrderMassCancelReport (35=r)` summary.
    /// @param value the ClOrdID
    /// @return this builder
    public ArtioOrderMassCancelRequestBuilder clOrdId(final String value) {
        this.clOrdId = value;
        return this;
    }

    /// `MassCancelRequestType (530)`. Common values:
    ///   - `'1'` Cancel orders for a security (with `Symbol`)
    ///   - `'7'` Cancel all orders (CancelAll scope)
    /// @param value the type
    /// @return this builder
    public ArtioOrderMassCancelRequestBuilder massCancelRequestType(final char value) {
        this.massCancelRequestType = value;
        return this;
    }

    /// `Symbol (55)` — required when `MassCancelRequestType` is per-security.
    /// @param value the symbol
    /// @return this builder
    public ArtioOrderMassCancelRequestBuilder symbol(final String value) {
        this.symbol = value;
        return this;
    }

    /// `Side (54)` — optional in FIX 4.4 (Artio's strict encoder requires it).
    /// @param value FIX side char (`'1'` Buy, `'2'` Sell)
    /// @return this builder
    public ArtioOrderMassCancelRequestBuilder side(final char value) {
        this.side = value;
        return this;
    }

    /// Builds the Artio `OrderMassCancelRequestEncoder`.
    /// @return the populated encoder
    public OrderMassCancelRequestEncoder build() {
        OrderMassCancelRequestEncoder encoder = new OrderMassCancelRequestEncoder();
        encoder.clOrdID(clOrdId);
        encoder.massCancelRequestType(massCancelRequestType);
        if (symbol != null) {
            encoder.instrument().symbol(symbol);
        }
        // Side is technically required on the wire; default to Buy if not set
        // so the strict encoder doesn't refuse to emit.
        encoder.side(side != 0 ? side : '1');
        // TransactTime (60) is required by FIX 4.4. Stamp now-UTC so the
        // strict encoder accepts the message; the venue's translateMassCancel
        // path ignores the value.
        encoder.transactTime(UTC_TIMESTAMP.format(LocalDateTime.now(ZoneOffset.UTC))
                .getBytes(StandardCharsets.US_ASCII));
        return encoder;
    }
}
