/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import com.soliscode.market.api.MatchingCommand;

/// Trivial `MatchingCommandFactory` for [ArtioFixTranslator]. Parallel to
/// [StubMatchingCommandFactory] which targets the QFJ-side
/// [FIXTranslator.MatchingCommandFactory]. Returns `null` for every kind
/// of command — same semantics as the QFJ-side stub for tests that
/// don't exercise the returned `MatchingCommand`.
final class ArtioStubMatchingCommandFactory
        implements ArtioFixTranslator.MatchingCommandFactory {
    @Override
    public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                                     final int side, final int orderType, final int accountId, final int firmId,
                                     final long price, final long stopPrice, final long qty, final long displayQty,
                                     final long minQty, final int timeInForce, final long receiptTimestampNs,
                                     final String clOrdId, final byte pegType, final int pegOffset,
                                     final long pegLimitPrice, final int execInstFlags) {
        return null;
    }
    @Override
    public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
        return null;
    }
    @Override
    public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                                          final int side, final int orderType, final int accountId, final int firmId,
                                          final long price, final long stopPrice, final long qty, final long displayQty,
                                          final long minQty, final int timeInForce, final long receiptTimestampNs,
                                          final String clOrdId, final byte pegType, final int pegOffset,
                                          final long pegLimitPrice, final int execInstFlags) {
        return null;
    }
}
