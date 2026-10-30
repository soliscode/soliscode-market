package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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

/// T-0280: QuoteType (tag 537) reaches the RFQ engine as market-rfq's codes, 0 indicative and 1
/// tradeable, and a Quote without it takes `market.rfq.quote-type.default-value` (the profile's,
/// and the default, TRADEABLE). A requester cannot hit an indicative quote, and can hit a tradeable
/// one.
///
/// Runs against the shared `topology-a` context. MSFT's group (`MDGRP`) gets a 12 s TIMER window
/// for the test, so both quotes arrive while it is open even when the RFQ response poller is slow
/// (it waits up to 5 s on events for dealers that earlier tests disconnected); `@AfterEach` reverts
/// it.
@Tag("system")
class RfqQuoteTypeSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Duration WINDOW = Duration.ofSeconds(12);
    private static final String GROUP = "MDGRP";
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:quote-type");

    /// T-0301: a dealer may not reuse a QuoteID (one id space per session), so each test instance,
    /// and each rerun, quotes with ids of its own.
    private final String q7411 = "7411-" + UUID.randomUUID().toString().substring(0, 8);
    private final String q7412 = "7412-" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void longerWindow(final @Autowired InstrumentGroupService groupService) throws Exception {
        groupService.updateGroup(GROUP, new GroupUpdate(
                null, FieldOverride.keep(),
                FieldOverride.set(WINDOW),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(RfqWindowType.TIMER),
                FieldOverride.keep()),
                ADMIN, "longer quote window for the quote-type test").get();
    }

    @AfterEach
    void revertGroup(final @Autowired InstrumentGroupService groupService) throws Exception {
        groupService.updateGroup(GROUP, new GroupUpdate(
                null, FieldOverride.keep(),
                FieldOverride.clear(),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.clear(),
                FieldOverride.keep()),
                ADMIN, "revert after the quote-type test").get();
    }

    @Test
    void anIndicativeQuote_cannotBeHit_aQuoteWithoutQuoteTypeIsTradeable_andCan() throws Exception {
        ArtioFixTestClient indicativeDealer = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        ArtioFixTestClient defaultDealer = additionalArtioOrderEntryClient("ARTIOCLIENT3");
        // Drop anything earlier tests left on the dealers' sessions.
        indicativeDealer.clearCaptured();
        defaultDealer.clearCaptured();
        String quoteReqId = UUID.randomUUID().toString().substring(0, 8);
        long sent = System.nanoTime();
        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(quoteReqId).symbol("MSFT").side('1').orderQty(100).build());
        FixView broadcast1 = indicativeDealer.awaitMessage("R", TIMEOUT);
        FixView broadcast2 = defaultDealer.awaitMessage("R", TIMEOUT);
        indicativeDealer.clearCaptured();
        defaultDealer.clearCaptured();

        indicativeDealer.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast1.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(q7411).symbol("MSFT").bidPx("10").offerPx("11").orderQty(100)
                .quoteType(0)
                .build());
        defaultDealer.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast2.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(q7412).symbol("MSFT").bidPx("10").offerPx("15").orderQty(100)
                .build());
        assertThat(accepted(indicativeDealer, q7411)).as("the indicative quote accepted").isTrue();
        assertThat(accepted(defaultDealer, q7412)).as("the quote without QuoteType accepted").isTrue();

        // The window closes; with a tradeable quote among them, the quotes are presented.
        LockSupport.parkNanos(Math.max(0, sent + WINDOW.toNanos() + Duration.ofSeconds(1).toNanos()
                - System.nanoTime()));
        String indicative = artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, "11", TIMEOUT);
        String tradeable = artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, "15", TIMEOUT);
        artioOrderEntryClient.clearCaptured();

        // T-0303: a refused acceptance is an ExecutionReport reject (150=8) echoing its QuoteRespID.
        String refusedHit = "HIT-I-" + UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create().quoteRespId(refusedHit)
                .quoteReqId(quoteReqId).quoteId(indicative).quoteRespType(1).build());
        FixView refused = awaitReport(refusedHit);
        assertThat(refused.getString(FixTags.EXEC_TYPE)).as("no fill against the indicative quote").isEqualTo("8");

        String hit = "HIT-T-" + UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create().quoteRespId(hit)
                .quoteReqId(quoteReqId).quoteId(tradeable).quoteRespType(1).build());
        assertThat(awaitReport(hit).getString(FixTags.EXEC_TYPE))
                .as("the fill against the quote without QuoteType (tradeable by default)").isEqualTo("F");
    }

    /// Whether the dealer's quote was accepted: QuoteStatus (297) 0 on the QuoteStatusReport that
    /// names its QuoteID (117). Other reports on the session are skipped, such as the RFQ broadcast
    /// (QuoteStatus pending, no QuoteID).
    private FixView awaitReport(final String clOrdId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (FixView m : artioOrderEntryClient.capturedMessages()) {
                if ("8".equals(m.msgType()) && m.isSetField(FixTags.CL_ORD_ID)
                        && clOrdId.equals(m.getString(FixTags.CL_ORD_ID))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no ExecutionReport for " + clOrdId);
    }

    private static boolean accepted(final ArtioFixTestClient dealer, final String quoteId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (FixView m : dealer.capturedMessages()) {
                if ("AI".equals(m.msgType()) && m.isSetField(FixTags.QUOTE_ID)
                        && quoteId.equals(m.getString(FixTags.QUOTE_ID)) && m.isSetField(FixTags.QUOTE_STATUS)) {
                    return m.getInt(FixTags.QUOTE_STATUS) == 0;
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
        return false;
    }
}
