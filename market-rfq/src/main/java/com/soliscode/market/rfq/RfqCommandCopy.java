/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import com.soliscode.market.api.RfqCommand;

/// ADR 066 (T-0614): a copy of the fields of a command that waits for a risk answer ([RfqSelection.Waiting]): a
/// dealer's quote update or a timer's expiry. The engine keeps a copy, never the command itself, which may be a
/// flyweight over the log's buffer, valid only while it is applied; and the copy is what the snapshot holds.
///
/// @param commandType the command type
/// @param sessionId the session
/// @param side the side
/// @param timerType a timer's type
/// @param quoteType the QuoteType
/// @param rfqId the RFQ
/// @param quoteId the quote, or a timer's payload
/// @param instrumentId the instrument
/// @param bidPrice the bid
/// @param askPrice the offer
/// @param bidQuantity the bid size
/// @param askQuantity the offer size
/// @param quantity the quantity
/// @param expireTimeMs a quote's ValidUntilTime, or a timer's deadline
/// @param accountId the account
/// @param firmId the firm
/// @param responseSide a response's side
record RfqCommandCopy(int commandType, int sessionId, int side, int timerType, int quoteType, long rfqId,
                      long quoteId, int instrumentId, long bidPrice, long askPrice, long bidQuantity,
                      long askQuantity, long quantity, long expireTimeMs, int accountId, int firmId,
                      int responseSide) implements RfqCommand {

    /// A copy of `command`'s fields.
    ///
    /// @param command the command
    /// @return the copy
    static RfqCommandCopy of(final RfqCommand command) {
        if (command instanceof RfqCommandCopy copy) {
            return copy;
        }
        return new RfqCommandCopy(command.commandType(), command.sessionId(), command.side(), command.timerType(),
            command.quoteType(), command.rfqId(), command.quoteId(), command.instrumentId(), command.bidPrice(),
            command.askPrice(), command.bidQuantity(), command.askQuantity(), command.quantity(),
            command.expireTimeMs(), command.accountId(), command.firmId(), command.responseSide());
    }

    /// Writes the copy.
    ///
    /// @param out the snapshot
    void write(final SnapshotOut out) {
        out.putInt(commandType);
        out.putInt(sessionId);
        out.putInt(side);
        out.putInt(timerType);
        out.putInt(quoteType);
        out.putLong(rfqId);
        out.putLong(quoteId);
        out.putInt(instrumentId);
        out.putLong(bidPrice);
        out.putLong(askPrice);
        out.putLong(bidQuantity);
        out.putLong(askQuantity);
        out.putLong(quantity);
        out.putLong(expireTimeMs);
        out.putInt(accountId);
        out.putInt(firmId);
        out.putInt(responseSide);
    }

    /// Reads what [#write] wrote.
    ///
    /// @param in the snapshot
    /// @return the copy
    static RfqCommandCopy read(final SnapshotIn in) {
        return new RfqCommandCopy(in.getInt(), in.getInt(), in.getInt(), in.getInt(), in.getInt(), in.getLong(),
            in.getLong(), in.getInt(), in.getLong(), in.getLong(), in.getLong(), in.getLong(), in.getLong(),
            in.getLong(), in.getInt(), in.getInt(), in.getInt());
    }
}
