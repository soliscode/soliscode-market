/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Session-level context for a resting order. Held in OrderContextStore in the session layer.
///
/// Contains all data needed to build execution reports and audit records that is NOT
/// present in the MatchingEvent (which carries only matching-critical fields).
///
/// This is a plain Java record — immutable after construction, no framework annotations.
///
/// @param orderId unique order identifier assigned by the matching engine
/// @param clOrdId client-assigned order identifier (FIX tag 11)
/// @param instrumentId instrument identifier
/// @param sessionId FIX session identifier
/// @param side order side (buy/sell)
/// @param orderType order type (limit, market, etc.)
/// @param timeInForce time-in-force qualifier (DAY, IOC, GTC, GTD, etc.)
/// @param price limit price (fixed-point x 10,000); 0 for market orders
/// @param quantity total order quantity
/// @param displayQuantity displayed quantity for iceberg orders; equals `quantity` if not iceberg
/// @param minQuantity minimum execution quantity; 0 if none
/// @param accountId account identifier
/// @param firmId firm identifier
/// @param gtdExpireAt epoch-ms expiry for GTD orders; 0 if not GTD
/// @param receiptTimestampNs wall-clock receipt timestamp in nanoseconds (Feature 028)
/// @param expireDate raw FIX ExpireDate string (tag 432, YYYYMMDD) for GTD orders; null if not GTD
/// @param stopPx stop trigger price (fixed-point x 10,000); 0 if not a stop order
/// @param pegType peg reference type wire value (Feature 025); 0=NONE
/// @param pegOffset signed tick offset for peg (Feature 025); 0 if absent
/// @param pegLimitPrice peg price cap fixed-point x 10,000 (Feature 025); 0 if absent
/// @param execInst FIX `ExecInst (tag 18)` parsed flag set as a
///        bitmask (T-0028). See
///        [com.soliscode.market.api.features.ExecInstFlags] for the
///        bit positions. `0` = no flags. Carried session-side only in
///        v1; matching layer ignores `execInst` until T-0044 wires the
///        bitmask into `MatchingCommand`.
public record OrderContext(
        long orderId,
        String clOrdId,
        int instrumentId,
        int sessionId,
        int side,
        int orderType,
        int timeInForce,
        long price,
        long quantity,
        long displayQuantity,
        long minQuantity,
        int accountId,
        int firmId,
        // epoch-ms expiry for GTD orders; 0 if not GTD
        long gtdExpireAt,
        // Feature 028 audit timestamp
        long receiptTimestampNs,
        // raw FIX ExpireDate (tag 432, YYYYMMDD) for GTD orders; null if not GTD
        @Nullable String expireDate,
        // stop trigger price (fixed-point x 10,000); 0 if not stop
        long stopPx,
        // Peg fields (Feature 025): PegType wire value, tick offset, price cap
        byte pegType,
        int pegOffset,
        long pegLimitPrice,
        // ExecInst (T-0028) parsed bitmask; 0 = no flags
        int execInst
) {}
