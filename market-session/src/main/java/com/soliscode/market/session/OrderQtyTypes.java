/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeQtyType;
import com.soliscode.market.session.fixoe.plugins.ContractMultiplierField;
import com.soliscode.market.session.fixoe.plugins.QtyTypeField;

/// What an order's quantities count, `QtyType (854)` (T-0483, Feature 040 §6.5 and Rule QT-1): the
/// order taken with its quantities as sent, or the reason it is refused. The venue's quantity counts
/// contracts. Contracts (1) are taken on every instrument, and units (0) where the instrument's contract
/// multiplier is 1, where a unit is a contract; every other value is refused. A `ContractMultiplier (231)`
/// other than the instrument's multiplier is refused too, with or without 854: a contract of another size
/// is another instrument. Nothing is converted and nothing of the type is kept.
///
/// An order without the field costs one branch and allocates nothing. Not thread-safe: one per
/// translator, read by its one thread straight after [#refused].
final class OrderQtyTypes {

    private String refusal = "";

    /// Returns whether an order has a `QtyType (854)` or a `ContractMultiplier (231)`, so that an order with
    /// neither costs no multiplier lookup.
    ///
    /// @param a the request
    /// @return whether either field is present
    static boolean present(final OeNewOrderView a) {
        return a.hasQtyType() || a.hasContractMultiplier();
    }

    /// Says whether an order is refused for its `QtyType (854)` or its `ContractMultiplier (231)`.
    ///
    /// @param a the request
    /// @param multiplier its instrument's contract multiplier, as the notional checks read it (T-0289)
    /// @param symbol the instrument's symbol, for the refusal text
    /// @return `true` when the order is refused, with [#refusal]; its cause is always
    ///         `RejectCause.UNSUPPORTED_QTY_TYPE`
    boolean refused(final OeNewOrderView a, final long multiplier, final String symbol) {
        return (a.hasQtyType() && refusedType(a, multiplier, symbol))
                || (a.hasContractMultiplier() && refusedMultiplier(a.rawContractMultiplier(), multiplier, symbol));
    }

    private boolean refusedMultiplier(final CharSequence raw, final long multiplier, final String symbol) {
        if (!ContractMultiplierField.readable(raw)) {
            refusal = "Invalid ContractMultiplier (231)";
            return true;
        }
        if (!ContractMultiplierField.equalsMultiplier(raw, multiplier)) {
            refusal = "ContractMultiplier (231) " + raw + " does not match " + symbol + "'s contract multiplier "
                    + multiplier;
            return true;
        }
        return false;
    }

    private boolean refusedType(final OeNewOrderView a, final long multiplier, final String symbol) {
        OeQtyType type = a.qtyType();
        if (type == OeQtyType.UNKNOWN) {
            refusal = QtyTypeField.readable(a.rawQtyType())
                    ? "Unsupported QtyType (854) value " + a.rawQtyType()
                    : "Invalid QtyType (854)";
            return true;
        }
        if (type == OeQtyType.UNITS && multiplier != 1L) {
            refusal = "QtyType (854) " + a.rawQtyType() + " does not apply to " + symbol
                    + ", whose contract multiplier is " + multiplier + "; send 1 and the quantity in contracts";
            return true;
        }
        return false;
    }

    /// {@return the text of the last refusal}
    String refusal() {
        return refusal;
    }
}
