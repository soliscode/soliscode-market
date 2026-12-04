/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/// Immutable lookup table mapping FIX `MsgType` string to a consumption weight used by the
/// session token bucket (Feature 027).
///
/// Loaded at startup from `market.rate-limit.weights.*` configuration (Feature 027 Rule RL-2): the
/// cancel types (35=F, 35=q, 35=Z) default to 0, every other order-entry type to 1. Session-level
/// FIX messages (Logon, Logout, Heartbeat, ResendRequest, SequenceReset) and `UserRequest` are
/// never passed to `RateLimitChecker` and do not appear in this table.
///
/// Thread safety: immutable after construction; safe for concurrent reads.
public final class MessageWeightTable {

    /// FIX MsgType for NewOrderSingle.
    public static final String MSG_TYPE_NEW_ORDER = "D";
    /// FIX MsgType for OrderCancelRequest.
    public static final String MSG_TYPE_CANCEL = "F";
    /// FIX MsgType for OrderCancelReplaceRequest.
    public static final String MSG_TYPE_CANCEL_REPLACE = "G";
    /// FIX MsgType for OrderMassCancelRequest.
    public static final String MSG_TYPE_MASS_CANCEL = "q";
    /// FIX MsgType for QuoteRequest.
    public static final String MSG_TYPE_QUOTE_REQUEST = "R";
    /// FIX MsgType for Quote.
    public static final String MSG_TYPE_QUOTE = "S";
    /// FIX MsgType for QuoteResponse.
    public static final String MSG_TYPE_QUOTE_RESPONSE = "AJ";
    /// FIX MsgType for QuoteCancel.
    public static final String MSG_TYPE_QUOTE_CANCEL = "Z";

    private final Map<String, Double> weights;

    private MessageWeightTable(final Map<String, Double> weightsArg) {
        this.weights = Collections.unmodifiableMap(new HashMap<>(weightsArg));
    }

    /// Returns the consumption weight for the given FIX MsgType.
    /// Returns `0.0` for message types not in the table.
    ///
    /// @param msgType the FIX MsgType string
    /// @return the token weight for the message type
    public double weightFor(final String msgType) {
        return weights.getOrDefault(msgType, 0.0);
    }

    /// Creates a `MessageWeightTable` with the given per-type weights.
    ///
    /// @param newOrder weight for 35=D
    /// @param cancel weight for 35=F
    /// @param cancelReplace weight for 35=G
    /// @param massCancel weight for 35=q
    /// @param quoteRequest weight for 35=R
    /// @param quote weight for 35=S
    /// @param quoteResponse weight for 35=AJ
    /// @param quoteCancel weight for 35=Z
    /// @return the configured weight table
    public static MessageWeightTable of(
            final double newOrder,
            final double cancel,
            final double cancelReplace,
            final double massCancel,
            final double quoteRequest,
            final double quote,
            final double quoteResponse,
            final double quoteCancel) {
        Map<String, Double> w = new HashMap<>();
        w.put(MSG_TYPE_NEW_ORDER, newOrder);
        w.put(MSG_TYPE_CANCEL, cancel);
        w.put(MSG_TYPE_CANCEL_REPLACE, cancelReplace);
        w.put(MSG_TYPE_MASS_CANCEL, massCancel);
        w.put(MSG_TYPE_QUOTE_REQUEST, quoteRequest);
        w.put(MSG_TYPE_QUOTE, quote);
        w.put(MSG_TYPE_QUOTE_RESPONSE, quoteResponse);
        w.put(MSG_TYPE_QUOTE_CANCEL, quoteCancel);
        return new MessageWeightTable(w);
    }

    /// Creates a `MessageWeightTable` with the defaults of Rule RL-2: 0 for the cancel types, 1 for
    /// the others.
    ///
    /// @return the default weight table
    public static MessageWeightTable defaults() {
        return of(1.0, 0.0, 1.0, 0.0, 1.0, 1.0, 1.0, 0.0);
    }

    /// Creates a `MessageWeightTable` where every tracked message type has weight `1.0`.
    ///
    /// @return a weight table with all weights set to `1.0`
    public static MessageWeightTable allOnes() {
        return of(1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0);
    }

    /// T-0376 (Feature 027 Rule TX-4): the `MsgType`s the throttle counts, those with a weight above 0,
    /// in order.
    ///
    /// @return the types
    public List<String> countedTypes() {
        List<String> types = new ArrayList<>();
        for (final Map.Entry<String, Double> e : weights.entrySet()) {
            if (e.getValue() > 0.0) {
                types.add(e.getKey());
            }
        }
        Collections.sort(types);
        return types;
    }

    /// Returns the largest weight in the table.
    ///
    /// @return the largest weight
    public double maxWeight() {
        double max = 0.0;
        for (final double v : weights.values()) {
            max = Math.max(max, v);
        }
        return max;
    }

    /// Returns whether a message type is an order-entry type the throttle sees (Rule RL-1).
    ///
    /// @param msgType the FIX MsgType
    /// @return whether it is
    public boolean isCounted(final String msgType) {
        return weights.containsKey(msgType);
    }
}
