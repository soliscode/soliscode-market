/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.builder;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;

/// Artio-native fluent builder for FIX 4.4 `NewOrderSingle (35=D)` messages.
///
/// API-compatible with {@code NewOrderSingleBuilder} (the QFJ-backed sibling) so the
/// 106 system-test call sites that build a NOS can migrate via a class rename:
/// `NewOrderSingleBuilder.create()...build()` → `ArtioNewOrderSingleBuilder
/// .create()...build()`. The QFJ version produced `QuickFIX/J fix44.NewOrderSingle`;
/// this one produces an Artio `NewOrderSingleEncoder` that
/// [com.soliscode.market.test.fix.ArtioFixTestClient#send(uk.co.real_logic.artio.builder.Encoder)]
/// publishes directly via `Session.trySend(Encoder)` — no `QuickFIX/J Message`
/// round-trip. This is the outbound half of T-0131's test-harness migration off
/// `QuickFIX/J *`; the inbound half is the existing
/// [com.soliscode.market.test.fix.FixView] adapter.
///
/// **Numeric encoding.** Artio's `NewOrderSingleEncoder` exposes
/// `(long mantissa, int scale)` overloads for `orderQty` / `price` / `stopPx`;
/// this builder accepts `BigDecimal` (matching the QFJ-side ergonomics) and
/// converts via `unscaledValue().longValueExact()` + `scale()`. Callers that
/// supply a string go through `new BigDecimal(value)` — same shape as the QFJ
/// sibling.
///
/// **`TransactTime`.** FIX wire format is `YYYYMMDD-HH:MM:SS.SSS` (UTC). When
/// the caller does not supply one the builder stamps `LocalDateTime.now(UTC)`.
public final class ArtioNewOrderSingleBuilder {

    private static final DateTimeFormatter UTC_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");

    private String clOrdId = "";
    private String symbol = "";
    private char side;
    private char orderType;
    private BigDecimal quantity = BigDecimal.ZERO;
    private @Nullable BigDecimal price;
    private @Nullable BigDecimal stopPx;
    private char timeInForce = '0'; // Day
    private @Nullable LocalDateTime transactTime;
    private @Nullable String execInst;
    private @Nullable String account;
    private int minQty = -1;
    private char handlInst = '\0';
    private int maxFloor = -1;
    private int pegPriceType = -1;
    private @Nullable String expireDate;
    private @Nullable String expireTime;

    private ArtioNewOrderSingleBuilder() { }

    /// {@return a new builder}
    public static ArtioNewOrderSingleBuilder create() {
        return new ArtioNewOrderSingleBuilder();
    }

    /// Sets the `ClOrdID` (tag 11).
    ///
    /// @param value the client order ID
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder clOrdId(final String value) {
        this.clOrdId = value;
        return this;
    }

    /// Sets the `Symbol` (tag 55).
    ///
    /// @param value the instrument symbol
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder symbol(final String value) {
        this.symbol = value;
        return this;
    }

    /// Sets the `Side` (tag 54).
    ///
    /// @param value the order side character
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder side(final char value) {
        this.side = value;
        return this;
    }

    /// Sets the `OrdType` (tag 40).
    ///
    /// @param value the order type character
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder orderType(final char value) {
        this.orderType = value;
        return this;
    }

    /// Sets the `OrderQty` (tag 38).
    ///
    /// @param value the order quantity
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder quantity(final BigDecimal value) {
        this.quantity = value;
        return this;
    }

    /// Sets the `OrderQty` (tag 38) from a decimal string.
    ///
    /// @param value the order quantity as a decimal string
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder quantity(final String value) {
        this.quantity = new BigDecimal(value);
        return this;
    }

    /// Sets the `Price` (tag 44).
    ///
    /// @param value the limit price
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder price(final BigDecimal value) {
        this.price = value;
        return this;
    }

    /// Sets the `Price` (tag 44) from a decimal string.
    ///
    /// @param value the limit price as a decimal string
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder price(final String value) {
        this.price = new BigDecimal(value);
        return this;
    }

    /// Sets the `StopPx` (tag 99).
    ///
    /// @param value the stop price
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder stopPx(final BigDecimal value) {
        this.stopPx = value;
        return this;
    }

    /// Sets the `TimeInForce` (tag 59).
    ///
    /// @param value the time-in-force character
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder timeInForce(final char value) {
        this.timeInForce = value;
        return this;
    }

    /// Sets the `TransactTime` (tag 60). UTC.
    ///
    /// @param value the transaction time
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder transactTime(final LocalDateTime value) {
        this.transactTime = value;
        return this;
    }

    /// Sets the `ExpireDate` (tag 432) of a good-till-date order (T-0230).
    ///
    /// @param value the date, `YYYYMMDD`
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder expireDate(final String value) {
        this.expireDate = value;
        return this;
    }

    /// Sets the `ExpireTime` (tag 126) of a good-till-date order (T-0230).
    ///
    /// @param value the UTC timestamp, `YYYYMMDD-HH:MM:SS`
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder expireTime(final String value) {
        this.expireTime = value;
        return this;
    }

    /// Sets the `ExecInst` (tag 18) — space-delimited list of single-character flags.
    ///
    /// @param value the FIX `ExecInst` wire string
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder execInst(final String value) {
        this.execInst = value;
        return this;
    }

    /// Sets the `Account` (tag 1) — used by self-match-prevention and
    /// account-keyed routing rules.
    ///
    /// @param value the account identifier
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder account(final String value) {
        this.account = value;
        return this;
    }

    /// Sets the `MinQty` (tag 110) — minimum fill quantity per execution. A
    /// negative value (the default) leaves the tag unset on the wire.
    ///
    /// @param value the minimum fill quantity
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder minQty(final int value) {
        this.minQty = value;
        return this;
    }

    /// Sets the `HandlInst` (tag 21) — order-handling instruction. The
    /// default `'\0'` leaves the tag unset on the wire; the venue's
    /// FIX translator treats absence as the standard `1` (Automated /
    /// Private no broker intervention).
    ///
    /// @param value the FIX `HandlInst` enum value (e.g. `'1'`, `'2'`, `'3'`)
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder handlInst(final char value) {
        this.handlInst = value;
        return this;
    }

    /// Sets the `MaxFloor` (tag 210) — iceberg display quantity. A
    /// negative value (the default) leaves the tag unset on the wire.
    ///
    /// @param value the visible slice quantity
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder maxFloor(final int value) {
        this.maxFloor = value;
        return this;
    }

    /// Sets the `PegPriceType` (tag 1094) — FIX 5.0 peg-pricing
    /// enumeration the venue uses to drive peg placement. The dialect's
    /// dictionary exposes it as a top-level field on NewOrderSingle so
    /// the generated encoder writes it via a typed setter; the venue's
    /// tag scanner (`ArtioFixDecoders`) reads it by tag number regardless
    /// of position. A negative value (the default) leaves the tag unset
    /// on the wire — non-peg orders.
    ///
    /// @param value the FIX `PegPriceType` enum value
    /// @return this builder for chaining
    public ArtioNewOrderSingleBuilder pegPriceType(final int value) {
        this.pegPriceType = value;
        return this;
    }

    /// Builds the Artio `NewOrderSingleEncoder` ready for
    /// `Session.trySend(Encoder)`. Numeric fields are encoded via the
    /// `(mantissa, scale)` overload so `BigDecimal` precision survives intact.
    ///
    /// @return an Artio encoder populated with the configured fields
    public NewOrderSingleEncoder build() {
        final NewOrderSingleEncoder nos = new NewOrderSingleEncoder();
        nos.clOrdID(clOrdId);
        nos.instrument().symbol(symbol);
        nos.side(side);
        nos.ordType(orderType);
        // OrderQty is in the FIX 4.4 OrderQtyData component.
        nos.orderQtyData().orderQty(quantity.unscaledValue().longValueExact(), quantity.scale());
        nos.timeInForce(timeInForce);

        setPrices(nos);
        setInstructions(nos);
        setExpiry(nos);

        final LocalDateTime tt = transactTime != null
                ? transactTime
                : LocalDateTime.now(ZoneOffset.UTC);
        nos.transactTime(UTC_TIMESTAMP.format(tt).getBytes(StandardCharsets.US_ASCII));

        return nos;
    }

    private void setPrices(final NewOrderSingleEncoder nos) {
        if (price != null) {
            nos.price(price.unscaledValue().longValueExact(), price.scale());
        }
        if (stopPx != null) {
            nos.stopPx(stopPx.unscaledValue().longValueExact(), stopPx.scale());
        }
        if (pegPriceType >= 0) {
            nos.pegPriceType(pegPriceType);
        }
    }

    private void setInstructions(final NewOrderSingleEncoder nos) {
        if (execInst != null) {
            nos.execInst(execInst);
        }
        if (account != null) {
            nos.account(account);
        }
        if (minQty >= 0) {
            nos.minQty(minQty, 0);
        }
        if (handlInst != '\0') {
            nos.handlInst(handlInst);
        }
        if (maxFloor >= 0) {
            nos.maxFloor(maxFloor, 0);
        }
    }

    private void setExpiry(final NewOrderSingleEncoder nos) {
        if (expireDate != null) {
            nos.expireDate(expireDate.getBytes(StandardCharsets.US_ASCII));
        }
        if (expireTime != null) {
            nos.expireTime(expireTime.getBytes(StandardCharsets.US_ASCII));
        }
    }
}
