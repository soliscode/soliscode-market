/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.RejectCause;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OePriceType;

/// What an order's prices mean, `PriceType (423)` (T-0482, Feature 040 §6.4 and Rule PT-1): the
/// order's `Price (44)` and `StopPx (99)` turned into the instrument's own prices, or the reason the
/// order is refused. The translator asks right after the instrument is resolved, so every later
/// check, the order's context, its command and its client block see only the venue's price, and
/// nothing of the type is kept.
///
/// An order without the field costs one branch and allocates nothing. Not thread-safe: one per
/// translator, read by its one thread straight after [#convert].
final class OrderPriceTypes {

    /// Par, at the venue's price scale: 100.
    static final long PAR = 100L * PriceScale.UNIT;

    private long price;
    private long stopPx;
    private long converted;
    private String refusal = "";
    private RejectCause cause = RejectCause.OTHER;

    /// Converts an order's prices, or says why it is refused.
    ///
    /// @param a the request
    /// @param basis its instrument's price basis, as the notional checks read it (T-0289)
    /// @param symbol the instrument's symbol, for the refusal text
    /// @param peggedNow whether the order a replace changes is pegged now (`false` for a new order)
    /// @return `true` when the order is refused, with [#refusal] and [#cause]; `false` when accepted,
    ///         with its prices in [#price] and [#stopPx]
    boolean convert(final OeNewOrderView a, final PriceBasis basis, final String symbol, final boolean peggedNow) {
        price = a.hasPrice() ? a.price() : 0L;
        stopPx = a.hasStopPx() ? a.stopPx() : 0L;
        if (!a.hasPriceType()) {
            return false;
        }
        OePriceType type = a.priceType();
        if (refusedType(a, type, basis == PriceBasis.PERCENT_OF_PAR, symbol)) {
            return true;
        }
        if (type != OePriceType.DISCOUNT && type != OePriceType.PREMIUM) {
            return false; // the instrument's own prices
        }
        if (peggedNow || a.orderType() == OeOrdType.PEGGED || a.hasPegPriceType()) {
            return refuse(RejectCause.UNSUPPORTED_PRICE_TYPE,
                    "PriceType (423) " + a.rawPriceType() + " is not supported on a pegged order");
        }
        return fromPar(a, type == OePriceType.DISCOUNT);
    }

    /// The order's limit and stop prices from a discount or a premium. A price of 0, sent so or empty, is not
    /// converted: the venue holds 0 as no price, so the order is refused as it would be without the type (a
    /// discount of 0 is sent as type 1 and 100).
    ///
    /// @return whether the order is refused
    private boolean fromPar(final OeNewOrderView a, final boolean discount) {
        if (a.hasPrice() && price != 0L) {
            if (fromPar(price, discount)) {
                return true;
            }
            price = converted;
        }
        if (a.hasStopPx() && stopPx != 0L) {
            if (fromPar(stopPx, discount)) {
                return true;
            }
            stopPx = converted;
        }
        return false;
    }

    /// A value the venue does not take, or one that does not fit the instrument's basis.
    ///
    /// @return whether the order is refused
    private boolean refusedType(final OeNewOrderView a, final OePriceType type, final boolean par,
            final String symbol) {
        if (type == OePriceType.UNKNOWN) {
            return refuse(RejectCause.UNSUPPORTED_PRICE_TYPE, readable(a.rawPriceType())
                    ? "Unsupported PriceType (423) value " + a.rawPriceType()
                    : "Invalid PriceType (423)");
        }
        boolean fits = par ? type != OePriceType.PER_UNIT : type == OePriceType.PER_UNIT;
        if (!fits) {
            return refuse(RejectCause.UNSUPPORTED_PRICE_TYPE, "PriceType (423) " + a.rawPriceType()
                    + " does not apply to " + symbol + ", priced " + (par ? "as a percentage of par" : "per unit"));
        }
        return false;
    }

    /// 100 − a discount or 100 + a premium, into [#converted].
    ///
    /// @return whether the order is refused
    private boolean fromPar(final long value, final boolean discount) {
        if (value < 0) {
            return refuse(RejectCause.VALIDATION_FAILED, discount
                    ? "PriceType (423) 4 needs a discount of 0 or more; send 5 for a premium"
                    : "PriceType (423) 5 needs a premium of 0 or more; send 4 for a discount");
        }
        if (discount) {
            converted = PAR - value;
            return converted <= 0 && refuse(RejectCause.VALIDATION_FAILED,
                    "Discount " + PriceScale.format(value) + " gives a price of " + PriceScale.format(converted));
        }
        if (value > Long.MAX_VALUE - PAR) {
            return refuse(RejectCause.EXCEEDS_LIMIT,
                    "Premium " + PriceScale.format(value) + " gives a price too large for the venue to hold");
        }
        converted = PAR + value;
        return false;
    }

    private boolean refuse(final RejectCause refusalCause, final String text) {
        cause = refusalCause;
        refusal = text;
        return true;
    }

    /// Whether a value as sent is one or two digits, so one a refusal can name.
    private static boolean readable(final CharSequence raw) {
        int n = raw.length();
        if (n < 1 || n > 2) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /// {@return the order's limit price, as the venue holds it, after an accepted [#convert]}
    long price() {
        return price;
    }

    /// {@return the order's stop price, as the venue holds it, after an accepted [#convert]}
    long stopPx() {
        return stopPx;
    }

    /// {@return the text of the last refusal}
    String refusal() {
        return refusal;
    }

    /// {@return the cause of the last refusal}
    RejectCause cause() {
        return cause;
    }
}
