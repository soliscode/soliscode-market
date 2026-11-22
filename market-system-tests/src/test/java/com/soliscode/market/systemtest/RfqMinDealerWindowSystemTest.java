/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-RFQ-12: Min-dealer quote-window (W-2).
///
/// T-0161 (Feature 039): migrated off the boot-time `topology-a-min-dealer`
/// profile. Runs against the shared `topology-a` context, where MSFT is
/// assigned to the no-override `MDGRP` instrument group. `@BeforeEach`
/// switches that group to `MIN_DEALER` (min-dealers=2) with a 10s outer-bound
/// window **at runtime** via the Feature 033 instrument-group admin path
/// (`InstrumentGroupService.updateGroup`); `@AfterEach` reverts the group to
/// the venue default (TIMER). The resolver rebuilds MSFT on the group change,
/// and the per-instrument window strategy then closes MSFT's window on the
/// 2nd tradeable quote, well before the 10s timer.
@Tag("system")
class RfqMinDealerWindowSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);
    private static final String GROUP = "MDGRP";
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:min-dealer");

    /// T-0301: a dealer may not reuse a QuoteID (one id space per session), so each test instance,
    /// and each rerun, quotes with ids of its own.
    private final String q7301 = "7301-" + UUID.randomUUID().toString().substring(0, 8);
    private final String q7302 = "7302-" + UUID.randomUUID().toString().substring(0, 8);

    /// Switches MSFT's group to MIN_DEALER=2 with a 10s outer window so the
    /// early close (on the 2nd quote) is distinguishable from the timer.
    @BeforeEach
    void enableMinDealer(final @Autowired InstrumentGroupService groupService) throws Exception {
        groupService.updateGroup(GROUP, new GroupUpdate(
                null, FieldOverride.keep(),
                FieldOverride.set(Duration.ofSeconds(10)),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(RfqWindowType.MIN_DEALER),
                FieldOverride.set(2)),
                ADMIN, "enable MIN_DEALER for min-dealer test").get();
    }

    /// Reverts MSFT's group to the venue default (TIMER) so sibling tests in
    /// the shared context are unaffected.
    @AfterEach
    void revertGroup(final @Autowired InstrumentGroupService groupService) throws Exception {
        groupService.updateGroup(GROUP, new GroupUpdate(
                null, FieldOverride.keep(),
                FieldOverride.clear(),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.clear(),
                FieldOverride.clear()),
                ADMIN, "revert MIN_DEALER after min-dealer test").get();
    }

    @Test
    @DisplayName("rfq min dealer window strategy picks best subset")
    void rfqMinDealerWindowStrategyPicksBestSubset() throws Exception {
        ArtioFixTestClient dealer1 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        ArtioFixTestClient dealer2 = additionalArtioOrderEntryClient("ARTIOCLIENT3");
        artioOrderEntryClient.clearCaptured();

        String quoteReqId = uniqueId();

        long start = System.currentTimeMillis();
        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(quoteReqId).symbol("MSFT").side('1').orderQty(100)
                .build());

        FixView broadcast1 = dealer1.awaitMessage("R", LONG_TIMEOUT);
        FixView broadcast2 = dealer2.awaitMessage("R", LONG_TIMEOUT);
        assertThat(broadcast1).isNotNull();
        assertThat(broadcast2).isNotNull();

        dealer1.clearCaptured();
        dealer2.clearCaptured();

        // Dealer 1 quotes TRADEABLE
        dealer1.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast1.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(q7301).symbol("MSFT")
                .bidPx("10").offerPx("15").orderQty(100)
                .quoteType(1)
                .build());
        assertThat(dealer1.awaitMessage("AI", TIMEOUT)).isNotNull();

        // Dealer 2 quotes TRADEABLE — second tradeable closes the window under
        // MIN_DEALER=2, well before the 10s timer outer bound.
        dealer2.clearCaptured();
        dealer2.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast2.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(q7302).symbol("MSFT")
                .bidPx("11").offerPx("13").orderQty(100)
                .quoteType(1)
                .build());
        assertThat(dealer2.awaitMessage("AI", TIMEOUT).getString(297)).isEqualTo("0");

        // T-0305: the second tradeable quote closed quoting (W-2): a revision is now refused.
        String revision = "7303-" + UUID.randomUUID().toString().substring(0, 8);
        dealer1.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast1.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(revision).symbol("MSFT")
                .bidPx("10").offerPx("12").orderQty(100)
                .quoteType(1)
                .build());
        long revisionDeadline = System.nanoTime() + TIMEOUT.toNanos();
        FixView refusedRevision = null;
        while (refusedRevision == null && System.nanoTime() < revisionDeadline) {
            for (final FixView m : dealer1.capturedMessages()) {
                if ("AI".equals(m.msgType()) && m.isSetField(FixTags.QUOTE_ID)
                        && revision.equals(m.getString(FixTags.QUOTE_ID))) {
                    refusedRevision = m;
                }
            }
            java.util.concurrent.locks.LockSupport.parkNanos(20_000_000L);
        }
        assertThat(refusedRevision).as("the revision is answered").isNotNull();
        assertThat(refusedRevision.getString(297)).isEqualTo("5");
        assertThat(refusedRevision.getString(FixTags.TEXT)).isEqualTo("Quote window has closed");

        // Requester HIT_LIFT on dealer 2's better quote (ask 13)
        String hitId = "HIT-" + UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create()
                .quoteReqId(quoteReqId).quoteRespId(hitId)
                .quoteId(artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, "13", LONG_TIMEOUT)).quoteRespType(1)
                .build());

        FixView fill = RfqScenarios.awaitWith(artioOrderEntryClient, "8", FixTags.CL_ORD_ID, hitId, LONG_TIMEOUT);
        assertThat(fill).isNotNull();
        assertThat(fill.getString(FixTags.LAST_PX)).as("the best of the two quotes").isEqualTo("13");

        long elapsed = System.currentTimeMillis() - start;
        assertThat(elapsed)
                .as("MIN_DEALER=2 window should close on 2nd tradeable quote, "
                        + "well before the 10s timer outer bound")
                .isLessThan(9_000);
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
