/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.OrderContext;

/// T-0378 — an order's pending cancel or cancel/replace request as the context log's records
/// carry it: what a report routed after a restart needs, the request's `ClOrdID` and the order's
/// before it, the overrides a refusal puts back, and a replace's terms. Little-endian, the strings
/// as a length (short) and ASCII bytes.
///
/// The exposure the request changed is not carried: the trackers are not rebuilt from the context
/// log after a restart, so a recovered request has none to undo.
public final class PendingRequestCodec {

    /// The longest encoded terms: the fixed fields and two strings of up to 255 bytes.
    public static final int TERMS_MAX_LENGTH = 8 * 9 + 4 * 6 + 3 + 1 + 2 * (2 + 255);

    /// The longest encoded request: the order id, the fixed fields, three strings of up to 255
    /// bytes, and the terms.
    public static final int MAX_LENGTH = 8 + 1 + 1 + 1 + 4 + 8 + 1 + 4 + 3 * (2 + 255) + 1 + TERMS_MAX_LENGTH;

    /// The longest encoded end of a request: the order id, the request's `ClOrdID` and whether it
    /// was refused.
    public static final int END_MAX_LENGTH = 8 + 2 + 255 + 1;

    private PendingRequestCodec() {
    }

    /// A request read back, with the order it belongs to.
    ///
    /// @param orderId the order
    /// @param request the request
    public record Decoded(long orderId, MutableOrderContext.PendingRequest request) { }

    /// Encodes an order's pending request.
    ///
    /// @param orderId the order
    /// @param request the request
    /// @param buffer where to encode it
    /// @param offset where to start
    /// @return the encoded length
    public static int encode(final long orderId, final MutableOrderContext.PendingRequest request,
                             final MutableDirectBuffer buffer, final int offset) {
        int at = offset;
        buffer.putLong(at, orderId);
        at += 8;
        buffer.putByte(at++, (byte) (request.cancelReplace() ? 1 : 0));
        buffer.putByte(at++, (byte) (request.priorPegOverridden() ? 1 : 0));
        buffer.putByte(at++, request.priorPegType());
        buffer.putInt(at, request.priorPegOffset());
        at += 4;
        buffer.putLong(at, request.priorPegLimitPrice());
        at += 8;
        buffer.putByte(at++, (byte) (request.priorExecInstOverridden() ? 1 : 0));
        buffer.putInt(at, request.priorExecInst());
        at += 4;
        at = putString(buffer, at, request.requestClOrdId());
        at = putString(buffer, at, request.priorClOrdId());
        at = putString(buffer, at, request.priorPrevClOrdId());
        OrderContext terms = request.replacement();
        buffer.putByte(at++, (byte) (terms != null ? 1 : 0));
        if (terms != null) {
            at = encodeTerms(terms, buffer, at);
        }
        return at - offset;
    }

    /// Decodes an order's pending request written by [#encode].
    ///
    /// @param buffer the encoded request
    /// @param offset where it starts
    /// @return the order and its request, recovered with no exposure to undo
    public static Decoded decode(final DirectBuffer buffer, final int offset) {
        int at = offset;
        long orderId = buffer.getLong(at);
        at += 8;
        boolean cancelReplace = buffer.getByte(at++) != 0;
        boolean priorPegOverridden = buffer.getByte(at++) != 0;
        byte priorPegType = buffer.getByte(at++);
        int priorPegOffset = buffer.getInt(at);
        at += 4;
        long priorPegLimitPrice = buffer.getLong(at);
        at += 8;
        boolean priorExecInstOverridden = buffer.getByte(at++) != 0;
        int priorExecInst = buffer.getInt(at);
        at += 4;
        String requestClOrdId = getString(buffer, at);
        at += 2 + buffer.getShort(at);
        String priorClOrdId = getString(buffer, at);
        at += 2 + buffer.getShort(at);
        String priorPrevClOrdId = getString(buffer, at);
        at += 2 + buffer.getShort(at);
        OrderContext terms = buffer.getByte(at++) != 0 ? decodeTerms(buffer, at) : null;
        return new Decoded(orderId, recovered(cancelReplace, requestClOrdId, priorClOrdId,
                priorPrevClOrdId.isEmpty() ? null : priorPrevClOrdId, priorPegOverridden, priorPegType,
                priorPegOffset, priorPegLimitPrice, priorExecInstOverridden, priorExecInst, terms));
    }

    /// Encodes the end of an order's request.
    ///
    /// @param orderId the order
    /// @param requestClOrdId the ended request's `ClOrdID`
    /// @param refused whether the request was undone (refused, or its dispatch failed)
    /// @param buffer where to encode it
    /// @param offset where to start
    /// @return the encoded length
    public static int encodeEnd(final long orderId, final String requestClOrdId, final boolean refused,
                                final MutableDirectBuffer buffer, final int offset) {
        buffer.putLong(offset, orderId);
        int at = putString(buffer, offset + 8, requestClOrdId);
        buffer.putByte(at++, (byte) (refused ? 1 : 0));
        return at - offset;
    }

    /// Reads whether an end written by [#encodeEnd] was of a refused request.
    ///
    /// @param buffer the encoded end
    /// @param offset where it starts
    /// @return whether the request was undone
    public static boolean endRefused(final DirectBuffer buffer, final int offset) {
        int at = offset + 8;
        return buffer.getByte(at + 2 + buffer.getShort(at)) != 0;
    }

    /// A request recovered from the context log or the session journal: as accepted, with no
    /// exposure change to undo.
    ///
    /// @param cancelReplace `true` for a cancel/replace request
    /// @param requestClOrdId the request's `ClOrdID`
    /// @param priorClOrdId the order's `ClOrdID` before the request
    /// @param priorPrevClOrdId the order's previous `ClOrdID` before the request, or `null`
    /// @param priorPegOverridden whether peg parameters were overridden before the request
    /// @param priorPegType the peg type override before the request
    /// @param priorPegOffset the peg offset override before the request
    /// @param priorPegLimitPrice the peg limit override before the request
    /// @param priorExecInstOverridden whether `ExecInst` was overridden before the request
    /// @param priorExecInst the `ExecInst` override before the request
    /// @param replacement a cancel/replace request's terms, or `null`
    /// @return the request
    static MutableOrderContext.PendingRequest recovered(final boolean cancelReplace, final String requestClOrdId,
            final String priorClOrdId, final @Nullable String priorPrevClOrdId, final boolean priorPegOverridden,
            final byte priorPegType, final int priorPegOffset, final long priorPegLimitPrice,
            final boolean priorExecInstOverridden, final int priorExecInst,
            final @Nullable OrderContext replacement) {
        return new MutableOrderContext.PendingRequest(cancelReplace, requestClOrdId, priorClOrdId, priorPrevClOrdId,
                priorPegOverridden, priorPegType, priorPegOffset, priorPegLimitPrice,
                priorExecInstOverridden, priorExecInst, false, -1L, false, -1L, replacement);
    }

    private static int encodeTerms(final OrderContext terms, final MutableDirectBuffer buffer, final int offset) {
        int at = offset;
        buffer.putLong(at, terms.orderId());
        at += 8;
        buffer.putInt(at, terms.instrumentId());
        at += 4;
        buffer.putInt(at, terms.sessionId());
        at += 4;
        buffer.putByte(at++, (byte) terms.side());
        buffer.putByte(at++, (byte) terms.orderType());
        buffer.putByte(at++, (byte) terms.timeInForce());
        buffer.putLong(at, terms.price());
        at += 8;
        buffer.putLong(at, terms.quantity());
        at += 8;
        buffer.putLong(at, terms.displayQuantity());
        at += 8;
        buffer.putLong(at, terms.minQuantity());
        at += 8;
        buffer.putInt(at, terms.accountId());
        at += 4;
        buffer.putInt(at, terms.firmId());
        at += 4;
        buffer.putLong(at, terms.gtdExpireAt());
        at += 8;
        buffer.putLong(at, terms.receiptTimestampNs());
        at += 8;
        buffer.putLong(at, terms.stopPx());
        at += 8;
        buffer.putByte(at++, terms.pegType());
        buffer.putInt(at, terms.pegOffset());
        at += 4;
        buffer.putLong(at, terms.pegLimitPrice());
        at += 8;
        buffer.putInt(at, terms.execInst());
        at += 4;
        at = putString(buffer, at, terms.clOrdId());
        return putString(buffer, at, terms.expireDate());
    }

    private static OrderContext decodeTerms(final DirectBuffer buffer, final int offset) {
        int at = offset;
        long orderId = buffer.getLong(at);
        at += 8;
        int instrumentId = buffer.getInt(at);
        at += 4;
        int sessionId = buffer.getInt(at);
        at += 4;
        int side = buffer.getByte(at++);
        int orderType = buffer.getByte(at++);
        int timeInForce = buffer.getByte(at++);
        long price = buffer.getLong(at);
        at += 8;
        long quantity = buffer.getLong(at);
        at += 8;
        long displayQuantity = buffer.getLong(at);
        at += 8;
        long minQuantity = buffer.getLong(at);
        at += 8;
        int accountId = buffer.getInt(at);
        at += 4;
        int firmId = buffer.getInt(at);
        at += 4;
        long gtdExpireAt = buffer.getLong(at);
        at += 8;
        long receiptTimestampNs = buffer.getLong(at);
        at += 8;
        long stopPx = buffer.getLong(at);
        at += 8;
        byte pegType = buffer.getByte(at++);
        int pegOffset = buffer.getInt(at);
        at += 4;
        long pegLimitPrice = buffer.getLong(at);
        at += 8;
        int execInst = buffer.getInt(at);
        at += 4;
        String clOrdId = getString(buffer, at);
        at += 2 + buffer.getShort(at);
        String expireDate = getString(buffer, at);
        return new OrderContext(orderId, clOrdId, instrumentId, sessionId, side, orderType, timeInForce, price,
                quantity, displayQuantity, minQuantity, accountId, firmId, gtdExpireAt, receiptTimestampNs,
                expireDate.isEmpty() ? null : expireDate, stopPx, pegType, pegOffset, pegLimitPrice, execInst);
    }

    /// Writes a string as a length (short) and its ASCII bytes, at most 255 of them.
    ///
    /// @param buffer where to write it
    /// @param offset where to start
    /// @param value the string; `null` as empty
    /// @return the offset after it
    static int putString(final MutableDirectBuffer buffer, final int offset, final @Nullable String value) {
        String text = value != null ? value : "";
        int length = Math.min(text.length(), 255);
        buffer.putShort(offset, (short) length);
        for (int i = 0; i < length; i++) {
            buffer.putByte(offset + 2 + i, (byte) text.charAt(i));
        }
        return offset + 2 + length;
    }

    /// Reads a string written by [#putString].
    ///
    /// @param buffer the buffer
    /// @param offset where it starts
    /// @return the string
    static String getString(final DirectBuffer buffer, final int offset) {
        int length = buffer.getShort(offset);
        byte[] bytes = new byte[length];
        buffer.getBytes(offset + 2, bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }
}
