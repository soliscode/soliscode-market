/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// A command from the session layer to the matching layer.
///
/// Contains only matching-critical fields. All session-level data
/// (clOrdId, account string, text) stays in the session layer.
///
/// Implementations may be flyweights backed by a buffer (valid only until
/// the buffer is reused) or standalone POJOs. Callers must not hold references
/// to flyweight instances across processing boundaries.
public interface MatchingCommand {

    /// Command type discriminator (1=NewOrder, 2=Cancel, 3=CancelReplace, etc.).
    ///
    /// @return the command type wire value
    int commandType();

    /// Upper 16 bits of orderId; identifies the session for CancelAll.
    ///
    /// @return the session ID
    int sessionId();

    /// Integer instrument identifier mapped from symbol at startup.
    ///
    /// @return the instrument ID
    int instrumentId();

    /// Monotonic order identity. Upper 16 bits = sessionId, lower 48 bits =
    /// per-session counter.
    ///
    /// @return the order ID
    long orderId();

    /// Order side: 0=Buy, 1=Sell.
    ///
    /// @return the side value
    int side();

    /// Order type: 0=Limit, 1=Market, 2=IOC, 3=FOK, 4=Stop, 5=StopLimit.
    ///
    /// @return the order type wire value
    int orderType();

    /// Integer account ID mapped from FIX Account string by the session layer.
    /// 0 = no account / SMP disabled.
    ///
    /// @return the account ID, or 0
    int accountId();

    /// Integer firm ID mapped from participant registry.
    /// 0 = firm-level SMP not configured.
    ///
    /// @return the firm ID, or 0
    int firmId();

    /// Bitmask of FIX `ExecInst` (tag 18) flags carried by this
    /// command (T-0044). Bit positions match
    /// [com.soliscode.market.api.features.ExecInstFlags]:
    /// bit 0 = AON, bit 1 = PDI, bit 2 = DNI, bit 3 = DNR,
    /// bit 4 = SUSPEND, bit 5 = CINB. Pre-T-0044 wire records
    /// (no `execInstFlags` field) decode as `0` (no flags) — matching
    /// behaves as it did before the catalog gate added these
    /// per-flag semantics.
    ///
    /// @return the parsed ExecInst bitmask, or `0` if no flags are set
    default int execInstFlags() {
        return 0;
    }

    /// Stable participant identifier — venue-monotonic integer keyed
    /// off the FIX `senderCompID`, allocated by `ParticipantIdAllocator`
    /// and persistent across process restart (T-0062 / ADR 023). Used
    /// by the matching layer's `OrderManager.participantOrders` index
    /// to bucket orders for `CancelAll` so that two cross-process
    /// sessions whose 16-bit `sessionId` happens to coincide do not
    /// share a bucket.
    ///
    /// `0` = sentinel for system-driven commands (e.g. `STATE_TRANSITION`)
    /// that have no participant; the matching layer skips per-participant
    /// indexing for these.
    ///
    /// `sinceVersion="2"` on the SBE wire — older wire records read this
    /// as `0` (sentinel), which is the correct behaviour for command-log
    /// records issued before T-0062 landed.
    ///
    /// @return the participant ID, or 0
    default int participantId() {
        return 0;
    }

    /// Limit price; fixed-point x 10,000; 0 for market orders.
    ///
    /// @return the limit price
    long price();

    /// Stop trigger price; fixed-point x 10,000; 0 if not applicable.
    ///
    /// @return the stop price, or 0
    long stopPrice();

    /// Order quantity in shares/contracts.
    ///
    /// @return the order quantity
    long quantity();

    /// Iceberg display clip size; 0 = non-iceberg (regular order).
    ///
    /// @return the display quantity, or 0
    long displayQuantity();

    /// Minimum fill quantity per execution (FIX tag 110); 0 if not specified.
    ///
    /// @return the minimum quantity, or 0
    long minQuantity();

    /// Peg type: 0=NONE, 1=BID_PEG, 2=ASK_PEG, 3=MID_PEG, 4=MARKET_PEG. Feature 025.
    ///
    /// @return the peg type ordinal
    default byte pegType() {
        return 0;
    }

    /// Signed tick offset for peg orders; 0 = no offset. Feature 025.
    ///
    /// @return the peg offset in ticks
    default int pegOffset() {
        return 0;
    }

    /// Price cap for peg orders (fixed-point x 10,000); 0 = no cap. Feature 025.
    ///
    /// @return the peg limit price, or 0
    default long pegLimitPrice() {
        return 0;
    }

    /// Returns the time-in-force wire value (0=DAY, 1=GTC, 6=GTD).
    /// Default returns 0 (DAY) for backward compatibility.
    ///
    /// @return the time-in-force wire value
    default int timeInForce() { return 0; }

    /// Nanosecond receipt timestamp for Feature 028 audit trail; 0 in Topology A.
    ///
    /// @return the receipt timestamp in nanoseconds
    long receiptTimestampNs();

    /// ClOrdId as a fixed 64-byte null-padded char array for Feature 028 audit; empty if not set.
    ///
    /// @return the client order ID
    String clOrdId();

    /// T-0606 (ADR 064): the `ClOrdID` as bytes, without a `String`: writes at most `dst.length` of its
    /// bytes (ASCII, one for each character) into `dst` and returns how many. A flyweight over the
    /// command's bytes overrides it to copy them; this default reads [#clOrdId()] character by character,
    /// so it allocates nothing more than that call does.
    ///
    /// @param dst where the bytes go (the engine's 64-byte slot)
    /// @return the number of bytes written
    default int clOrdIdBytes(final byte[] dst) {
        return MatchingEvent.asciiInto(clOrdId(), dst);
    }
}
