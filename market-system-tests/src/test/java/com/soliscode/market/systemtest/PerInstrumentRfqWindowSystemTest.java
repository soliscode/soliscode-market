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
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.InstrumentUpdate;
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

/// T-0162 (Feature 033): per-instrument (Tier 1) effective-config override
/// wins over the group tier at runtime, end-to-end over the FIX wire.
///
/// Runs against the shared `topology-a` context where MSFT is assigned to the
/// `MDGRP` instrument group. `@BeforeEach` sets the **group** tier to a plain
/// 30s TIMER (which would never close early on quote count) and then sets a
/// **per-instrument** override on MSFT to `MIN_DEALER` (min-dealers=2) with a
/// 10s outer window — via `InstrumentService.updateInstrument`, the
/// `UPDATE_INSTRUMENT` admin path. The resolver rebuilds MSFT on the
/// instrument change, and the per-instrument window strategy closes MSFT's
/// window on the 2nd tradeable quote — proving the instrument tier won over
/// the group's TIMER. `@AfterEach` clears both overrides so sibling tests in
/// the shared context (notably `RfqMinDealerWindowSystemTest`, which drives
/// MSFT off the *group* tier) see the venue default again.
@Tag("system")
class PerInstrumentRfqWindowSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);
    private static final String GROUP = "MDGRP";
    private static final String SYMBOL = "MSFT";
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:per-instrument");

    /// T-0301: a dealer may not reuse a QuoteID (one id space per session), so each test instance,
    /// and each rerun, quotes with ids of its own.
    private final String q8301 = "8301-" + UUID.randomUUID().toString().substring(0, 8);
    private final String q8302 = "8302-" + UUID.randomUUID().toString().substring(0, 8);

    /// Group tier = TIMER 30s (would not close early); instrument tier =
    /// MIN_DEALER=2 / 10s (must win).
    @BeforeEach
    void setOverrides(final @Autowired InstrumentGroupService groupService,
                      final @Autowired InstrumentService instrumentService) throws Exception {
        groupService.updateGroup(GROUP, new GroupUpdate(
                null, FieldOverride.keep(),
                FieldOverride.set(Duration.ofSeconds(30)),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(RfqWindowType.TIMER),
                FieldOverride.keep()),
                ADMIN, "group tier TIMER 30s for per-instrument test").get();

        int instrumentId = instrumentService.resolveInstrumentId(SYMBOL);
        instrumentService.updateInstrument(instrumentId, rfqOverride(
                FieldOverride.set(Duration.ofSeconds(10)),
                FieldOverride.set(RfqWindowType.MIN_DEALER),
                FieldOverride.set(2)),
                ADMIN, "instrument tier MIN_DEALER=2 for per-instrument test").get();
    }

    /// Clears both the per-instrument and the group override so sibling tests
    /// in the shared context are unaffected.
    @AfterEach
    void clearOverrides(final @Autowired InstrumentGroupService groupService,
                        final @Autowired InstrumentService instrumentService) throws Exception {
        int instrumentId = instrumentService.resolveInstrumentId(SYMBOL);
        instrumentService.updateInstrument(instrumentId, rfqOverride(
                FieldOverride.clear(), FieldOverride.clear(), FieldOverride.clear()),
                ADMIN, "clear instrument override after per-instrument test").get();

        groupService.updateGroup(GROUP, new GroupUpdate(
                null, FieldOverride.keep(),
                FieldOverride.clear(),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.clear(),
                FieldOverride.clear()),
                ADMIN, "revert group after per-instrument test").get();
    }

    @Test
    @DisplayName("per instrument min dealer override wins over group timer")
    void perInstrumentMinDealerOverrideWinsOverGroupTimer() throws Exception {
        ArtioFixTestClient dealer1 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        ArtioFixTestClient dealer2 = additionalArtioOrderEntryClient("ARTIOCLIENT3");
        artioOrderEntryClient.clearCaptured();

        String quoteReqId = uniqueId();

        long start = System.currentTimeMillis();
        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(quoteReqId).symbol(SYMBOL).side('1').orderQty(100)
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
                .quoteId(q8301).symbol(SYMBOL)
                .bidPx("10").offerPx("15").orderQty(100)
                .quoteType(1)
                .build());
        assertThat(dealer1.awaitMessage("AI", TIMEOUT)).isNotNull();

        // Dealer 2 quotes TRADEABLE — the 2nd tradeable quote closes the window
        // under the per-instrument MIN_DEALER=2 override, well before the
        // group's 30s TIMER would have.
        dealer2.clearCaptured();
        dealer2.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast2.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(q8302).symbol(SYMBOL)
                .bidPx("11").offerPx("13").orderQty(100)
                .quoteType(1)
                .build());
        assertThat(dealer2.awaitMessage("AI", TIMEOUT)).isNotNull();

        // Requester HIT_LIFT on dealer 2's better quote (ask 13)
        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create()
                .quoteReqId(quoteReqId)
                .quoteId(artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, "13", LONG_TIMEOUT)).quoteRespType(1)
                .build());

        FixView fill = artioOrderEntryClient.awaitMessage("8", LONG_TIMEOUT);
        assertThat(fill).isNotNull();

        long elapsed = System.currentTimeMillis() - start;
        assertThat(elapsed)
                .as("per-instrument MIN_DEALER=2 must close on the 2nd quote, "
                        + "well before the group's 30s TIMER")
                .isLessThan(9_000);
    }

    private static InstrumentUpdate rfqOverride(final FieldOverride<Duration> window,
                                                final FieldOverride<RfqWindowType> windowType,
                                                final FieldOverride<Integer> minDealers) {
        return new InstrumentUpdate(
                null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(),   // tradingScheduleJson
                window,                 // rfqQuoteWindow
                FieldOverride.keep(),   // rfqDealers
                FieldOverride.keep(),   // priceBandJson
                FieldOverride.keep(),   // riskLimits
                FieldOverride.keep(),   // sessionTypeEligibility
                windowType,             // rfqQuoteWindowType
                minDealers);            // rfqMinDealers
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
