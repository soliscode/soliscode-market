/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.fixp;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderMassCancelRequestBuilder;

/// FIX 4.4 order entry over [FixTestClient], a plain TCP initiator as [FixpLane]'s client is: each
/// request built and encoded on the sending thread, each reply stamped as it is read, before it is
/// decoded.
final class FixLane implements Lane {

    private static final int MSG_SEQ_NUM = 34;

    private final FixTestClient client;
    private final String symbol;
    private final List<String> errors = new ArrayList<>();
    private int seen;
    /// The MsgSeqNum of the venue's last message: each must be the one after it, across clears too.
    private int lastSeqNum;

    /// A lane over a logged-on client.
    ///
    /// @param clientArg the client
    /// @param symbolArg the instrument every request names
    FixLane(final FixTestClient clientArg, final String symbolArg) {
        this.client = clientArg;
        this.symbol = symbolArg;
    }

    @Override
    public String protocol() {
        return "FIX 4.4";
    }

    @Override
    public void newOrder(final String clOrdId, final char side, final long quantity, final String price) {
        client.send(ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol(symbol).side(side)
                .orderType('2').timeInForce('0').quantity(Long.toString(quantity)).price(price).build());
    }

    @Override
    public void replace(final String clOrdId, final String origClOrdId, final char side, final long quantity,
            final String price) {
        client.send(ArtioOrderCancelReplaceRequestBuilder.create().clOrdId(clOrdId).origClOrdId(origClOrdId)
                .symbol(symbol).side(side).orderType('2').timeInForce('0')
                .quantity(BigDecimal.valueOf(quantity)).price(new BigDecimal(price)).build());
    }

    @Override
    public void cancel(final String clOrdId, final String origClOrdId, final char side) {
        client.send(ArtioOrderCancelRequestBuilder.create().clOrdId(clOrdId).origClOrdId(origClOrdId)
                .symbol(symbol).side(side).build());
    }

    @Override
    public void massCancel(final String clOrdId) {
        client.send(ArtioOrderMassCancelRequestBuilder.create().clOrdId(clOrdId).massCancelRequestType('1')
                .symbol(symbol).build());
    }

    @Override
    public void collect(final Map<String, Reply> into) {
        List<FixView> fresh = client.capturedMessages(seen);
        seen += fresh.size();
        record(fresh, into);
    }

    private void record(final List<FixView> fresh, final Map<String, Reply> into) {
        for (final FixView message : fresh) {
            checkNumbering(message);
            String msgType = message.msgType();
            if ("3".equals(msgType) || "j".equals(msgType) || "5".equals(msgType)) {
                errors.add("35=" + msgType + ": "
                        + (message.isSetField(FixTags.TEXT) ? message.getString(FixTags.TEXT) : ""));
                continue;
            }
            boolean report = "8".equals(msgType) || "9".equals(msgType) || "r".equals(msgType);
            if (!report || !message.isSetField(FixTags.CL_ORD_ID)) {
                continue;
            }
            String clOrdId = message.getString(FixTags.CL_ORD_ID);
            if (!into.containsKey(clOrdId)) {
                into.put(clOrdId, new Reply(client.arrivalTimeNs(clOrdId), outcome(message)));
            }
            if ("F".equals(outcome(message)) && !into.containsKey(clOrdId + FILL)) {
                into.put(clOrdId + FILL, new Reply(client.firstFillArrivalNs(clOrdId), "F"));
            }
        }
    }

    private void checkNumbering(final FixView message) {
        int seqNum = message.isSetField(MSG_SEQ_NUM) ? message.getInt(MSG_SEQ_NUM) : -1;
        if (seqNum != lastSeqNum + 1) {
            errors.add("35=" + message.msgType() + " numbered " + seqNum + " after " + lastSeqNum);
        }
        lastSeqNum = seqNum;
    }

    private static String outcome(final FixView message) {
        if ("9".equals(message.msgType())) {
            return "cancel-reject " + (message.isSetField(FixTags.TEXT) ? message.getString(FixTags.TEXT) : "");
        }
        if ("r".equals(message.msgType())) {
            // with its count, so that the benchmark can tell when the book is empty
            return MASS_CANCEL + " " + (message.isSetField(FixTags.TOTAL_AFFECTED_ORDERS)
                    ? message.getInt(FixTags.TOTAL_AFFECTED_ORDERS) : -1);
        }
        String execType = message.isSetField(FixTags.EXEC_TYPE)
                ? Character.toString(message.getChar(FixTags.EXEC_TYPE)) : "?";
        // a reject with its reason, so that a failed step says why
        return "8".equals(execType) && message.isSetField(FixTags.TEXT)
                ? execType + " " + message.getString(FixTags.TEXT) : execType;
    }

    @Override
    public void clear() {
        // what arrived since the last collect is examined before it is forgotten, taken with the clear so
        // that none arrives between the two unexamined
        List<FixView> cleared = client.clearCaptured();
        record(cleared.subList(Math.min(seen, cleared.size()), cleared.size()), new HashMap<>());
        client.clearArrivalTimes();
        seen = 0;
    }

    @Override
    public List<String> errors() {
        return List.copyOf(errors);
    }

    @Override
    public void close() {
        // a close of the socket, not a Logout: a send blocked on a venue that stopped reading holds the
        // client's write lock, which a Logout would wait on
        client.disconnect();
    }
}
