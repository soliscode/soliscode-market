package com.soliscode.market.session;

import com.soliscode.market.api.MatchingCommand;

/// Trivial `MatchingCommandFactory` returning `null` for every kind of
/// command. Used by tests that exercise translator paths whose downstream
/// `MatchingCommand` is unused (e.g. mass-cancel and mass-status, which
/// return the translator's own descriptor instead).
///
/// Tests are excluded from NullAway via the `error-prone` profile's
/// `-XepExcludedPaths` setting (see root pom), so returning `null` from
/// these `@NonNull` interface methods is intentional test noise that the
/// gate does not flag.
final class StubMatchingCommandFactory implements FIXTranslator.MatchingCommandFactory {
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
