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

/// T-0269 (ADR 043) — an order context as the session journal carries it to the spare: the
/// fields `OrderContextLogWriter` keeps for a restart, with the `ExecInst` flags, little-endian, the
/// strings as a length (short) and ASCII bytes. What the context's later events change (fills, a
/// pending request) is not here: the spare applies the events itself.
public final class OrderContextCodec {

    /// The longest encoded context: the fixed fields and five strings of up to 255 bytes.
    public static final int MAX_LENGTH = 8 * 9 + 4 * 7 + 3 + 1 + 5 * (2 + 255);

    private OrderContextCodec() {
    }

    /// Encodes a context.
    ///
    /// @param ctx the context
    /// @param buffer where to encode it
    /// @param offset where to start
    /// @return the encoded length
    public static int encode(final MutableOrderContext ctx, final MutableDirectBuffer buffer, final int offset) {
        int at = offset;
        buffer.putLong(at, ctx.orderId());
        at += 8;
        buffer.putInt(at, ctx.instrumentId());
        at += 4;
        buffer.putInt(at, ctx.sessionId());
        at += 4;
        buffer.putByte(at++, (byte) ctx.side());
        buffer.putByte(at++, (byte) ctx.orderType());
        buffer.putByte(at++, (byte) ctx.timeInForce());
        buffer.putLong(at, ctx.price());
        at += 8;
        buffer.putLong(at, ctx.quantity());
        at += 8;
        buffer.putLong(at, ctx.displayQuantity());
        at += 8;
        buffer.putLong(at, ctx.minQuantity());
        at += 8;
        buffer.putInt(at, ctx.accountId());
        at += 4;
        buffer.putInt(at, ctx.firmId());
        at += 4;
        buffer.putLong(at, ctx.gtdExpireAt());
        at += 8;
        buffer.putLong(at, ctx.receiptTimestampNs());
        at += 8;
        buffer.putLong(at, ctx.stopPx());
        at += 8;
        buffer.putByte(at++, ctx.pegType());
        buffer.putInt(at, ctx.pegOffset());
        at += 4;
        buffer.putLong(at, ctx.pegLimitPrice());
        at += 8;
        buffer.putInt(at, ctx.execInst());
        at += 4;
        at = putString(buffer, at, ctx.clOrdId());
        at = putString(buffer, at, ctx.symbol());
        at = putString(buffer, at, ctx.account());
        at = putString(buffer, at, ctx.expireDate());
        at = putString(buffer, at, ctx.senderCompID());
        return at - offset;
    }

    /// Decodes a context.
    ///
    /// @param buffer the encoded context
    /// @param offset where it starts
    /// @return the context
    public static MutableOrderContext decode(final DirectBuffer buffer, final int offset) {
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
        String symbol = getString(buffer, at);
        at += 2 + buffer.getShort(at);
        String account = getString(buffer, at);
        at += 2 + buffer.getShort(at);
        String expireDate = getString(buffer, at);
        at += 2 + buffer.getShort(at);
        String senderCompId = getString(buffer, at);
        OrderContext immutable = new OrderContext(orderId, clOrdId, instrumentId, sessionId, side, orderType,
                timeInForce, price, quantity, displayQuantity, minQuantity, accountId, firmId, gtdExpireAt,
                receiptTimestampNs, expireDate.isEmpty() ? null : expireDate, stopPx, pegType, pegOffset,
                pegLimitPrice, execInst);
        return new MutableOrderContext(immutable, symbol, account.isEmpty() ? null : account,
                senderCompId.isEmpty() ? null : senderCompId);
    }

    /// Writes a string as a length (short) and its ASCII bytes, at most 255 of them.
    ///
    /// @param buffer where to write it
    /// @param offset where to start
    /// @param value the string; `null` as empty
    /// @return the offset after it
    public static int putString(final MutableDirectBuffer buffer, final int offset, final @Nullable String value) {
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
    public static String getString(final DirectBuffer buffer, final int offset) {
        int length = buffer.getShort(offset);
        byte[] bytes = new byte[length];
        buffer.getBytes(offset + 2, bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }
}
