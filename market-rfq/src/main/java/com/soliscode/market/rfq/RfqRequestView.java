/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;

/// T-0355, ADR 065: a single request, or one line of an RFQ list, seen as a single request's
/// QuoteRequest under the RFQ id the engine gave it; reused for every request ([#wrap]). A line without
/// ExpireTime closes as if it had one `market.rfq.list.quote-window-seconds` from the request (the
/// command's logged time), where that is set. The requester is the engine's participant, which the
/// processor is given; the view names no participant of its own.
final class RfqRequestView implements RfqCommand {
    private final RfqEventPublisher publisher;
    private @Nullable RfqCommand request;
    private int line;
    private long rfqId;
    private long expireTimeMs;

    /// A view whose time is the publisher's command time.
    ///
    /// @param publisherArg the engine's publisher
    RfqRequestView(final RfqEventPublisher publisherArg) {
        this.publisher = publisherArg;
    }

    /// Wraps a request, or one line of a list (`lineArg` from 0; -1 for a single request).
    ///
    /// @param requestArg the request
    /// @param lineArg the line, or -1
    /// @param rfqIdArg the RFQ id the engine gave it
    /// @param windowSeconds a list line's quote window, seconds; 0 for none
    void wrap(final RfqCommand requestArg, final int lineArg, final long rfqIdArg, final int windowSeconds) {
        this.request = requestArg;
        this.line = lineArg;
        this.rfqId = rfqIdArg;
        if (lineArg < 0) {
            this.expireTimeMs = requestArg.expireTimeMs();
        } else {
            long sent = requestArg.lineExpireTimeMs(lineArg);
            this.expireTimeMs = sent != 0 || windowSeconds <= 0 ? sent
                : publisher.commandTimeMs() + windowSeconds * 1000L;
        }
    }

    private RfqCommand request() {
        RfqCommand wrapped = request;
        if (wrapped == null) {
            throw new IllegalStateException("No request wrapped");
        }
        return wrapped;
    }

    private boolean single() {
        return line < 0;
    }

    @Override public int commandType() { return 1; }
    @Override public int sessionId() { return request().sessionId(); }
    @Override public int side() { return single() ? request().side() : request().lineSide(line); }
    @Override public int timerType() { return 0; }
    @Override public int quoteType() {
        return single() ? request().quoteType() : request().lineQuoteType(line);
    }
    @Override public long rfqId() { return rfqId; }
    @Override public long quoteId() { return 0L; }
    @Override public int instrumentId() {
        return single() ? request().instrumentId() : request().lineInstrumentId(line);
    }
    @Override public long bidPrice() { return 0L; }
    @Override public long askPrice() { return 0L; }
    @Override public long bidQuantity() { return 0L; }
    @Override public long askQuantity() { return 0L; }
    @Override public long quantity() {
        return single() ? request().quantity() : request().lineQuantity(line);
    }
    @Override public long expireTimeMs() { return expireTimeMs; }
    @Override public int firmId() { return request().firmId(); }
    @Override public int accountId() {
        return single() ? request().accountId() : request().lineAccountId(line);
    }
    @Override public int namedDealerCount() {
        return single() ? request().namedDealerCount() : request().lineNamedDealerCount(line);
    }
    @Override public int namedDealer(final int index) {
        return single() ? request().namedDealer(index) : request().lineNamedDealer(line, index);
    }
}
