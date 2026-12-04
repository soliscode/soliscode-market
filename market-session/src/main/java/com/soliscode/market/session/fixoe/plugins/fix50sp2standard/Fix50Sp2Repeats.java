/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix50sp2standard;

import java.util.Map;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem.Kind;

/// Finds the first field of a message that comes twice, among the fields its decoder reads. None of
/// them is in a repeating group (`Sp2CompletenessTest`), so each may come once. Which value the client
/// meant cannot be known, so the request is refused, whatever the values are (the user's decision).
///
/// It allocates only when it finds one. Thread safety: not thread-safe; one per decoder.
final class Fix50Sp2Repeats {

    /// `OrderCancelReplaceRequest (35=G)`.
    private static final Map<Integer, String> REPLACE_FIELDS = Map.ofEntries(Map.entry(1, "Account"),
            Map.entry(11, "ClOrdID"), Map.entry(18, "ExecInst"), Map.entry(21, "HandlInst"),
            Map.entry(22, "SecurityIDSource"), Map.entry(38, "OrderQty"), Map.entry(40, "OrdType"),
            Map.entry(41, "OrigClOrdID"), Map.entry(44, "Price"), Map.entry(48, "SecurityID"),
            Map.entry(54, "Side"), Map.entry(55, "Symbol"), Map.entry(59, "TimeInForce"),
            Map.entry(99, "StopPx"), Map.entry(110, "MinQty"), Map.entry(111, "MaxFloor"),
            Map.entry(126, "ExpireTime"), Map.entry(231, "ContractMultiplier"), Map.entry(423, "PriceType"),
            Map.entry(432, "ExpireDate"), Map.entry(854, "QtyType"), Map.entry(1138, "DisplayQty"),
            Map.entry(1685, "ThrottleInst"));

    private final int[] tags;
    private final String[] names;
    private long seen; // a bit for each tag
    private @Nullable OeRequestProblem problem;

    private Fix50Sp2Repeats(final Map<Integer, String> fields) {
        TreeMap<Integer, String> sorted = new TreeMap<>(fields);
        tags = sorted.keySet().stream().mapToInt(Integer::intValue).toArray();
        names = sorted.values().toArray(new String[0]);
    }

    static Fix50Sp2Repeats newOrder() {
        Map<Integer, String> fields = new TreeMap<>(REPLACE_FIELDS);
        fields.remove(41); // not a field of a new order
        return new Fix50Sp2Repeats(fields);
    }

    static Fix50Sp2Repeats replace() {
        return new Fix50Sp2Repeats(REPLACE_FIELDS);
    }

    static Fix50Sp2Repeats cancel() {
        return new Fix50Sp2Repeats(Map.of(11, "ClOrdID", 22, "SecurityIDSource", 41, "OrigClOrdID",
                48, "SecurityID", 55, "Symbol"));
    }

    static Fix50Sp2Repeats massCancel() {
        return new Fix50Sp2Repeats(Map.of(11, "ClOrdID", 22, "SecurityIDSource", 48, "SecurityID",
                54, "Side", 55, "Symbol"));
    }

    /// A mass cancel's type, whose repeat is answered in another message.
    static Fix50Sp2Repeats massCancelType() {
        return new Fix50Sp2Repeats(Map.of(530, "MassCancelRequestType"));
    }

    /// Starts on a message.
    void start() {
        seen = 0L;
        problem = null;
    }

    /// Notes a field.
    ///
    /// @param tag its tag
    void field(final int tag) {
        int low = 0;
        int high = tags.length - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (tags[middle] < tag) {
                low = middle + 1;
            } else if (tags[middle] > tag) {
                high = middle - 1;
            } else {
                long bit = 1L << middle;
                if ((seen & bit) != 0L && problem == null) {
                    problem = new OeRequestProblem(Kind.REPEATED_FIELD, names[middle], tag, null);
                }
                seen |= bit;
                return;
            }
        }
    }

    /// Returns the first field that has come twice.
    ///
    /// @return the problem, or `null` when there is none
    @Nullable OeRequestProblem problem() {
        return problem;
    }
}
