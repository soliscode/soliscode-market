/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.fixp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.soliscode.market.test.fixp.FixpOrder;
import com.soliscode.market.test.fixp.FixpReceived;
import com.soliscode.market.test.fixp.FixpTestClient;

/// FIXP/SBE order entry over [FixpTestClient], the standard FIXP client of Feature 042's system tests
/// (T-0434): each request built and encoded on the sending thread, each reply stamped as its frame is
/// read, before it is decoded.
final class FixpLane implements Lane {

    private final FixpTestClient client;
    private final String symbol;
    private final List<String> errors = new ArrayList<>();
    private int seen;

    /// A lane over an established client.
    ///
    /// @param clientArg the client
    /// @param symbolArg the instrument every request names
    FixpLane(final FixpTestClient clientArg, final String symbolArg) {
        this.client = clientArg;
        this.symbol = symbolArg;
    }

    @Override
    public String protocol() {
        return "FIXP/SBE";
    }

    @Override
    public void newOrder(final String clOrdId, final char side, final long quantity, final String price) {
        client.newOrder(FixpOrder.limit(clOrdId, symbol, side, quantity, price).timeInForce('0'));
    }

    @Override
    public void replace(final String clOrdId, final String origClOrdId, final char side, final long quantity,
            final String price) {
        client.replace(FixpOrder.limit(clOrdId, symbol, side, quantity, price).timeInForce('0')
                .origClOrdId(origClOrdId));
    }

    @Override
    public void cancel(final String clOrdId, final String origClOrdId, final char side) {
        client.cancel(clOrdId, origClOrdId, symbol, side);
    }

    @Override
    public void massCancel(final String clOrdId) {
        client.massCancel(clOrdId, '1', symbol);
    }

    @Override
    public void collect(final Map<String, Reply> into) {
        List<FixpReceived> fresh = client.matching(seen, message -> true);
        seen += fresh.size();
        examine(fresh, into);
    }

    private void examine(final List<FixpReceived> fresh, final Map<String, Reply> into) {
        for (final FixpReceived message : fresh) {
            switch (message.kind()) {
                case EXECUTION_REPORT, ORDER_CANCEL_REJECT, ORDER_MASS_CANCEL_REPORT -> record(message, into);
                case NEGOTIATION_RESPONSE, ESTABLISHMENT_ACK, SEQUENCE -> {
                    // the session's establishment and the venue's keepalive
                }
                default -> errors.add(message.kind() + ": " + message.fields());
            }
        }
    }

    private static void record(final FixpReceived message, final Map<String, Reply> into) {
        String clOrdId = message.get("clOrdId");
        if (clOrdId == null) {
            return;
        }
        String outcome = outcome(message);
        if (!into.containsKey(clOrdId)) {
            into.put(clOrdId, new Reply(message.receivedNanos(), outcome));
        }
        if ("F".equals(outcome) && !into.containsKey(clOrdId + FILL)) {
            into.put(clOrdId + FILL, new Reply(message.receivedNanos(), outcome));
        }
    }

    private static String outcome(final FixpReceived message) {
        return switch (message.kind()) {
            case ORDER_CANCEL_REJECT -> "cancel-reject " + (message.get("text") == null ? "" : message.get("text"));
            case ORDER_MASS_CANCEL_REPORT -> MASS_CANCEL + " " + message.get("totalAffectedOrders");
            default -> {
                String execType = message.require("execType");
                // a reject with its reason, so that a failed step says why
                yield "8".equals(execType) && message.get("text") != null
                        ? execType + " " + message.get("text") : execType;
            }
        };
    }

    @Override
    public void clear() {
        // what arrived since the last collect is examined before it is forgotten, taken with the clear so
        // that none arrives between the two unexamined
        FixpTestClient.Cleared cleared = client.clearReceived();
        List<FixpReceived> unseen = cleared.received();
        examine(unseen.subList(Math.min(seen, unseen.size()), unseen.size()), new HashMap<>());
        errors.addAll(cleared.errors());
        seen = 0;
    }

    @Override
    public List<String> errors() {
        List<String> all = new ArrayList<>(errors);
        all.addAll(client.errors());
        return all;
    }

    @Override
    public void close() {
        client.close();
    }
}
