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
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0175 — Topology A system test for the FIX 5.0 `35=BW` REPLAY carrier on a
/// **FIXT.1.1** session. The incremental topology runs
/// `market.market-data.profile.recovery-mode = REPLAY`; a FIXT.1.1 subscriber
/// that "missed" a contiguous run of `35=X` sends an `ApplicationMessageRequest
/// (35=BW)` carrying an `ApplBegSeqNum (1182)` / `ApplEndSeqNum (1183)` range,
/// and the venue acknowledges with a `35=BX ApplicationMessageRequestAck` and
/// re-streams the retained `35=X` in `RptSeq` order — the 5.0-native counterpart
/// of `MarketDataReplaySystemTest`'s `35=V` carrier.
///
/// Registered in `ForkGroup4Suite` (colocated with the incremental MD tests).
class MarketDataFixt11ReplaySystemTest extends IncrementalTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Test
    @DisplayName("fixt 11 application message request re streams retained range in order")
    void fixt11ApplicationMessageRequestReStreamsRetainedRangeInOrder() {
        final ArtioMarketDataTestClient fixtClient =
                additionalFixtMarketDataClient("ARTIOFIXTMD", "9");
        assertThat(fixtClient.sessionId()).startsWith("FIXT.1.1:");

        fixtClient.subscribeIncremental("AAPL");
        fixtClient.awaitSnapshot("AAPL", TIMEOUT); // initial 35=W baseline

        // Build a contiguous incremental run — three resting bids → three 35=X
        // with monotonic RptSeq.
        final String[] prices = {"98", "97", "96"};
        final int[] seqs = new int[prices.length];
        for (int i = 0; i < prices.length; i++) {
            final String id = UUID.randomUUID().toString().substring(0, 8);
            artioOrderEntryClient.send(limitOrder(id, "AAPL", '1', "30", prices[i]));
            artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
            final FixView x = fixtClient.awaitIncremental("AAPL", TIMEOUT);
            seqs[i] = x.getInt(FixTags.RPT_SEQ);
        }
        assertThat(seqs[1]).isEqualTo(seqs[0] + 1);
        assertThat(seqs[2]).isEqualTo(seqs[1] + 1);

        // The client "missed" seqs[0..2] — request a REPLAY of that range over
        // the FIX 5.0 35=BW carrier (the originals were already consumed, so the
        // next 35=X arrivals are the replayed copies).
        fixtClient.requestReplayApplicationMessage("AAPL", seqs[0], seqs[2]);

        // The venue acknowledges with a spec-accurate 35=BX: ApplResponseType=0
        // (proceeding) and the NoApplIDs group echoing RefApplID(1355)=Symbol.
        final FixView ack = fixtClient.awaitApplicationMessageAck(TIMEOUT);
        assertThat(ack.getString(FixTags.MSG_TYPE)).isEqualTo("BX");
        assertThat(ack.getInt(1348)).as("ApplResponseType = request proceeding").isZero();
        assertThat(ack.getString(1355)).as("RefApplID echoes the instrument stream").isEqualTo("AAPL");

        // ...then re-streams the retained 35=X in RptSeq order — no gaps.
        final FixView r0 = fixtClient.awaitIncremental("AAPL", TIMEOUT);
        final FixView r1 = fixtClient.awaitIncremental("AAPL", TIMEOUT);
        final FixView r2 = fixtClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(r0.getString(FixTags.MSG_TYPE)).isEqualTo("X");
        assertThat(r0.getInt(FixTags.RPT_SEQ)).isEqualTo(seqs[0]);
        assertThat(r1.getInt(FixTags.RPT_SEQ)).isEqualTo(seqs[1]);
        assertThat(r2.getInt(FixTags.RPT_SEQ)).isEqualTo(seqs[2]);

        // ...and a 35=BY ApplicationMessageReport completes the retransmission:
        // ApplReportType(1426)=3 with ApplLastSeqNum(1357) = the last replayed RptSeq.
        final FixView report = fixtClient.awaitApplicationMessageReport(TIMEOUT);
        assertThat(report.getString(FixTags.MSG_TYPE)).isEqualTo("BY");
        assertThat(report.getInt(1426)).as("ApplReportType = ApplLastSeqNum").isEqualTo(3);
        assertThat(report.getString(1355)).isEqualTo("AAPL");
        assertThat(report.getInt(1357)).as("ApplLastSeqNum = last replayed RptSeq").isEqualTo(seqs[2]);

        // The live incremental stream resumes contiguously.
        final String resumeId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(limitOrder(resumeId, "AAPL", '1', "30", "95"));
        artioOrderEntryClient.awaitExecReport(resumeId, TIMEOUT);
        final FixView resumed = fixtClient.awaitIncremental("AAPL", TIMEOUT);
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
