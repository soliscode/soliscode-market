/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.IncrementalTopologyASystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0169 — Topology A system test for `MarketDataProfile.RecoveryMode.REPLAY`.
///
/// The incremental topology runs with `market.market-data.profile.recovery-mode
/// = REPLAY`, so the venue retains recent `35=X` incremental bodies per
/// instrument. This exercises the full client-driven recovery protocol over the
/// FIX wire: a subscriber that "missed" a contiguous run of `35=X` sends a
/// `MarketDataRequest (35=V)` carrying an `ApplBegSeqNo (1182)` / `ApplEndSeqNo
/// (1183)` range; the venue re-streams the retained deltas in `RptSeq` order,
/// and the live stream then resumes contiguously.
///
/// The aged-out → snapshot fallback is unit-covered by `MdFixAcceptorBridgeTest`
/// (a tiny ring makes the fallback deterministic); here the ring is large enough
/// that the requested range is always retained.
class MarketDataReplaySystemTest extends IncrementalTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// gap → replay → contiguous resume: capture a contiguous `35=X` run, request
    /// a replay of that range, and assert the retained deltas are re-streamed in
    /// `RptSeq` order, after which the live stream resumes with the next
    /// contiguous sequence.
    @Test
    @DisplayName("replay request re streams retained range in order then stream resumes")
    void replayRequestReStreamsRetainedRangeInOrderThenStreamResumes() throws Exception {
        artioMarketDataClient.subscribeIncremental("AAPL");
        artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT); // initial 35=W baseline

        // Build a contiguous incremental run: three resting bids at descending
        // prices, each a distinct book change → one 35=X with a monotonic RptSeq.
        final String[] prices = {"98", "97", "96"};
        final int[] seqs = new int[prices.length];
        for (int i = 0; i < prices.length; i++) {
            final String id = UUID.randomUUID().toString().substring(0, 8);
            artioOrderEntryClient.send(limitOrder(id, "AAPL", '1', "30", prices[i]));
            artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
            final FixView x = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
            seqs[i] = x.getInt(FixTags.RPT_SEQ);
        }
        // Per-instrument RptSeq is contiguous across the three book changes.
        assertThat(seqs[1]).isEqualTo(seqs[0] + 1);
        assertThat(seqs[2]).isEqualTo(seqs[1] + 1);

        // The client "missed" seqs[0..2]; it requests a REPLAY of that range.
        // (The original 35=X were already consumed above, so the incremental
        // queue is empty and the next arrivals are the replayed copies.)
        artioMarketDataClient.requestReplay("AAPL", seqs[0], seqs[2]);

        // The venue re-streams the retained 35=X in RptSeq order — no gaps.
        final FixView r0 = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        final FixView r1 = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        final FixView r2 = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(r0.getString(FixTags.MSG_TYPE)).isEqualTo("X");
        assertThat(r0.getInt(FixTags.RPT_SEQ)).isEqualTo(seqs[0]);
        assertThat(r1.getInt(FixTags.RPT_SEQ)).isEqualTo(seqs[1]);
        assertThat(r2.getInt(FixTags.RPT_SEQ)).isEqualTo(seqs[2]);

        // The live incremental stream resumes contiguously: a fresh book change
        // produces the next sequence after the original run.
        final String resumeId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(limitOrder(resumeId, "AAPL", '1', "30", "95"));
        artioOrderEntryClient.awaitExecReport(resumeId, TIMEOUT);
        final FixView resumed = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(resumed.getString(FixTags.MSG_TYPE)).isEqualTo("X");
        assertThat(resumed.getInt(FixTags.RPT_SEQ)).isEqualTo(seqs[2] + 1);
    }

    private static Encoder limitOrder(final String clOrdId, final String symbol,
                                      final char side, final String qty, final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol(symbol)
                .side(side)
                .orderType('2')
                .quantity(qty)
                .price(price)
                .build();
    }
}
