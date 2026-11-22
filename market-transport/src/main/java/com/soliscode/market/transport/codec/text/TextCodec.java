/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.text;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

/// Human-readable pipe-delimited key=value codec for development and debugging.
///
/// Wire format example:
/// ```
/// commandType=1|sessionId=42|instrumentId=1|orderId=2814749767106560|side=0|orderType=0|
/// accountId=100|firmId=1|price=15000000|stopPrice=0|quantity=100|displayQuantity=0|minQuantity=0
/// ```
///
/// May allocate heap memory per encode/decode call — not for production hot-path use.
///
/// Thread safety: NOT thread-safe. One instance per thread.
public class TextCodec implements Codec<MatchingCommand, MatchingEvent> {

    private final MutableMatchingCommand mutableCommand = new MutableMatchingCommand();
    private final MutableMatchingEvent   mutableEvent   = new MutableMatchingEvent();
    private final StringBuilder          sb             = new StringBuilder(512);

    /// Creates a new text codec with pre-allocated mutable objects.
    public TextCodec() {}

    @Override
    public int encode(final MatchingCommand command, final ByteBuffer buffer, final int offset) {
        sb.setLength(0);
        sb.append("commandType=").append(command.commandType());
        sb.append("|sessionId=").append(command.sessionId());
        sb.append("|instrumentId=").append(command.instrumentId());
        sb.append("|orderId=").append(command.orderId());
        sb.append("|side=").append(command.side());
        sb.append("|orderType=").append(command.orderType());
        sb.append("|accountId=").append(command.accountId());
        sb.append("|firmId=").append(command.firmId());
        sb.append("|execInstFlags=").append(command.execInstFlags());
        sb.append("|timeInForce=").append(command.timeInForce()); // T-0278
        sb.append("|participantId=").append(command.participantId());
        sb.append("|price=").append(command.price());
        sb.append("|stopPrice=").append(command.stopPrice());
        sb.append("|quantity=").append(command.quantity());
        sb.append("|displayQuantity=").append(command.displayQuantity());
        sb.append("|minQuantity=").append(command.minQuantity());
        sb.append("|receiptTimestampNs=").append(command.receiptTimestampNs());
        sb.append("|clOrdId=").append(command.clOrdId());
        sb.append("|pegType=").append(command.pegType());
        sb.append("|pegOffset=").append(command.pegOffset());
        sb.append("|pegLimitPrice=").append(command.pegLimitPrice());
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        buffer.position(offset);
        buffer.put(bytes);
        return bytes.length;
    }

    @Override
    public MatchingEvent decode(final ByteBuffer buffer, final int offset) {
        int length = buffer.limit() - offset;
        byte[] bytes = new byte[length];
        buffer.position(offset);
        buffer.get(bytes);
        String text = new String(bytes, StandardCharsets.UTF_8);
        mutableEvent.reset();
        int refusedCommandType = 0;
        int refusalReason = 0;
        for (final String pair : text.split("\\|", -1)) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String key = pair.substring(0, eq);
            String val = pair.substring(eq + 1);
            switch (key) {
                case "eventType"            -> mutableEvent.eventType(Integer.parseInt(val));
                case "orderId"              -> mutableEvent.orderId(Long.parseLong(val));
                case "execType"             -> mutableEvent.execType(Integer.parseInt(val));
                case "fillPrice"            -> mutableEvent.fillPrice(Long.parseLong(val));
                case "fillQuantity"         -> mutableEvent.fillQuantity(Long.parseLong(val));
                case "leavesQuantity"       -> mutableEvent.leavesQuantity(Long.parseLong(val));
                case "cumulativeQuantity"   -> mutableEvent.cumulativeQuantity(Long.parseLong(val));
                case "eventSeqNo"           -> mutableEvent.eventSeqNo(Long.parseLong(val));
                case "fillId"               -> mutableEvent.fillId(Long.parseLong(val));
                case "replaceFill"          -> mutableEvent.replaceFill("1".equals(val)); // T-0387
                case "refusedCommandType"   -> refusedCommandType = Integer.parseInt(val);
                case "refusalReason"        -> refusalReason = Integer.parseInt(val);
                default -> { /* ignore unknown keys */ }
            }
        }
        mutableEvent.refusal(refusedCommandType, refusalReason);
        return mutableEvent;
    }

    @Override
    public int encodeEvent(final MatchingEvent event, final ByteBuffer buffer, final int offset) {
        sb.setLength(0);
        sb.append("eventType=").append(event.eventType());
        sb.append("|orderId=").append(event.orderId());
        sb.append("|execType=").append(event.execType());
        sb.append("|fillPrice=").append(event.fillPrice());
        sb.append("|fillQuantity=").append(event.fillQuantity());
        sb.append("|leavesQuantity=").append(event.leavesQuantity());
        sb.append("|cumulativeQuantity=").append(event.cumulativeQuantity());
        sb.append("|eventSeqNo=").append(event.eventSeqNo());
        sb.append("|fillId=").append(event.fillId());
        sb.append("|refusedCommandType=").append(event.refusedCommandType());
        sb.append("|refusalReason=").append(event.refusalReason());
        sb.append("|replaceFill=").append(event.isReplaceFill() ? 1 : 0); // T-0387
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        buffer.position(offset);
        buffer.put(bytes);
        return bytes.length;
    }

    @Override
    public MatchingCommand decodeCommand(final ByteBuffer buffer, final int offset) {
        int length = buffer.limit() - offset;
        byte[] bytes = new byte[length];
        buffer.position(offset);
        buffer.get(bytes);
        String text = new String(bytes, StandardCharsets.UTF_8);
        mutableCommand.reset();
        for (final String pair : text.split("\\|", -1)) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String key = pair.substring(0, eq);
            String val = pair.substring(eq + 1);
            if (!applyIdentityField(key, val)) {
                applyOrderField(key, val);
            }
        }
        return mutableCommand;
    }

    /// Sets one of the command's identity and routing fields from its text.
    ///
    /// @param key the field's name
    /// @param val the field's text
    /// @return `true` if `key` named one of these fields
    private boolean applyIdentityField(final String key, final String val) {
        switch (key) {
            case "commandType"        -> mutableCommand.commandType(Integer.parseInt(val));
            case "sessionId"          -> mutableCommand.sessionId(Integer.parseInt(val));
            case "instrumentId"       -> mutableCommand.instrumentId(Integer.parseInt(val));
            case "orderId"            -> mutableCommand.orderId(Long.parseLong(val));
            case "accountId"          -> mutableCommand.accountId(Integer.parseInt(val));
            case "firmId"             -> mutableCommand.firmId(Integer.parseInt(val));
            case "participantId"      -> mutableCommand.participantId(Integer.parseInt(val));
            case "receiptTimestampNs" -> mutableCommand.receiptTimestampNs(Long.parseLong(val));
            case "clOrdId"            -> mutableCommand.clOrdId(val);
            default -> {
                return false;
            }
        }
        return true;
    }

    /// Sets one of the order's terms from its text; an unknown key is ignored.
    ///
    /// @param key the field's name
    /// @param val the field's text
    private void applyOrderField(final String key, final String val) {
        switch (key) {
            case "side"               -> mutableCommand.side(Integer.parseInt(val));
            case "orderType"          -> mutableCommand.orderType(Integer.parseInt(val));
            case "execInstFlags"      -> mutableCommand.execInstFlags(Integer.parseInt(val));
            case "timeInForce"        -> mutableCommand.timeInForce(Integer.parseInt(val));
            case "price"              -> mutableCommand.price(Long.parseLong(val));
            case "stopPrice"          -> mutableCommand.stopPrice(Long.parseLong(val));
            case "quantity"           -> mutableCommand.quantity(Long.parseLong(val));
            case "displayQuantity"    -> mutableCommand.displayQuantity(Long.parseLong(val));
            case "minQuantity"        -> mutableCommand.minQuantity(Long.parseLong(val));
            case "pegType"            -> mutableCommand.pegType(Byte.parseByte(val));
            case "pegOffset"          -> mutableCommand.pegOffset(Integer.parseInt(val));
            case "pegLimitPrice"      -> mutableCommand.pegLimitPrice(Long.parseLong(val));
            default -> { /* ignore unknown keys */ }
        }
    }
}
