/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventCodec;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.TradingState;

/// `MatchingEventListener` registered on the **primary** side (Topology
/// B/C primary; optionally Topology A primary when running with a relay
/// channel). Encodes each matching event via `MatchingEventCodec` and
/// publishes a `MATCHING_EVENT` frame on the relay channel.
///
/// Lease-gated: publishing is suppressed when the local process does not
/// hold the market-data lease, matching the standby-suppresses-publishing
/// invariant of the F-026 primary path.
///
/// Allocation policy: a single pre-allocated scratch buffer is reused for
/// every encode. Buffer sizing follows `MatchingEventCodec.bookDeltaMaxSize`
/// / `bookChangedMaxSize`, taking the max so either event type fits.
/// Zero heap allocation per event on the calling thread.
///
/// Thread safety: single-threaded. Owned by whichever thread drives the
/// broker — the MD event pump thread (T-0143 / ADR-033).
public final class RelayMatchingEventPublisher implements MatchingEventListener {

    private final RelayPublisher relayPublisher;
    private final MarketDataLeaseHolder leaseHolder;
    private final MatchingEventCodec codec = new MatchingEventCodec();
    private final byte[] scratch;

    /// Creates a publisher that encodes matching events and forwards them to
    /// the relay channel while the lease is held.
    ///
    /// @param relayPublisherArg target relay-channel publisher
    /// @param leaseHolderArg    lease holder gating publishes
    /// @param maxDeltaEntries   maximum per-instrument delta entries
    ///                          (used to size the scratch buffer)
    /// @param maxDepth          maximum per-side depth for snapshots
    public RelayMatchingEventPublisher(final RelayPublisher relayPublisherArg,
                                       final MarketDataLeaseHolder leaseHolderArg,
                                       final int maxDeltaEntries,
                                       final int maxDepth) {
        this.relayPublisher = relayPublisherArg;
        this.leaseHolder = leaseHolderArg;
        int deltaBytes = MatchingEventCodec.bookDeltaMaxSize(maxDeltaEntries);
        int snapshotBytes = MatchingEventCodec.bookChangedMaxSize(maxDepth);
        int securityStateBytes = MatchingEventCodec.SECURITY_STATE_BODY_BYTES;
        int tradeBytes = MatchingEventCodec.TRADE_BODY_BYTES;
        int systemEventBytes = MatchingEventCodec.SYSTEM_EVENT_BODY_BYTES;
        int max = Math.max(Math.max(deltaBytes, snapshotBytes), securityStateBytes);
        max = Math.max(max, tradeBytes);
        this.scratch = new byte[Math.max(max, systemEventBytes)];
    }

    @Override
    public void onBookDelta(final int instrumentId, final BookDelta delta) {
        if (!leaseHolder.isHeld()) {
            return;
        }
        int length = codec.encodeBookDelta(delta, scratch, 0);
        relayPublisher.publishMatchingEvent(instrumentId, delta.sequenceNumber(),
                scratch, 0, length);
    }

    @Override
    public void onBookChanged(final int instrumentId, final BookChanged book) {
        if (!leaseHolder.isHeld()) {
            return;
        }
        int length = codec.encodeBookChanged(book, scratch, 0);
        relayPublisher.publishMatchingEvent(instrumentId, book.sequenceNumber(),
                scratch, 0, length);
    }

    /// T-0035 sub-scope A: publish per-instrument trading-state transitions
    /// as `MATCHING_EVENT` frames so the standby decodes them via the codec
    /// and the standby's broker fans to `MdFixAcceptorBridge.onSecurityState`.
    /// The frame's `seq` carries `eventTimeNanos` so the relay's RptSeq
    /// stamping stays monotonic; the body re-encodes all five fields.
    @Override
    public void onSecurityState(final int instrumentId, final TradingState state,
                                final int reasonCode, final long eventTimeNanos) {
        if (!leaseHolder.isHeld()) {
            return;
        }
        int length = codec.encodeSecurityState(instrumentId, state, reasonCode,
                eventTimeNanos, scratch, 0);
        relayPublisher.publishMatchingEvent(instrumentId, eventTimeNanos,
                scratch, 0, length);
    }

    /// T-0116: publish continuous-trading fills as `MATCHING_EVENT` frames
    /// so the standby decodes them via the codec and the standby's broker
    /// fans to `MdFixAcceptorBridge.onTrade` → 35=X. Frame `seq` carries
    /// the `tradeId` (monotonic per-instrument) so the relay's RptSeq
    /// stamping stays monotonic.
    @Override
    public void onTrade(final int instrumentId, final long tradeId,
                        final long price, final long quantity,
                        final boolean aggressorIsBuy, final long executionTimeNanos) {
        if (!leaseHolder.isHeld()) {
            return;
        }
        int length = codec.encodeTrade(instrumentId, tradeId, price, quantity,
                aggressorIsBuy, executionTimeNanos, scratch, 0);
        relayPublisher.publishMatchingEvent(instrumentId, tradeId,
                scratch, 0, length);
    }

    /// T-0307 (ADR 049 §5): publish RFQ trade prints as `MATCHING_EVENT`
    /// frames of their own sub-type (`MatchingEventCodec.SUBTYPE_RFQ_TRADE`),
    /// so the relay's broker fans them to `onRfqTrade` and a relay of the
    /// previous release skips them. Lease-gated as [#onTrade]; frame `seq`
    /// carries the RFQ `tradeId`. The scratch buffer fits it (`TRADE_BODY_BYTES`).
    @Override
    public void onRfqTrade(final int instrumentId, final long tradeId,
                           final long price, final long quantity,
                           final boolean aggressorIsBuy, final long executionTimeNanos) {
        if (!leaseHolder.isHeld()) {
            return;
        }
        int length = codec.encodeRfqTrade(instrumentId, tradeId, price, quantity,
                aggressorIsBuy, executionTimeNanos, scratch, 0);
        relayPublisher.publishMatchingEvent(instrumentId, tradeId,
                scratch, 0, length);
    }

    /// T-0117: publish venue-wide system events as `MATCHING_EVENT` frames.
    /// SystemEvent has no instrumentId — using `0` as the frame key keeps
    /// the publisher API uniform with the per-instrument paths and the
    /// standby's broker fans the event venue-wide regardless.
    @Override
    public void onSystemEvent(final int eventCode, final long eventTimeNanos) {
        if (!leaseHolder.isHeld()) {
            return;
        }
        int length = codec.encodeSystemEvent(eventCode, eventTimeNanos, scratch, 0);
        relayPublisher.publishMatchingEvent(/*instrumentId=*/0, eventTimeNanos,
                scratch, 0, length);
    }
}
