package com.soliscode.market.systemtest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.SessionUpdate;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.OfflineSessions;
import com.soliscode.market.session.RfqLogonGate;
import com.soliscode.market.session.artiogen.builder.QuoteEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestRejectEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteStatusRequestEncoder;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteCancelBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0303 (RQ-3) over the FIX wire: the RFQ lifecycle as api-contracts "RFQ over FIX 4.4" gives it,
/// on a venue of its own with short timers (profile `topology-a-rfq-lifecycle`: quoting closes after
/// 2 s, the requester has 2 s to accept, an ExpireTime is capped at 4 s).
///
/// ARTIOCLIENT1 requests; ARTIOCLIENT2 and ARTIOCLIENT3 are the dealers of every instrument here.
/// Times sent to the venue are on its own clock, which the tests read.
@Tag("system")
class RfqLifecycleSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String VENUE = "MARKET";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final DateTimeFormatter UTC =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private static ConfigurableApplicationContext venue;
    private static int oePort;
    private static String aeronDirectory;
    private static ArtioFixTestClient requester;
    private static ArtioFixTestClient dealer;
    private static @Nullable ArtioFixTestClient otherDealer;

    @BeforeAll
    static void startTheVenue() throws Exception {
        oePort = SharedPortAllocator.allocate();
        venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-a", "topology-a-rfq-lifecycle")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.store-path=" + Files.createTempDirectory("rfq-lifecycle-dc-"),
                        "--market.transport.type=IN_PROCESS",
                        "--market.persistence.enabled=false",
                        "--market.metrics.enabled=false");
        venue.getBean(MarketStateManager.class).open();
        // Rule W-3: the requester closes RFQW3's window; the 4 s cap is its safety bound.
        venue.getBean(InstrumentGroupService.class).updateGroup("RFQW3GRP", new GroupUpdate(
                null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(RfqWindowType.REQUESTER_CLOSE),
                FieldOverride.keep()), Principal.SYSTEM, "T-0303 W-3").get();
        aeronDirectory = venue.getBean(MediaDriver.class).aeronDirectoryName();
        requester = client("ARTIOCLIENT1");
        dealer = client("ARTIOCLIENT2");
        otherDealer = client("ARTIOCLIENT3");
    }

    @AfterAll
    static void stopTheVenue() {
        for (ArtioFixTestClient client : new ArtioFixTestClient[] {requester, dealer, otherDealer}) {
            if (client != null) {
                client.stop();
            }
        }
        if (venue != null) {
            venue.close();
        }
    }

    @BeforeEach
    void clearCaptured() {
        if (otherDealer == null) {
            otherDealer = client("ARTIOCLIENT3");
        }
        for (ArtioFixTestClient c : new ArtioFixTestClient[] {requester, dealer, otherDealer}) {
            c.clearCaptured();
        }
    }

    // --- dealer pass and eager expiry ---

    @Test
    void whenEveryDealerPasses_theRfqEndsAtOnce() {
        String quoteReqId = id("PASS");
        String venueRfq = open(quoteReqId, "RFQPASS", null);
        venueRfq(otherDealer(), "RFQPASS");

        dealer.send(pass(venueRfq, "RFQPASS"));
        otherDealer().send(pass(venueRfq, "RFQPASS"));

        FixView ended = requester.awaitQuoteStatus(quoteReqId, "7", TIMEOUT);
        assertThat(ended.getString(FixTags.TEXT)).isEqualTo("No quotes");
    }

    // --- revision and withdrawal ---

    @Test
    void aRevision_replacesTheQuoteTheRequesterWasShown() {
        String quoteReqId = id("REV");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        dealer.send(quote(venueRfq, "RFQLIVE", id("A"), "12", null));
        String first = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        dealer.send(quote(venueRfq, "RFQLIVE", id("B"), "11", null));

        String second = requester.awaitPresentedQuoteId(quoteReqId, "11", TIMEOUT);
        assertThat(second).isNotEqualTo(first);
        FixView removed = awaitWith(requester, "AI", FixTags.QUOTE_ID, first);
        assertThat(removed.getString(297)).as("Removed from Market").isEqualTo("6");
    }

    @Test
    void aDealerWithdrawsOneQuote_andBothSidesAreTold() {
        String quoteReqId = id("WD");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        String own = id("W");
        dealer.send(quote(venueRfq, "RFQLIVE", own, "12", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        dealer.send(ArtioQuoteCancelBuilder.create().quoteReqId(venueRfq).quoteId(own).quoteCancelType(1).build());

        assertThat(awaitWith(dealer, "AI", 297, "1").getString(FixTags.QUOTE_ID)).isEqualTo(own);
        assertThat(awaitWith(requester, "AI", FixTags.QUOTE_ID, shown).getString(297)).isEqualTo("6");
    }

    // --- ValidUntilTime and ExpireTime ---

    @Test
    void aQuotePastItsValidUntilTime_expires_andCannotBeAccepted() {
        String quoteReqId = id("VUT");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        String own = id("V");
        dealer.send(quote(venueRfq, "RFQLIVE", own, "12", utc(venueNow() + 700)));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        FixView expired = awaitWith(requester, "AI", FixTags.QUOTE_ID, shown);
        assertThat(expired.getString(297)).as("Expired").isEqualTo("7");
        assertThat(awaitWith(dealer, "AI", 297, "7").getString(FixTags.QUOTE_ID)).isEqualTo(own);

        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(shown).quoteRespType(1).build());
        FixView refused = awaitWith(requester, "8", FixTags.CL_ORD_ID, respId);
        assertThat(refused.getString(FixTags.EXEC_TYPE)).isEqualTo("8");
        assertThat(refused.getString(40)).isEqualTo("D");
        assertThat(refused.getString(FixTags.TEXT)).startsWith("Quote no longer active");
    }

    @Test
    void theRequestsExpireTime_closesQuoting_andIsCappedAtFourSeconds() {
        String early = id("EXP");
        String expireTime = utc(venueNow() + 800);
        requester.send(request(early, "RFQPASS", expireTime));
        FixView ack = requester.awaitQuoteStatus(early, "0", TIMEOUT);
        assertThat(ack.getString(126)).as("the requested close").isEqualTo(expireTime);
        assertThat(requester.awaitQuoteStatus(early, "7", TIMEOUT).getString(FixTags.TEXT))
                .isEqualTo("No tradeable quotes received");

        String late = id("CAP");
        long sent = venueNow();
        requester.send(request(late, "RFQPASS", utc(sent + 60_000)));
        long close = Instant.from(UTC.parse(requester.awaitQuoteStatus(late, "0", TIMEOUT).getString(126)))
                .toEpochMilli();
        assertThat(close).as("max-timer-seconds 4").isBetween(sent + 3_000, sent + 5_000);
    }

    @Test
    void anExpireTimeAlreadyPast_isRefused() {
        String quoteReqId = id("PAST");
        requester.send(request(quoteReqId, "RFQPASS", utc(venueNow() - 1_000)));

        FixView refused = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, quoteReqId);
        assertThat(refused.getString(658)).as("Too Late to Enter").isEqualTo("4");
    }

    // --- selection timeout, SEALED, W-3 ---

    @Test
    void theSelectionTimeout_endsAnRfqTheRequesterLeftAlone() {
        String quoteReqId = id("SEL");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        dealer.send(quote(venueRfq, "RFQLIVE", id("S"), "12", null));

        FixView ended = requester.awaitQuoteStatus(quoteReqId, "7", TIMEOUT);
        assertThat(ended.getString(FixTags.TEXT)).isEqualTo("Selection timeout expired");
        FixView told = awaitWith(dealer, "AJ", FixTags.QUOTE_REQ_ID, venueRfq);
        assertThat(told.getString(694)).as("Expired").isEqualTo("3");
    }

    @Test
    void underSealed_quotesAreShownWhenQuotingCloses() {
        String quoteReqId = id("SEAL");
        String venueRfq = open(quoteReqId, "RFQSEAL", null);
        long sent = System.nanoTime();
        dealer.send(quote(venueRfq, "RFQSEAL", id("Z"), "12", null));
        awaitWith(dealer, "AI", 297, "0");

        LockSupport.parkNanos(Duration.ofMillis(800).toNanos());
        assertThat(requester.capturedMessages()).as("nothing shown before quoting closes")
                .noneMatch(m -> "S".equals(m.msgType()));

        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);
        assertThat(System.nanoTime() - sent).as("shown at the close").isGreaterThan(Duration.ofMillis(1_500).toNanos());
        hitAndAwaitFill(quoteReqId, shown);
    }

    @Test
    void underW3_quotingStaysOpenPastTheTimer_untilTheRequesterAccepts() {
        String quoteReqId = id("W3");
        String venueRfq = open(quoteReqId, "RFQW3", null);
        venueRfq(otherDealer(), "RFQW3");
        dealer.send(quote(venueRfq, "RFQW3", id("F"), "12", null));
        LockSupport.parkNanos(Duration.ofMillis(2_300).toNanos());

        otherDealer().send(quote(venueRfq, "RFQW3", id("G"), "11", null));
        assertThat(awaitWith(otherDealer(), "AI", FixTags.QUOTE_REQ_ID, venueRfq).getString(297))
                .as("still quoting after the 2 s timer").isEqualTo("0");

        hitAndAwaitFill(quoteReqId, requester.awaitPresentedQuoteId(quoteReqId, "11", TIMEOUT));
    }

    // --- disconnects and the instrument's halt ---

    @Test
    void theRequestersDisconnect_endsItsRfq_andTheDealersAreTold() {
        ArtioFixTestClient leaving = client("CODCLIENT1");
        try {
            String quoteReqId = id("DC1");
            leaving.send(request(quoteReqId, "RFQLIVE", null));
            String venueRfq = venueRfq(dealer, "RFQLIVE");

            leaving.stop();

            FixView told = awaitWith(dealer, "AJ", FixTags.QUOTE_REQ_ID, venueRfq);
            assertThat(told.getString(694)).as("Pass").isEqualTo("6");
            assertThat(told.getString(FixTags.TEXT)).isEqualTo("Requester disconnected");
        } finally {
            leaving.stop();
        }
    }

    @Test
    void aDealersDisconnect_withdrawsItsQuote_andItLogsOnAgain() {
        String quoteReqId = id("DC2");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        otherDealer().send(quote(venueRfq, "RFQLIVE", id("D"), "12", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        otherDealer().stop();
        otherDealer = null;

        FixView removed = awaitWith(requester, "AI", FixTags.QUOTE_ID, shown);
        assertThat(removed.getString(297)).as("Removed from Market").isEqualTo("6");
        assertThat(removed.getString(FixTags.TEXT)).isEqualTo("Quote withdrawn: the dealer disconnected");
        otherDealer = client("ARTIOCLIENT3");
    }

    /// Rule DC-2 with `rfqCancelOnDisconnect` off (set as the admin API sets it): the dealer's quote
    /// stays live while it is away and can be hit; its fill waits in its session held offline and
    /// reaches it when it logs on again (api-contracts, 10).
    @Test
    void aDealerAwayWithCancelOnDisconnectOff_keepsItsQuote_andGetsItsFillOnReturn() throws Exception {
        MembershipService membership = venue.getBean(MembershipService.class);
        membership.updateSession(VENUE, "ARTIOCLIENT3", new SessionUpdate(null, null, null, false),
                Principal.SYSTEM, "T-0303 rfq-cancel-on-disconnect off").get();
        otherDealer().stop();
        otherDealer = null;
        ResumingOrderEntryClient away = new ResumingOrderEntryClient("ARTIOCLIENT3", VENUE);
        try {
            assertThat(away.connect("localhost", oePort, true, TIMEOUT)).as("the dealer's logon").isTrue();
            ArtioVenueSessions.awaitAcquired(venue, VENUE, "ARTIOCLIENT3", TIMEOUT);
            String quoteReqId = id("AWAY");
            String venueRfq = open(quoteReqId, "RFQLIVE", null);
            String own = id("K");
            away.send(quote(venueRfq, "RFQLIVE", own, "12", null));
            String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

            away.logout();
            awaitHeld("ARTIOCLIENT3");
            assertThat(requester.capturedMessages()).as("the quote stays live")
                    .noneMatch(m -> "AI".equals(m.msgType()) && m.isSetField(FixTags.QUOTE_ID)
                            && shown.equals(m.getString(FixTags.QUOTE_ID)));
            hitAndAwaitFill(quoteReqId, shown);

            assertThat(away.reconnect("localhost", oePort, TIMEOUT)).as("the dealer logs on again").isTrue();
            ResumingOrderEntryClient.Report fill = away.awaitReport(own, 'F', TIMEOUT);
            assertThat(fill).as("the fill kept for it while it was away").isNotNull();
            assertThat(fill.possDup()).as("fetched by its resend request").isTrue();
        } finally {
            away.close();
            membership.updateSession(VENUE, "ARTIOCLIENT3", new SessionUpdate(null, null, null, true),
                    Principal.SYSTEM, "T-0303 restore").get();
        }
    }

    private static void awaitHeld(final String compId) {
        OfflineSessions offline = venue.getBean(OfflineSessions.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!offline.participants().contains(compId)) {
            assertThat(System.nanoTime()).as("%s's session is held offline", compId).isLessThan(deadline);
            LockSupport.parkNanos(10_000_000L);
        }
    }

    @Test
    void aHalt_endsTheInstrumentsRfqs_andNoneOpensWhileHalted() {
        String quoteReqId = id("HALT");
        String venueRfq = open(quoteReqId, "RFQHALT", null);
        AdminCommandRouter admin = venue.getBean(AdminCommandRouter.class);
        admin.route(new SimpleAdminCommand().withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
                .withInstrumentId(34).withCorrelationId(1L), "test-operator");
        try {
            FixView ended = requester.awaitQuoteStatus(quoteReqId, "6", TIMEOUT);
            assertThat(ended.getString(FixTags.TEXT)).isEqualTo("Instrument halted");
            assertThat(awaitWith(dealer, "AJ", FixTags.QUOTE_REQ_ID, venueRfq).getString(694)).isEqualTo("6");

            String whileHalted = id("HALTED");
            requester.send(request(whileHalted, "RFQHALT", null));
            assertThat(awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, whileHalted).getString(658))
                    .as("Exchange Closed").isEqualTo("2");
        } finally {
            admin.route(new SimpleAdminCommand().withCommandType(AdminCommandType.RESUME_INSTRUMENT.wireValue())
                    .withInstrumentId(34).withCorrelationId(2L), "test-operator");
        }
        // Once the instrument trades again, RFQs open on it again.
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        boolean reopened = false;
        while (!reopened && System.nanoTime() < deadline) {
            String again = id("RESUMED");
            requester.send(request(again, "RFQHALT", null));
            FixView answer = awaitEither(requester, again);
            reopened = "AI".equals(answer.msgType()) && "0".equals(answer.getString(297));
            if (!reopened) {
                LockSupport.parkNanos(50_000_000L);
            }
        }
        assertThat(reopened).as("an RFQ opens on RFQHALT after the resume").isTrue();
    }

    /// Rule DC-3: while a dealer's quotes are being withdrawn its logon is refused; once they are, it
    /// logs on.
    @Test
    void aDealersLogon_isRefusedWhileTheLogonGateIsShut() {
        RfqLogonGate gate = venue.getBean(RfqLogonGate.class);
        ArtioMarketAcceptor acceptor = venue.getBean("artioMarketAcceptor", ArtioMarketAcceptor.class);
        int dealerId = dealerIdOf("ARTIOCLIENT3");
        otherDealer().stop();
        otherDealer = null;
        // The venue handles the dealer's own disconnect first: its withdrawal opens the gate again.
        long settled = System.nanoTime() + TIMEOUT.toNanos();
        while (acceptor.isSessionRegistered(VENUE, "ARTIOCLIENT3") || gate.isPending(dealerId)) {
            assertThat(System.nanoTime()).as("the dealer's disconnect is handled").isLessThan(settled);
            LockSupport.parkNanos(10_000_000L);
        }
        gate.withdrawing(dealerId);
        ResumingOrderEntryClient refused = new ResumingOrderEntryClient("ARTIOCLIENT3", VENUE);
        try {
            refused.connect("localhost", oePort, true, Duration.ofSeconds(2));
            LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
            assertThat(acceptor.isSessionRegistered(VENUE, "ARTIOCLIENT3")).as("refused at logon").isFalse();
        } finally {
            refused.close();
            gate.withdrawn(dealerId);
        }
        otherDealer = client("ARTIOCLIENT3");
    }

    @SuppressWarnings("unchecked")
    private static int dealerIdOf(final String compId) {
        Integer id = ((Map<String, Integer>) venue.getBean("dealerIdMap", Map.class)).get(compId);
        if (id == null) {
            throw new IllegalStateException("no dealer id for " + compId);
        }
        return id;
    }

    /// The first QuoteStatusReport or QuoteRequestReject naming `quoteReqId`.
    private static FixView awaitEither(final ArtioFixTestClient c, final String quoteReqId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (FixView m : c.capturedMessages()) {
                if (("AI".equals(m.msgType()) || "AG".equals(m.msgType())) && m.isSetField(FixTags.QUOTE_REQ_ID)
                        && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no answer to " + quoteReqId);
    }

    // --- QuoteStatusRequest ---

    @Test
    void aStatusRequest_reportsTheLiveQuotes_asEachSessionKnowsThem() {
        String quoteReqId = id("QSR");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        String own = id("Q");
        dealer.send(quote(venueRfq, "RFQLIVE", own, "12", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        requester.send(statusRequest("SR-R-" + id(""), "RFQLIVE", shown));
        FixView toRequester = awaitWith(requester, "AI", FixTags.QUOTE_ID, shown);
        assertThat(toRequester.getString(649)).startsWith("SR-R-");
        assertThat(toRequester.getString(297)).isEqualTo("0");
        assertThat(toRequester.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(quoteReqId);

        dealer.send(statusRequest("SR-D-" + id(""), "RFQLIVE", own));
        FixView toDealer = awaitWith(dealer, "AI", 649, null);
        assertThat(toDealer.getString(FixTags.QUOTE_ID)).isEqualTo(own);
        assertThat(toDealer.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(venueRfq);

        String none = "SR-N-" + id("");
        requester.send(statusRequest(none, "RFQHALT", ""));
        assertThat(awaitWith(requester, "AI", 649, none).getString(297)).as("Quote Not Found").isEqualTo("9");
    }

    // --- helpers ---

    private static ArtioFixTestClient otherDealer() {
        ArtioFixTestClient c = otherDealer;
        if (c == null) {
            throw new IllegalStateException("ARTIOCLIENT3 is not logged on");
        }
        return c;
    }

    /// Opens an RFQ for 100 on `symbol` and returns the venue's RFQ id, from the first dealer's
    /// invitation.
    private static String open(final String quoteReqId, final String symbol, final @Nullable String expireTime) {
        requester.send(request(quoteReqId, symbol, expireTime));
        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        return venueRfq(dealer, symbol);
    }

    private static String venueRfq(final ArtioFixTestClient c, final String symbol) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            FixView last = null;
            for (FixView m : c.capturedMessages()) {
                if ("R".equals(m.msgType()) && symbol.equals(m.getString(FixTags.SYMBOL))) {
                    last = m;
                }
            }
            if (last != null) {
                return last.getString(FixTags.QUOTE_REQ_ID);
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no invitation on " + symbol);
    }

    /// The first message of `type` whose `tag` is `value` (any value when `null`).
    private static FixView awaitWith(final ArtioFixTestClient c, final String type, final int tag,
                                     final @Nullable String value) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (FixView m : c.capturedMessages()) {
                if (type.equals(m.msgType()) && m.isSetField(tag)
                        && (value == null || value.equals(m.getString(tag)))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no " + type + " with " + tag + "=" + value);
    }

    private static void hitAndAwaitFill(final String quoteReqId, final String venueQuote) {
        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(venueQuote).quoteRespType(1).build());
        assertThat(awaitWith(requester, "8", FixTags.CL_ORD_ID, respId).getString(FixTags.EXEC_TYPE)).isEqualTo("F");
    }

    private static QuoteRequestEncoder request(final String quoteReqId, final String symbol,
                                               final @Nullable String expireTime) {
        QuoteRequestEncoder enc = ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol(symbol)
                .side('1').orderQty(100).build();
        if (expireTime != null) {
            enc.relatedSymGroup(1).expireTime(expireTime.getBytes(StandardCharsets.US_ASCII));
        }
        return enc;
    }

    private static QuoteEncoder quote(final String venueRfq, final String symbol, final String quoteId,
                                      final String offer, final @Nullable String validUntil) {
        QuoteEncoder enc = ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(quoteId).symbol(symbol)
                .bidPx("1").offerPx(offer).orderQty(100).quoteType(1).build();
        if (validUntil != null) {
            enc.validUntilTime(validUntil.getBytes(StandardCharsets.US_ASCII));
        }
        return enc;
    }

    private static QuoteRequestRejectEncoder pass(final String venueRfq, final String symbol) {
        QuoteRequestRejectEncoder enc = new QuoteRequestRejectEncoder();
        enc.quoteReqID(venueRfq);
        enc.quoteRequestRejectReason(10);
        enc.relatedSymGroup(1).instrument().symbol(symbol);
        return enc;
    }

    private static QuoteStatusRequestEncoder statusRequest(final String id, final String symbol,
                                                           final String quoteId) {
        QuoteStatusRequestEncoder enc = new QuoteStatusRequestEncoder();
        enc.quoteStatusReqID(id);
        enc.instrument().symbol(symbol);
        if (!quoteId.isEmpty()) {
            enc.quoteID(quoteId);
        }
        return enc;
    }

    private static long venueNow() {
        return venue.getBean(VenueClock.class).millis();
    }

    private static String utc(final long epochMillis) {
        return UTC.format(Instant.ofEpochMilli(epochMillis));
    }

    private static ArtioFixTestClient client(final String compId) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", oePort, compId, VENUE,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDirectory);
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        ArtioVenueSessions.awaitAcquired(venue, VENUE, compId, TIMEOUT);
        return client;
    }

    private static String id(final String prefix) {
        return prefix + UUID.randomUUID().toString().substring(0, 8);
    }
}
