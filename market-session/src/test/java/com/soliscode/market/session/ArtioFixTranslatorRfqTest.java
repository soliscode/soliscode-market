/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.PartiesEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteCancelEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestRejectEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteResponseEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteStatusRequestEncoder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// [ArtioFixTranslator] on RFQ messages (Artio-native construction, T-0131). T-0301: the two id
/// spaces (each client's own ids; the venue's `R…` RFQ ids and `Q…` quote ids), the RFQ roles,
/// and who may act on an RFQ (ADR 047, api-contracts "RFQ over FIX 4.4").
@Tag("unit")
class ArtioFixTranslatorRfqTest {

    private static final int INSTRUMENT_ID = 1;
    private static final String QUOTE_REQ_ID = "QR-001";
    /// Sessions: 1 a requester, 2 a dealer, 3 another requester, 4 a requester only, 5 a dealer only.
    private static final int REQUESTER = 1;
    private static final int DEALER = 2;
    private static final int OTHER = 3;
    private static final int REQUESTER_ONLY = 4;
    private static final int DEALER_ONLY = 5;
    /// T-0353: the dealer's session after it has logged on again (DEALER1 under a new session id).
    private static final int DEALER_AGAIN = 12;
    /// The id the engine knows the dealer by.
    private static final int DEALER_ID = 0x10000001;
    /// T-0303: UTC timestamps for ExpireTime and ValidUntilTime.
    private static final String FUTURE = "20991231-00:00:00";
    private static final String PAST = "20000101-00:00:00";
    private static final long FUTURE_MS = 4_102_358_400_000L;

    @SuppressWarnings("NullAway")
    private ArtioFixTranslator translator;
    private final List<String> rejections = new ArrayList<>();
    private final SessionRegistry sessionRegistry = new SessionRegistry();
    private final KillSwitchRegistry killSwitch = new KillSwitchRegistry();
    private final InMemoryMembershipService membershipService = new InMemoryMembershipService();
    private int lastOrdRejReason = -1;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(INSTRUMENT_ID, "AAPL", 1, 0, 0, 1, 0, TradingMode.RFQ,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        membershipService.applyFirmCreated(
                new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);
        membershipService.applyAccountCreated(
                new Account(1, 1, "ACCT1", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);

        register(sessionRegistry, REQUESTER, "CLIENT1", RfqRole.BOTH);
        register(sessionRegistry, DEALER, "DEALER1", RfqRole.BOTH);
        register(sessionRegistry, OTHER, "CLIENT2", RfqRole.BOTH);
        register(sessionRegistry, REQUESTER_ONLY, "BUYSIDE", RfqRole.REQUESTER);
        register(sessionRegistry, DEALER_ONLY, "SELLSIDE", RfqRole.DEALER);

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(INSTRUMENT_ID, TradingState.CONTINUOUS);

        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, sessionRegistry,
                killSwitch,
                membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        translator = new ArtioFixTranslator(
                instrumentService, membershipService, sessionRegistry,
                new OrderContextStore(), preTradeValidator,
                new ArtioStubMatchingCommandFactory());
    }

    private static void register(final SessionRegistry registry, final int sessionId, final String compId,
            final RfqRole role) {
        registry.register(new SessionRegistry.SessionInfo(
                "MARKET", compId, 0, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true, role));
        registry.bindSessionId(sessionId, Objects.requireNonNull(registry.get("MARKET", compId)));
    }

    // ---------------------------------------------------------------- QuoteRequest

    @Test
    @DisplayName("a quote request opens an rfq")
    void aQuoteRequestOpensAnRfq() {
        RfqCommand cmd = Objects.requireNonNull(
                callQuoteRequest(REQUESTER, quoteRequest(QUOTE_REQ_ID, "AAPL", '1', 10L)));

        assertThat(rejections).isEmpty();
        assertThat(cmd.commandType()).isEqualTo(1);
        assertThat(cmd.instrumentId()).isEqualTo(INSTRUMENT_ID);
        assertThat(cmd.quantity()).isEqualTo(10L);
        assertThat(cmd.side()).as("buy").isEqualTo(0);
        assertThat(translator.rfqIds().rfq(cmd.rfqId())).isNotNull()
                .extracting(RfqIds.Rfq::quoteReqId).isEqualTo(QUOTE_REQ_ID);
    }

    /// T-0342: the QuoteType (537) the requester asks for reaches the engine; absent, 0xFF (the
    /// engine applies the venue's request default); any value but 0 or 1 is refused.
    @Test
    @DisplayName("a quote requests quote type is carried and an unknown one is refused")
    void aQuoteRequestsQuoteTypeIsCarriedAndAnUnknownOneIsRefused() {
        RfqCommand none = Objects.requireNonNull(callQuoteRequest(REQUESTER, quoteRequest("QR-T0", "AAPL", '1', 5L)));
        assertThat(none.quoteType()).as("absent").isEqualTo(0xFF);

        QuoteRequestEncoder indicative = quoteRequest("QR-T1", "AAPL", '1', 5L, 0);
        assertThat(Objects.requireNonNull(callQuoteRequest(REQUESTER, indicative)).quoteType()).isZero();

        QuoteRequestEncoder tradeable = quoteRequest("QR-T2", "AAPL", '1', 5L, 1);
        assertThat(Objects.requireNonNull(callQuoteRequest(REQUESTER, tradeable)).quoteType()).isEqualTo(1);
        assertThat(rejections).isEmpty();

        QuoteRequestEncoder counter = quoteRequest("QR-T3", "AAPL", '1', 5L, 3);
        assertThat(callQuoteRequest(REQUESTER, counter)).isNull();
        assertThat(rejections).singleElement().asString()
                .isEqualTo("AG:99:QuoteType (537) must be 0 (Indicative) or 1 (Tradeable): 3");
        assertThat(translator.rfqIds().requesterRfq(REQUESTER, "QR-T3")).as("its QuoteReqID not taken").isNull();
    }

    /// T-0311 (RQ-11): the dealer firms a request names (Parties, PartyRole 35, PartyIDSource D) reach
    /// the engine with the requester's firm, each once; other roles are ignored; a request naming none
    /// asks all.
    @Test
    @DisplayName("named dealer firms reach the engine each once with the requesters firm")
    void namedDealerFirmsReachTheEngineEachOnceWithTheRequestersFirm() {
        QuoteRequestEncoder enc = quoteRequest("QR-N1", "AAPL", '1', 5L);
        parties(enc, new String[] {"2", "D", "35"}, new String[] {"7", "D", "3"}, new String[] {"5", "D", "35"},
                new String[] {"2", "D", "35"});
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        RfqCommand cmd = Objects.requireNonNull(translator.translateQuoteRequest(
                f.buffer(), f.offset(), f.length(), REQUESTER, 9, "CLIENT1", null, rejectCallback()));

        assertThat(rejections).isEmpty();
        assertThat(cmd.firmId()).isEqualTo(9);
        assertThat(cmd.namedDealerCount()).isEqualTo(2);
        assertThat(List.of(cmd.namedDealer(0), cmd.namedDealer(1))).containsExactly(2, 5);

        RfqCommand all = Objects.requireNonNull(callQuoteRequest(REQUESTER, quoteRequest("QR-N2", "AAPL", '1', 5L)));
        assertThat(all.namedDealerCount()).as("asks all").isZero();
    }

    /// T-0311: a malformed named dealer is refused 658=99 before the QuoteReqID is taken.
    @Test
    @DisplayName("a malformed named dealer is refused 99 before its quote req id is taken")
    void aMalformedNamedDealerIsRefused99BeforeItsQuoteReqIdIsTaken() {
        QuoteRequestEncoder notD = quoteRequest("QR-B1", "AAPL", '1', 5L);
        parties(notD, new String[] {"2", "C", "35"});
        assertThat(callQuoteRequest(REQUESTER, notD)).isNull();

        QuoteRequestEncoder notAFirm = quoteRequest("QR-B2", "AAPL", '1', 5L);
        parties(notAFirm, new String[] {"DEALER2", "D", "35"});
        assertThat(callQuoteRequest(REQUESTER, notAFirm)).isNull();

        QuoteRequestEncoder tooBig = quoteRequest("QR-B3", "AAPL", '1', 5L);
        parties(tooBig, new String[] {"2147483648", "D", "35"});
        assertThat(callQuoteRequest(REQUESTER, tooBig)).isNull();

        QuoteRequestEncoder noRole = quoteRequest("QR-B4", "AAPL", '1', 5L);
        parties(noRole, new String[] {"2", "D", null});
        assertThat(callQuoteRequest(REQUESTER, noRole)).isNull();

        assertThat(rejections).containsExactly(
                "AG:99:PartyIDSource (447) of a named dealer must be D (the venue's firm id)",
                "AG:99:PartyID (448) of a named dealer must be a firm id: DEALER2",
                "AG:99:PartyID (448) of a named dealer must be a firm id: 2147483648",
                "AG:99:PartyRole (452) is required on each Parties entry");
        assertThat(translator.rfqIds().requesterRfq(REQUESTER, "QR-B1")).as("its QuoteReqID not taken").isNull();
    }

    /// T-0311: naming more dealer firms than the venue may invite is refused 658=8.
    @Test
    @DisplayName("naming more firms than the venues maximum is refused 8")
    void namingMoreFirmsThanTheVenuesMaximumIsRefused8() {
        translator.setMaxNamedDealers(2);
        QuoteRequestEncoder enc = quoteRequest("QR-M1", "AAPL", '1', 5L);
        parties(enc, new String[] {"2", "D", "35"}, new String[] {"3", "D", "35"}, new String[] {"4", "D", "35"});

        assertThat(callQuoteRequest(REQUESTER, enc)).isNull();
        assertThat(rejections).containsExactly("AG:8:More dealers named (3) than the venue's maximum (2)");
    }

    @Test
    @DisplayName("a sell request has domain side one")
    void aSellRequestHasDomainSideOne() {
        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(REQUESTER, quoteRequest("QR-SELL", "AAPL", '2', 5L)));
        assertThat(cmd.side()).isEqualTo(1);
    }

    @Test
    @DisplayName("an unknown symbol is refused with quote request reject 1")
    void anUnknownSymbolIsRefusedWithQuoteRequestReject1() {
        assertThat(callQuoteRequest(REQUESTER, quoteRequest(QUOTE_REQ_ID, "ZZZZ", '\0', 0L))).isNull();
        assertThat(rejections).singleElement().asString().startsWith("AG:1:").contains("Unknown symbol");
    }

    @Test
    @DisplayName("a quote req id is per session and a duplicate is refused")
    void aQuoteReqIdIsPerSessionAndADuplicateIsRefused() {
        seedRfq(REQUESTER, QUOTE_REQ_ID);

        assertThat(callQuoteRequest(REQUESTER, quoteRequest(QUOTE_REQ_ID, "AAPL", '1', 5L))).isNull();
        assertThat(rejections).singleElement().asString().startsWith("AG:99:").contains("Duplicate QuoteReqID");
        rejections.clear();

        assertThat(callQuoteRequest(OTHER, quoteRequest(QUOTE_REQ_ID, "AAPL", '1', 5L)))
                .as("another session's own id").isNotNull();
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("a dealer only session may not request")
    void aDealerOnlySessionMayNotRequest() {
        assertThat(callQuoteRequest(DEALER_ONLY, quoteRequest(QUOTE_REQ_ID, "AAPL", '1', 5L))).isNull();
        assertThat(rejections).singleElement().asString().as("Not Authorized to Request Quote").startsWith("AG:6:");
    }

    // ---------------------------------------------------------------- Quote

    @Test
    @DisplayName("a dealer quotes on the venues rfq id with its own alphanumeric quote id")
    void aDealerQuotesOnTheVenuesRfqIdWithItsOwnAlphanumericQuoteId() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);

        RfqCommand cmd = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));

        assertThat(rejections).isEmpty();
        assertThat(cmd.commandType()).isEqualTo(2);
        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.sessionId()).as("the engine's id for the dealer").isEqualTo(DEALER_ID);
        assertThat(translator.rfqIds().quote(cmd.quoteId())).isNotNull()
                .extracting(RfqIds.Quote::dealerQuoteId).isEqualTo("DLR-Q-1");
    }

    @Test
    @DisplayName("a quote on the requesters own id is unknown")
    void aQuoteOnTheRequestersOwnIdIsUnknown() {
        seedRfq(REQUESTER, QUOTE_REQ_ID);

        assertThat(callQuote(DEALER, quote(QUOTE_REQ_ID, "Q1", "100", "101", 10L, 10L))).isNull();
        assertThat(rejections).singleElement().asString().contains("Unknown QuoteReqID");
    }

    @Test
    void aDealerMayNotReuseAQuoteId() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        Objects.requireNonNull(callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));

        assertThat(callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "99", "101", 10L, 10L))).isNull();
        assertThat(rejections).singleElement().asString().contains("has already been used");
    }

    @Test
    @DisplayName("a requester only session may not quote")
    void aRequesterOnlySessionMayNotQuote() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);

        assertThat(callQuote(REQUESTER_ONLY, quote(RfqIds.venueRfqId(rfqId), "X1", "100", "101", 10L, 10L))).isNull();
        assertThat(rejections).singleElement().asString().startsWith("BMR:6:");
    }

    /// T-0353: a dealer's QuoteIDs are its own across a reconnect (its quotes survive one when its
    /// rfq-cancel-on-disconnect is off): on the new logon a QuoteID it used is refused for a new quote,
    /// and still names the surviving quote to a QuoteStatusRequest and a QuoteCancel.
    @Test
    @DisplayName("a dealers quote ids are its own across a reconnect")
    void aDealersQuoteIdsAreItsOwnAcrossAReconnect() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));
        sessionRegistry.unbindSessionId(DEALER);
        sessionRegistry.bindSessionId(DEALER_AGAIN, Objects.requireNonNull(sessionRegistry.get("MARKET", "DEALER1")));

        assertThat(callQuote(DEALER_AGAIN, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "99", "101", 10L, 10L)))
                .as("a QuoteID of the quote that survived").isNull();
        assertThat(rejections).containsExactly("QUOTE:5:QuoteID DLR-Q-1 has already been used");
        assertThat(translator.rfqIds().dealerQuote("DEALER1", "DLR-Q-1")).isNotNull()
                .extracting(RfqIds.Quote::quoteId).as("the surviving quote is unaffected")
                .isEqualTo(quoted.quoteId());

        RfqCommand status = Objects.requireNonNull(
                callStatus(DEALER_AGAIN, statusRequest("SR-1", "AAPL", "DLR-Q-1")));
        assertThat(status.quoteId()).isEqualTo(quoted.quoteId());
        assertThat(status.dealerId()).isEqualTo(DEALER_ID);

        RfqCommand cancel = Objects.requireNonNull(
                callQuoteCancel(DEALER_AGAIN, quoteCancel(RfqIds.venueRfqId(rfqId), "DLR-Q-1", 1)));
        assertThat(cancel.quoteId()).isEqualTo(quoted.quoteId());
        assertThat(cancel.sessionId()).isEqualTo(DEALER_ID);

        RfqCommand fresh = Objects.requireNonNull(
                callQuote(DEALER_AGAIN, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-2", "99", "101", 10L, 10L)));
        assertThat(fresh.quoteId()).as("a new QuoteID on the new logon").isNotEqualTo(quoted.quoteId());
        assertThat(callQuoteCancel(OTHER, quoteCancel(RfqIds.venueRfqId(rfqId), "DLR-Q-2", 1)))
                .as("still the dealer's alone").isNull();
    }

    // ---------------------------------------------------------------- QuoteCancel

    @Test
    void aDealerWithdrawsItsOwnQuote() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));

        RfqCommand cmd = Objects.requireNonNull(
                callQuoteCancel(DEALER, quoteCancel(RfqIds.venueRfqId(rfqId), "DLR-Q-1", 1)));

        assertThat(cmd.commandType()).isEqualTo(3);
        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.quoteId()).isEqualTo(quoted.quoteId());
        assertThat(cmd.sessionId()).isEqualTo(DEALER_ID);
    }

    @Test
    void aDealerCannotWithdrawAnotherDealersQuote() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        Objects.requireNonNull(callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));

        assertThat(callQuoteCancel(OTHER, quoteCancel(RfqIds.venueRfqId(rfqId), "DLR-Q-1", 1))).isNull();
        assertThat(rejections).singleElement().asString().startsWith("QUOTE:9:");
    }

    @Test
    @DisplayName("cancel all withdraws every quote of the dealer on the rfq")
    void cancelAllWithdrawsEveryQuoteOfTheDealerOnTheRfq() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);

        RfqCommand cmd = Objects.requireNonNull(
                callQuoteCancel(DEALER, quoteCancel(RfqIds.venueRfqId(rfqId), "ANY", 4)));

        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.quoteId()).as("all the dealer's quotes").isZero();
    }

    @Test
    @DisplayName("a requesters quote cancel on its own rfq is refused")
    void aRequestersQuoteCancelOnItsOwnRfqIsRefused() {
        seedRfq(REQUESTER, QUOTE_REQ_ID);

        assertThat(callQuoteCancel(REQUESTER, quoteCancel(QUOTE_REQ_ID, "0", 4))).isNull();
        assertThat(rejections).singleElement().asString()
                .startsWith("BMR:6:").contains("QuoteResponse QuoteRespType 6 (Pass)");
    }

    // ---------------------------------------------------------------- T-0308: kill switch and suspension

    @Test
    @DisplayName("a killed dealer firm may not quote")
    void aKilledDealerFirmMayNotQuote() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        killSwitch.blockFirm(1);

        assertThat(callQuote(DEALER, 1, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)))
                .isNull();
        assertThat(rejections).containsExactly("QUOTE:5:Kill switch active");
    }

    @Test
    @DisplayName("a dealer session killed or its firm suspended may not quote")
    void aDealerSessionKilledOrItsFirmSuspendedMayNotQuote() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        killSwitch.blockSession(DEALER);
        assertThat(callQuote(DEALER, 0, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)))
                .isNull();
        killSwitch.unblockSession(DEALER);
        membershipService.applyFirmSuspended(new Firm(1, "firm1", false, true, 0L, 1L), Principal.SYSTEM, "test");
        assertThat(callQuote(DEALER, 1, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-2", "100", "101", 10L, 10L)))
                .isNull();

        assertThat(rejections).containsExactly("QUOTE:5:Kill switch active", "QUOTE:5:Firm suspended");
    }

    @Test
    @DisplayName("a suspended or killed requester may not accept refused with the orders kill switch code")
    void aSuspendedOrKilledRequesterMayNotAcceptRefusedWithTheOrdersKillSwitchCode() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));
        String venueQuoteId = RfqIds.venueQuoteId(quoted.quoteId());
        membershipService.applyFirmSuspended(new Firm(1, "firm1", false, true, 0L, 1L), Principal.SYSTEM, "test");

        assertThat(callQuoteResponse(REQUESTER, 1, quoteResponse(QUOTE_REQ_ID, "RESP-1", venueQuoteId, 1))).isNull();
        assertThat(rejections).containsExactly("ORDER:Firm suspended");
        assertThat(lastOrdRejReason).isEqualTo(2);

        membershipService.applyFirmResumed(new Firm(1, "firm1", false, false, 0L, 2L), Principal.SYSTEM, "test");
        killSwitch.blockSession(REQUESTER);
        assertThat(callQuoteResponse(REQUESTER, 1, quoteResponse(QUOTE_REQ_ID, "RESP-2", venueQuoteId, 1))).isNull();
        assertThat(rejections).last().isEqualTo("ORDER:Kill switch active");
    }

    @Test
    @DisplayName("a killed requester may still pass")
    void aKilledRequesterMayStillPass() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));
        killSwitch.blockSession(REQUESTER);

        assertThat(callQuoteResponse(REQUESTER, 0,
                quoteResponse(QUOTE_REQ_ID, "RESP-1", RfqIds.venueQuoteId(quoted.quoteId()), 6))).isNotNull();
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("a quote request naming a killed account is refused")
    void aQuoteRequestNamingAKilledAccountIsRefused() {
        killSwitch.blockAccount(1);
        QuoteRequestEncoder enc = quoteRequest(QUOTE_REQ_ID, "AAPL", '1', 5L);
        enc.relatedSymGroup(1).account("ACCT1");

        assertThat(callQuoteRequest(REQUESTER, enc)).isNull();
        assertThat(rejections).singleElement().asString().isEqualTo("AG:6:Kill switch active");
    }

    // ---------------------------------------------------------------- QuoteResponse

    @Test
    @DisplayName("the requester hits by the venues quote id")
    void theRequesterHitsByTheVenuesQuoteId() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));

        RfqCommand cmd = Objects.requireNonNull(callQuoteResponse(REQUESTER,
                quoteResponse(QUOTE_REQ_ID, "RESP-1", RfqIds.venueQuoteId(quoted.quoteId()), 1)));

        assertThat(cmd.commandType()).isEqualTo(4);
        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.quoteId()).isEqualTo(quoted.quoteId());
        assertThat(cmd.side()).as("hit/lift").isEqualTo(0);
    }

    @Test
    @DisplayName("the dealers own quote id names nothing to the requester")
    void theDealersOwnQuoteIdNamesNothingToTheRequester() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L));

        RfqCommand cmd = callQuoteResponse(REQUESTER, quoteResponse(QUOTE_REQ_ID, "RESP-1", "DLR-Q-1", 1));

        assertThat(cmd).isNull();
        assertThat(rejections).as("380=1").containsExactly("BMR:1:Unknown QuoteID: DLR-Q-1");
    }

    @Test
    @DisplayName("a counter carries its price")
    void aCounterCarriesItsPrice() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));
        QuoteResponseEncoder enc = quoteResponse(QUOTE_REQ_ID, "RESP-2", RfqIds.venueQuoteId(quoted.quoteId()), 2);
        enc.offerPx(1005L, 1); // T-0357: the requester buys, so the counter's price is its offer
        translator.setAllowNegotiation(true);

        RfqCommand cmd = Objects.requireNonNull(callQuoteResponse(REQUESTER, enc));

        assertThat(cmd.side()).as("counter").isEqualTo(1);
        assertThat(cmd.askPrice()).isGreaterThan(0L);
        assertThat(cmd.bidPrice()).isZero();
    }

    @Test
    @DisplayName("another session cannot respond to the requesters rfq")
    void anotherSessionCannotRespondToTheRequestersRfq() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);

        assertThat(callQuoteResponse(DEALER, quoteResponse(QUOTE_REQ_ID, "RESP-1", "Q1", 1)))
                .as("the requester's id is not the dealer's").isNull();
        assertThat(callQuoteResponse(DEALER, quoteResponse(RfqIds.venueRfqId(rfqId), "RESP-2", "Q1", 1)))
                .as("nor is the venue's").isNull();
        assertThat(rejections).hasSize(2).allMatch(r -> r.startsWith("BMR:1:"));
    }

    @Test
    @DisplayName("a quote resp id may not be reused")
    void aQuoteRespIdMayNotBeReused() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));
        String venueQuoteId = RfqIds.venueQuoteId(quoted.quoteId());
        Objects.requireNonNull(callQuoteResponse(REQUESTER, quoteResponse(QUOTE_REQ_ID, "RESP-1", venueQuoteId, 1)));

        assertThat(callQuoteResponse(REQUESTER, quoteResponse(QUOTE_REQ_ID, "RESP-1", venueQuoteId, 1))).isNull();
        assertThat(rejections).singleElement().asString().contains("QuoteRespID RESP-1 has already been used");
    }

    @Test
    @DisplayName("a missing quote resp type is refused never taken as a hit")
    void aMissingQuoteRespTypeIsRefusedNeverTakenAsAHit() {
        seedRfq(REQUESTER, QUOTE_REQ_ID);
        // A client may send it; Artio's encoder will not build one, so the bytes are written here.
        byte[] raw = ("8=FIX.4.4\u00019=60\u000135=AJ\u000149=CLIENT1\u000156=MARKET\u000134=2\u0001"
                + "693=R-NONE\u0001131=" + QUOTE_REQ_ID + "\u0001117=Q1\u000110=000\u0001")
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);

        assertThat(translator.translateQuoteResponse(new org.agrona.concurrent.UnsafeBuffer(raw), 0, raw.length,
                REQUESTER, 0, null, rejectCallback())).isNull();
        assertThat(rejections).singleElement().asString().startsWith("BMR:0:").contains("QuoteRespType (694)");
    }

    @Test
    @DisplayName("done away from a requester is not a pass")
    void doneAwayFromARequesterIsNotAPass() {
        seedRfq(REQUESTER, QUOTE_REQ_ID);

        assertThat(callQuoteResponse(REQUESTER, quoteResponse(QUOTE_REQ_ID, "R-5", "Q1", 5))).isNull();
        assertThat(rejections).singleElement().asString().startsWith("BMR:0:").contains("not supported");
    }

    @Test
    @DisplayName("a pass reaches the engine as a pass")
    void aPassReachesTheEngineAsAPass() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        QuoteResponseEncoder enc = new QuoteResponseEncoder();
        enc.quoteRespID("R-PASS");
        enc.quoteReqID(QUOTE_REQ_ID);
        enc.quoteRespType(6);

        RfqCommand cmd = Objects.requireNonNull(callQuoteResponse(REQUESTER, enc));
        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.side()).as("the engine's pass").isEqualTo(6);
    }

    /// T-0351: FIX 4.4's QuoteResponse has no QuoteReqID; an acceptance names the quote by the
    /// venue's QuoteID alone, and the RFQ is found from it.
    @Test
    @DisplayName("an acceptance by quote id alone finds the rfq")
    void anAcceptanceByQuoteIdAloneFindsTheRfq() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));

        RfqCommand cmd = Objects.requireNonNull(callQuoteResponse(REQUESTER,
                standardResponse("RESP-1", RfqIds.venueQuoteId(quoted.quoteId()), 1)));

        assertThat(rejections).isEmpty();
        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.quoteId()).isEqualTo(quoted.quoteId());
        assertThat(cmd.side()).as("hit/lift").isEqualTo(0);
        assertThat(cmd.requestRef()).as("the fill echoes its QuoteRespID").isPositive();
    }

    /// T-0351: a pass names a quote it was shown, by QuoteID alone.
    @Test
    @DisplayName("a pass by quote id alone ends the rfq")
    void aPassByQuoteIdAloneEndsTheRfq() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));

        RfqCommand cmd = Objects.requireNonNull(callQuoteResponse(REQUESTER,
                standardResponse("PASS-1", RfqIds.venueQuoteId(quoted.quoteId()), 6)));

        assertThat(cmd.rfqId()).isEqualTo(rfqId);
        assertThat(cmd.side()).as("the engine's pass").isEqualTo(6);
    }

    /// T-0351: a QuoteID on another session's RFQ names nothing to this one (380=1, as unknown), and
    /// a response naming neither a quote nor an RFQ is refused for its missing QuoteID (380=5).
    @Test
    @DisplayName("a quote id alone must be on the sessions own rfq and is required")
    void aQuoteIdAloneMustBeOnTheSessionsOwnRfqAndIsRequired() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));
        String venueQuoteId = RfqIds.venueQuoteId(quoted.quoteId());

        assertThat(callQuoteResponse(OTHER, standardResponse("O-1", venueQuoteId, 1))).isNull();
        assertThat(callQuoteResponse(REQUESTER, standardResponse("R-1", "Q999", 1))).isNull();
        QuoteResponseEncoder neither = new QuoteResponseEncoder();
        neither.quoteRespID("R-2");
        neither.quoteRespType(6);
        assertThat(callQuoteResponse(REQUESTER, neither)).isNull();

        assertThat(rejections).containsExactly("BMR:1:Unknown QuoteID: " + venueQuoteId,
                "BMR:1:Unknown QuoteID: Q999", "BMR:5:QuoteID (117) is required: it names the quote responded to");
        assertThat(translator.rfqIds().isUsed(REQUESTER, translator.participant(REQUESTER), "R-1"))
                .as("a refusal uses up no id").isFalse();
    }

    /// T-0351: a QuoteReqID, where a client still sends one, must agree with the QuoteID.
    @Test
    @DisplayName("a quote req id still taken must agree with the quote id")
    void aQuoteReqIdStillTakenMustAgreeWithTheQuoteId() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        long otherRfq = seedRfq(REQUESTER, "QR-002");
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(otherRfq), "DLR-Q-1", "100", "101", 10L, 10L)));

        assertThat(callQuoteResponse(REQUESTER,
                quoteResponse(QUOTE_REQ_ID, "RESP-1", RfqIds.venueQuoteId(quoted.quoteId()), 1))).isNull();
        assertThat(rejections).singleElement().asString().startsWith("BMR:1:Unknown QuoteID");
        assertThat(rfqId).isNotEqualTo(otherRfq);
    }

    @Test
    @DisplayName("a hit records its quote resp id for the fill")
    void aHitRecordsItsQuoteRespIdForTheFill() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-9", "100", "101", 10L, 10L)));

        RfqCommand hit = Objects.requireNonNull(callQuoteResponse(REQUESTER,
                quoteResponse(QUOTE_REQ_ID, "HIT-1", RfqIds.venueQuoteId(quoted.quoteId()), 1)));
        // T-0303: each acceptance carries its own reference; its answer echoes its own QuoteRespID.
        assertThat(translator.rfqIds().response(hit.requestRef())).isEqualTo("HIT-1");
        assertThat(hit.instrumentId()).isEqualTo(INSTRUMENT_ID);
    }

    @Test
    @DisplayName("a dealer only session may not respond")
    void aDealerOnlySessionMayNotRespond() {
        assertThat(callQuoteResponse(DEALER_ONLY, quoteResponse(QUOTE_REQ_ID, "R1", "Q1", 1))).isNull();
        assertThat(rejections).singleElement().asString().startsWith("BMR:6:");
    }

    // ---------------------------------------------------------------- T-0303

    @Test
    @DisplayName("a requests expire time is passed on in the future and refused otherwise")
    void aRequestsExpireTimeIsPassedOnInTheFutureAndRefusedOtherwise() {
        QuoteRequestEncoder future = quoteRequest("QR-F", "AAPL", '1', 5L);
        future.relatedSymGroup(1).expireTime(FUTURE.getBytes(StandardCharsets.US_ASCII));
        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(REQUESTER, future));
        assertThat(cmd.expireTimeMs()).isEqualTo(FUTURE_MS);

        QuoteRequestEncoder past = quoteRequest("QR-P", "AAPL", '1', 5L);
        past.relatedSymGroup(1).expireTime(PAST.getBytes(StandardCharsets.US_ASCII));
        assertThat(callQuoteRequest(REQUESTER, past)).isNull();
        QuoteRequestEncoder garbage = quoteRequest("QR-G", "AAPL", '1', 5L);
        garbage.relatedSymGroup(1).expireTime("tomorrow".getBytes(StandardCharsets.US_ASCII));
        assertThat(callQuoteRequest(REQUESTER, garbage)).isNull();

        assertThat(rejections).containsExactly("AG:4:ExpireTime (126) has passed",
                "AG:99:ExpireTime (126) is not a UTCTimestamp: tomorrow");
    }

    @Test
    @DisplayName("a quotes valid until time is passed on or refused when unreadable")
    void aQuotesValidUntilTimeIsPassedOnOrRefusedWhenUnreadable() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        QuoteEncoder valid = quote(RfqIds.venueRfqId(rfqId), "V-1", "100", "101", 5L, 5L);
        valid.validUntilTime(FUTURE.getBytes(StandardCharsets.US_ASCII));
        assertThat(Objects.requireNonNull(callQuote(DEALER, valid)).expireTimeMs()).isEqualTo(FUTURE_MS);

        QuoteEncoder garbage = quote(RfqIds.venueRfqId(rfqId), "V-2", "100", "101", 5L, 5L);
        garbage.validUntilTime("soon".getBytes(StandardCharsets.US_ASCII));
        assertThat(callQuote(DEALER, garbage)).isNull();
        assertThat(rejections).containsExactly("QUOTE:5:ValidUntilTime (62) is not a UTCTimestamp: soon");
    }

    @Test
    @DisplayName("a dealers pass is a quote request reject with reason 10")
    void aDealersPassIsAQuoteRequestRejectWithReason10() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);

        RfqCommand pass = Objects.requireNonNull(callPass(DEALER, pass(RfqIds.venueRfqId(rfqId), 10)));
        assertThat(pass.commandType()).isEqualTo(6);
        assertThat(pass.sessionId()).as("the dealer id").isEqualTo(DEALER_ID);
        assertThat(pass.rfqId()).isEqualTo(rfqId);

        assertThat(callPass(DEALER, pass(RfqIds.venueRfqId(rfqId), 1))).isNull();
        assertThat(callPass(DEALER, pass("R999999", 10))).isNull();
        assertThat(callPass(REQUESTER_ONLY, pass(RfqIds.venueRfqId(rfqId), 10))).isNull();
        assertThat(rejections).extracting(r -> r.substring(0, 6)).containsExactly("BMR:0:", "BMR:1:", "BMR:6:");
    }

    @Test
    @DisplayName("a status request names the instrument and the quote as the session knows them")
    void aStatusRequestNamesTheInstrumentAndTheQuoteAsTheSessionKnowsThem() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-S-1", "100", "101", 5L, 5L)));

        RfqCommand own = Objects.requireNonNull(callStatus(DEALER, statusRequest("SR-1", "AAPL", "DLR-S-1")));
        assertThat(own.commandType()).isEqualTo(10);
        assertThat(own.instrumentId()).isEqualTo(INSTRUMENT_ID);
        assertThat(own.quoteId()).isEqualTo(quoted.quoteId());
        assertThat(own.dealerId()).isEqualTo(DEALER_ID);
        assertThat(translator.rfqIds().statusRequest(own.requestRef())).isEqualTo("SR-1");

        RfqCommand shown = Objects.requireNonNull(callStatus(REQUESTER,
                statusRequest("SR-2", "AAPL", RfqIds.venueQuoteId(quoted.quoteId()))));
        assertThat(shown.quoteId()).isEqualTo(quoted.quoteId());

        assertThat(callStatus(REQUESTER, statusRequest("SR-3", "AAPL", "NOPE"))).isNull();
        assertThat(callStatus(REQUESTER, statusRequest("SR-4", "ZZZZ", ""))).isNull();
        assertThat(rejections).extracting(r -> r.substring(0, r.indexOf(':', 5)))
                .containsExactly("QSR9:SR-3", "QSR9:SR-4");
    }

    /// T-0363: every way FIX 4.4 asks: by the RFQ's id, by quote, by instrument, or every instrument
    /// (Symbol `[N/A]`, which the standard dictionary's required Instrument leaves a client to send);
    /// Parties, Account and TradingSessionID taken without narrowing; SubscriptionRequestType 0 and 1
    /// taken, 2 and others refused (QuoteStatus 5); the participant named, the same on a new logon.
    @Test
    @DisplayName("a status request takes every way fix 44 asks")
    void aStatusRequestTakesEveryWayFix44Asks() {
        long rfqId = seedRfq(REQUESTER, QUOTE_REQ_ID);

        RfqCommand all = Objects.requireNonNull(callStatus(REQUESTER, statusRequest("SR-1", RfqIds.NO_SYMBOL, "")));
        assertThat(all.instrumentId()).isZero();
        assertThat(all.rfqId()).isZero();
        assertThat(all.quoteId()).isZero();

        RfqCommand byRfq = Objects.requireNonNull(callStatus(REQUESTER,
                statusRequest("SR-2", RfqIds.NO_SYMBOL, RfqIds.venueRfqId(rfqId))));
        assertThat(byRfq.rfqId()).isEqualTo(rfqId);
        assertThat(byRfq.quoteId()).isZero();
        assertThat(translator.rfqIds().statusRequestQuoteId(byRfq.requestRef())).isEqualTo("R" + rfqId);

        QuoteStatusRequestEncoder withParties = statusRequest("SR-3", "AAPL", "");
        withParties.parties().partyIDsGroup(1).partyID("1").partyIDSource('D').partyRole(13);
        withParties.account("ACCT1").tradingSessionID("CONT").subscriptionRequestType('1');
        RfqCommand narrowed = Objects.requireNonNull(callStatus(REQUESTER, withParties));
        assertThat(narrowed.instrumentId()).isEqualTo(INSTRUMENT_ID);

        QuoteStatusRequestEncoder snapshot = statusRequest("SR-4", "AAPL", "");
        snapshot.subscriptionRequestType('0');
        assertThat(callStatus(REQUESTER, snapshot)).isNotNull();

        QuoteStatusRequestEncoder disable = statusRequest("SR-5", "AAPL", "");
        disable.subscriptionRequestType('2');
        assertThat(callStatus(REQUESTER, disable)).isNull();
        QuoteStatusRequestEncoder unknown = statusRequest("SR-6", "AAPL", "");
        unknown.subscriptionRequestType('9');
        assertThat(callStatus(REQUESTER, unknown)).isNull();
        assertThat(callStatus(REQUESTER, statusRequest("SR-7", RfqIds.NO_SYMBOL, "R999999"))).isNull();
        assertThat(rejections).containsExactly(
                "QSR5:SR-5:" + ArtioRfqInboundTranslator.NO_SUBSCRIPTION,
                "QSR5:SR-6:" + ArtioRfqInboundTranslator.BAD_SUBSCRIPTION,
                "QSR9:SR-7:Unknown QuoteID: R999999");

        // The participant: the same for the dealer's two logons, another for another CompID.
        RfqCommand dealer = Objects.requireNonNull(callStatus(DEALER, statusRequest("SR-8", "AAPL", "")));
        sessionRegistry.unbindSessionId(DEALER);
        sessionRegistry.bindSessionId(DEALER_AGAIN, Objects.requireNonNull(sessionRegistry.get("MARKET", "DEALER1")));
        RfqCommand again = Objects.requireNonNull(callStatus(DEALER_AGAIN, statusRequest("SR-9", "AAPL", "")));
        assertThat(dealer.participantId()).isPositive().isEqualTo(again.participantId())
                .isEqualTo(translator.rfqIds().participantId("DEALER1"))
                .isNotEqualTo(all.participantId());
    }

    private @Nullable RfqCommand callPass(final int sessionId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuoteRequestReject(f.buffer(), f.offset(), f.length(), sessionId,
                dealerIdOf(sessionId), rejectCallback());
    }

    private @Nullable RfqCommand callStatus(final int sessionId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuoteStatusRequest(f.buffer(), f.offset(), f.length(), sessionId,
                dealerIdOf(sessionId), rejectCallback());
    }

    private static QuoteRequestRejectEncoder pass(final String quoteReqId, final int reason) {
        QuoteRequestRejectEncoder enc = new QuoteRequestRejectEncoder();
        enc.quoteReqID(quoteReqId);
        enc.quoteRequestRejectReason(reason);
        enc.relatedSymGroup(1).instrument().symbol("AAPL");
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

    // ---------------------------------------------------------------- T-0357: counters

    /// A counter on DEALER's quote "DLR-Q-1" on the requester's buy: its venue QuoteID.
    private String counteredQuote() {
        seedRfq(REQUESTER, QUOTE_REQ_ID);
        long rfqId = Objects.requireNonNull(translator.rfqIds().requesterRfq(REQUESTER, QUOTE_REQ_ID)).rfqId();
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(rfqId), "DLR-Q-1", "100", "101", 10L, 10L)));
        translator.setAllowNegotiation(true);
        return RfqIds.venueQuoteId(quoted.quoteId());
    }

    @Test
    @DisplayName("a counter's price is its Price or its side's own field and its QuoteRespID is registered")
    void aCountersPriceIsItsPriceOrItsSidesOwnFieldAndItsQuoteRespIdIsRegistered() {
        String quoteId = counteredQuote();
        QuoteResponseEncoder byPrice = standardResponse("C-1", quoteId, 2);
        byPrice.price(1005L, 1);
        RfqCommand a = Objects.requireNonNull(callQuoteResponse(REQUESTER, byPrice));
        QuoteResponseEncoder byOffer = standardResponse("C-2", quoteId, 2);
        byOffer.offerPx(1005L, 1);
        byOffer.side('1');
        RfqCommand b = Objects.requireNonNull(callQuoteResponse(REQUESTER, byOffer));

        assertThat(rejections).isEmpty();
        assertThat(a.side()).isEqualTo(RfqCommand.RESPONSE_COUNTER);
        assertThat(a.askPrice()).as("the requester buys: its offer").isPositive().isEqualTo(b.askPrice());
        assertThat(a.bidPrice()).isZero();
        assertThat(translator.rfqIds().response(a.requestRef())).as("the counter's QuoteRespID").isEqualTo("C-1");
    }

    @Test
    @DisplayName("a counter missing its price or with a disagreeing price or side is refused by business reject")
    void aCounterMissingItsPriceOrWithADisagreeingPriceOrSideIsRefusedByBusinessReject() {
        String quoteId = counteredQuote();
        assertThat(callQuoteResponse(REQUESTER, standardResponse("C-1", quoteId, 2))).isNull();
        QuoteResponseEncoder disagree = standardResponse("C-2", quoteId, 2);
        disagree.price(1005L, 1);
        disagree.offerPx(1004L, 1);
        assertThat(callQuoteResponse(REQUESTER, disagree)).isNull();
        QuoteResponseEncoder wrongSide = standardResponse("C-3", quoteId, 2);
        wrongSide.price(1005L, 1);
        wrongSide.side('2');
        assertThat(callQuoteResponse(REQUESTER, wrongSide)).isNull();
        QuoteResponseEncoder bidOnABuy = standardResponse("C-4", quoteId, 2);
        bidOnABuy.bidPx(1005L, 1);
        assertThat(callQuoteResponse(REQUESTER, bidOnABuy)).isNull();

        assertThat(rejections).containsExactly(
                "BMR:5:Price (44) is required on a counter, or OfferPx (133)",
                "BMR:0:Price (44) and OfferPx (133) disagree",
                "BMR:0:Side (54) must be 1 (Buy) on this request",
                "BMR:5:Price (44) is required on a counter, or OfferPx (133)");
    }

    @Test
    @DisplayName("a counter on a sell is its bid")
    void aCounterOnASellIsItsBid() {
        RfqCommand opened = Objects.requireNonNull(
                callQuoteRequest(REQUESTER, quoteRequest("QR-S", "AAPL", '2', 5L)));
        RfqCommand quoted = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(opened.rfqId()), "DLR-Q-9", "100", "101", 10L, 10L)));
        translator.setAllowNegotiation(true);
        QuoteResponseEncoder enc = standardResponse("C-S", RfqIds.venueQuoteId(quoted.quoteId()), 2);
        enc.bidPx(995L, 1);

        RfqCommand cmd = Objects.requireNonNull(callQuoteResponse(REQUESTER, enc));

        assertThat(cmd.bidPrice()).isPositive();
        assertThat(cmd.askPrice()).isZero();
    }

    /// T-0312: a quote shown to the requester on its request of `side` ('\0' for two-way); quoting by DEALER.
    private String shownQuote(final String quoteReqId, final char side) {
        RfqCommand opened = Objects.requireNonNull(
                callQuoteRequest(REQUESTER, quoteRequest(quoteReqId, "AAPL", side, 5L)));
        RfqCommand quoted = Objects.requireNonNull(callQuote(DEALER,
                quote(RfqIds.venueRfqId(opened.rfqId()), "DLR-" + quoteReqId, "100", "101", 10L, 10L)));
        translator.setAllowNegotiation(true);
        return RfqIds.venueQuoteId(quoted.quoteId());
    }

    @Test
    @DisplayName("a hit on a two-way request names its side, which the command carries")
    void aHitOnATwoWayRequestNamesItsSideWhichTheCommandCarries() {
        String quoteId = shownQuote("QR-2W", '\0');
        QuoteResponseEncoder buy = standardResponse("H-1", quoteId, 1);
        buy.side('1');
        RfqCommand bought = Objects.requireNonNull(callQuoteResponse(REQUESTER, buy));
        QuoteResponseEncoder sell = standardResponse("H-2", quoteId, 1);
        sell.side('2');
        RfqCommand sold = Objects.requireNonNull(callQuoteResponse(REQUESTER, sell));

        assertThat(rejections).isEmpty();
        assertThat(bought.side()).isEqualTo(RfqCommand.RESPONSE_HIT);
        assertThat(bought.responseSide()).isEqualTo(RfqCommand.RESPONSE_SIDE_BUY);
        assertThat(sold.responseSide()).isEqualTo(RfqCommand.RESPONSE_SIDE_SELL);
    }

    @Test
    @DisplayName("a hit on a two-way request without a side or with another is refused, and its QuoteRespID kept")
    void aHitOnATwoWayRequestWithoutASideOrWithAnotherIsRefused() {
        String quoteId = shownQuote("QR-2W", '\0');
        assertThat(callQuoteResponse(REQUESTER, standardResponse("H-1", quoteId, 1))).isNull();
        QuoteResponseEncoder undisclosed = standardResponse("H-2", quoteId, 1);
        undisclosed.side('7');
        assertThat(callQuoteResponse(REQUESTER, undisclosed)).isNull();

        assertThat(rejections).containsExactly(
                "BMR:5:Side (54) is required on a two-way request: 1 (Buy) or 2 (Sell)",
                "BMR:0:Side (54) must be 1 (Buy) or 2 (Sell) on a two-way request");
        QuoteResponseEncoder again = standardResponse("H-1", quoteId, 1);
        again.side('2');
        assertThat(callQuoteResponse(REQUESTER, again)).as("the refused hit's id is not used up").isNotNull();
    }

    @Test
    @DisplayName("a hit on a one-way request may leave Side out, but a Side not the request's is refused")
    void aHitOnAOneWayRequestMayLeaveSideOutButAnotherSideIsRefused() {
        String quoteId = shownQuote("QR-B", '1');
        QuoteResponseEncoder sell = standardResponse("H-1", quoteId, 1);
        sell.side('2');
        assertThat(callQuoteResponse(REQUESTER, sell)).isNull();
        assertThat(rejections).containsExactly("BMR:0:Side (54) must be 1 (Buy) on this request");

        RfqCommand none = Objects.requireNonNull(callQuoteResponse(REQUESTER, standardResponse("H-2", quoteId, 1)));
        assertThat(none.responseSide()).isEqualTo(RfqCommand.RESPONSE_SIDE_NONE);
        QuoteResponseEncoder own = standardResponse("H-3", quoteId, 1);
        own.side('1');
        assertThat(Objects.requireNonNull(callQuoteResponse(REQUESTER, own)).responseSide())
                .isEqualTo(RfqCommand.RESPONSE_SIDE_BUY);
    }

    @Test
    @DisplayName("T-0358: a hit's and a counter's OrderQty is the command's quantity; 0 or less refused, id kept")
    void aHitsAndACountersOrderQtyIsCarriedAndZeroOrLessIsRefused() {
        String quoteId = shownQuote("QR-Q", '1');
        QuoteResponseEncoder zero = standardResponse("H-1", quoteId, 1);
        zero.orderQtyData().orderQty(0L, 0);
        assertThat(callQuoteResponse(REQUESTER, zero)).isNull();
        QuoteResponseEncoder negative = standardResponse("C-1", quoteId, 2);
        negative.price(1005L, 1);
        negative.orderQtyData().orderQty(-3L, 0);
        assertThat(callQuoteResponse(REQUESTER, negative)).isNull();
        assertThat(rejections).containsExactly("BMR:0:OrderQty (38) must be above 0",
                "BMR:0:OrderQty (38) must be above 0");

        QuoteResponseEncoder part = standardResponse("H-1", quoteId, 1);
        part.orderQtyData().orderQty(4L, 0);
        assertThat(Objects.requireNonNull(callQuoteResponse(REQUESTER, part)).quantity())
                .as("the refused hit's id is not used up; the size to trade carried").isEqualTo(4L);
        QuoteResponseEncoder counter = standardResponse("C-1", quoteId, 2);
        counter.price(1005L, 1);
        counter.orderQtyData().orderQty(3L, 0);
        assertThat(Objects.requireNonNull(callQuoteResponse(REQUESTER, counter)).quantity()).isEqualTo(3L);
        assertThat(Objects.requireNonNull(callQuoteResponse(REQUESTER, standardResponse("H-2", quoteId, 1)))
                .quantity()).as("none sent").isZero();
    }

    @Test
    @DisplayName("T-0358: a Quote's command carries its OrderQty alone and each side's size")
    void aQuotesCommandCarriesItsOrderQtyAloneAndEachSidesSize() {
        RfqCommand opened = Objects.requireNonNull(
                callQuoteRequest(REQUESTER, quoteRequest("QR-S", "AAPL", '\0', 5L)));
        RfqCommand quoted = Objects.requireNonNull(callQuote(DEALER,
                quote(RfqIds.venueRfqId(opened.rfqId()), "DLR-S", "100", "101", 10L, 4L)));
        assertThat(quoted.quantity()).as("no OrderQty: not the larger size").isZero();
        assertThat(quoted.bidQuantity()).isEqualTo(10L);
        assertThat(quoted.askQuantity()).isEqualTo(4L);

        QuoteEncoder withQty = quote(RfqIds.venueRfqId(opened.rfqId()), "DLR-S2", "100", "101", 10L, 4L);
        withQty.orderQtyData().orderQty(5L, 0);
        assertThat(Objects.requireNonNull(callQuote(DEALER, withQty)).quantity()).isEqualTo(5L);

        RfqCommand zero = Objects.requireNonNull(callQuote(DEALER,
                quote(RfqIds.venueRfqId(opened.rfqId()), "DLR-S3", "100", "101", 0L, 4L)));
        assertThat(zero.bidQuantity()).as("a 0 sent, apart from none sent").isEqualTo(-1L);
    }

    @Test
    @DisplayName("a counter on a two-way request names its side and carries that side's price alone")
    void aCounterOnATwoWayRequestNamesItsSideAndCarriesThatSidesPriceAlone() {
        String quoteId = shownQuote("QR-2W", '\0');
        QuoteResponseEncoder noSide = standardResponse("C-1", quoteId, 2);
        noSide.price(1005L, 1);
        assertThat(callQuoteResponse(REQUESTER, noSide)).isNull();
        QuoteResponseEncoder buy = standardResponse("C-2", quoteId, 2);
        buy.side('1');
        buy.offerPx(1005L, 1);
        buy.bidPx(995L, 1);                              // the other side's price: not passed on
        RfqCommand bought = Objects.requireNonNull(callQuoteResponse(REQUESTER, buy));
        QuoteResponseEncoder sell = standardResponse("C-3", quoteId, 2);
        sell.side('2');
        sell.price(995L, 1);
        RfqCommand sold = Objects.requireNonNull(callQuoteResponse(REQUESTER, sell));
        QuoteResponseEncoder bidOnABuy = standardResponse("C-4", quoteId, 2);
        bidOnABuy.side('1');
        bidOnABuy.bidPx(995L, 1);
        assertThat(callQuoteResponse(REQUESTER, bidOnABuy)).isNull();

        assertThat(rejections).containsExactly(
                "BMR:5:Side (54) is required on a two-way request: 1 (Buy) or 2 (Sell)",
                "BMR:5:Price (44) is required on a counter, or OfferPx (133)");
        assertThat(bought.responseSide()).isEqualTo(RfqCommand.RESPONSE_SIDE_BUY);
        assertThat(bought.askPrice()).isPositive();
        assertThat(bought.bidPrice()).as("one price").isZero();
        assertThat(sold.responseSide()).isEqualTo(RfqCommand.RESPONSE_SIDE_SELL);
        assertThat(sold.bidPrice()).isPositive();
        assertThat(sold.askPrice()).isZero();
    }

    @Test
    @DisplayName("with negotiation off a two-way counter without a side is refused for negotiation first")
    void withNegotiationOffATwoWayCounterIsRefusedForNegotiationFirst() {
        String quoteId = shownQuote("QR-2W", '\0');
        translator.setAllowNegotiation(false);
        QuoteResponseEncoder enc = standardResponse("C-1", quoteId, 2);
        enc.price(1005L, 1);

        assertThat(callQuoteResponse(REQUESTER, enc)).isNull();
        assertThat(rejections).containsExactly("BMR:0:Negotiation is not enabled for this venue");
    }

    @Test
    @DisplayName("with negotiation off a counter is refused by business reject")
    void withNegotiationOffACounterIsRefusedByBusinessReject() {
        String quoteId = counteredQuote();
        translator.setAllowNegotiation(false);
        QuoteResponseEncoder enc = standardResponse("C-1", quoteId, 2);
        enc.price(1005L, 1);

        assertThat(callQuoteResponse(REQUESTER, enc)).isNull();
        assertThat(rejections).containsExactly("BMR:0:Negotiation is not enabled for this venue");
    }

    @Test
    @DisplayName("the dealer accepts or declines by a QuoteResponse naming its own quote")
    void theDealerAcceptsOrDeclinesByAQuoteResponseNamingItsOwnQuote() {
        String venueQuoteId = counteredQuote();
        QuoteResponseEncoder accept = standardResponse("D-1", "DLR-Q-1", 1);
        accept.price(1005L, 1);

        RfqCommand accepted = Objects.requireNonNull(callAnswer(DEALER, accept));
        RfqCommand declined = Objects.requireNonNull(callAnswer(DEALER, standardResponse("D-2", "DLR-Q-1", 6)));

        assertThat(rejections).isEmpty();
        assertThat(accepted.side()).isEqualTo(RfqCommand.RESPONSE_DEALER_ACCEPTS);
        assertThat(accepted.sessionId()).as("the dealer's id").isEqualTo(DEALER_ID);
        assertThat(RfqIds.venueQuoteId(accepted.quoteId())).isEqualTo(venueQuoteId);
        assertThat(accepted.bidPrice()).as("its Price").isPositive();
        assertThat(translator.rfqIds().response(accepted.requestRef())).isEqualTo("D-1");
        assertThat(declined.side()).isEqualTo(RfqCommand.RESPONSE_DEALER_DECLINES);
        assertThat(declined.requestRef()).isZero();
    }

    @Test
    @DisplayName("a dealer may answer only 1 or 6 and only with its rfq's QuoteReqID")
    void aDealerMayAnswerOnly1Or6AndOnlyWithItsRfqsQuoteReqId() {
        counteredQuote();
        assertThat(callAnswer(DEALER, standardResponse("D-1", "DLR-Q-1", 2))).isNull();
        assertThat(callAnswer(DEALER, quoteResponse("R999", "D-2", "DLR-Q-1", 1))).isNull();
        long rfqId = Objects.requireNonNull(translator.rfqIds().requesterRfq(REQUESTER, QUOTE_REQ_ID)).rfqId();
        assertThat(callAnswer(DEALER, quoteResponse(RfqIds.venueRfqId(rfqId), "D-3", "DLR-Q-1", 6))).isNotNull();

        assertThat(rejections).containsExactly(
                "BMR:0:QuoteRespType 2 is not supported from a dealer (1 or 6)",
                "BMR:1:Unknown QuoteReqID: R999");
    }

    @Test
    @DisplayName("a dealer's answer needs a QuoteRespID not used before")
    void aDealersAnswerNeedsANewQuoteRespId() {
        counteredQuote();
        assertThat(callAnswer(DEALER, standardResponse("D-2", "DLR-Q-1", 6))).isNotNull();
        assertThat(callAnswer(DEALER, standardResponse("D-2", "DLR-Q-1", 6))).as("D-2 again").isNull();

        assertThat(rejections).containsExactly("QUOTE:5:QuoteRespID D-2 has already been used");
    }

    @Test
    @DisplayName("a dealer only session may answer a counter")
    void aDealerOnlySessionMayAnswerACounter() {
        seedRfq(REQUESTER, QUOTE_REQ_ID);
        long rfqId = Objects.requireNonNull(translator.rfqIds().requesterRfq(REQUESTER, QUOTE_REQ_ID)).rfqId();
        Objects.requireNonNull(callQuote(DEALER_ONLY, quote(RfqIds.venueRfqId(rfqId), "S-Q-1", "100", "101", 10L,
                10L)));

        RfqCommand cmd = callAnswer(DEALER_ONLY, standardResponse("S-1", "S-Q-1", 6));

        assertThat(rejections).isEmpty();
        assertThat(cmd).isNotNull().extracting(RfqCommand::side).isEqualTo(RfqCommand.RESPONSE_DEALER_DECLINES);
    }

    @Test
    @DisplayName("a QuoteID both readings resolve is refused unless a QuoteReqID settles it")
    void aQuoteIdBothReadingsResolveIsRefusedUnlessAQuoteReqIdSettlesIt() {
        // DEALER requests RFQ Y and is shown OTHER's quote on it, venue QuoteID Qn.
        Objects.requireNonNull(callQuoteRequest(DEALER, quoteRequest("QR-Y", "AAPL", '1', 5L)));
        long y = Objects.requireNonNull(translator.rfqIds().requesterRfq(DEALER, "QR-Y")).rfqId();
        RfqCommand shown = Objects.requireNonNull(
                callQuote(OTHER, quote(RfqIds.venueRfqId(y), "O-Q-1", "100", "101", 10L, 10L)));
        String qn = RfqIds.venueQuoteId(shown.quoteId());
        // DEALER, as a dealer on REQUESTER's RFQ X, uses that same string as its own QuoteID.
        seedRfq(REQUESTER, QUOTE_REQ_ID);
        long x = Objects.requireNonNull(translator.rfqIds().requesterRfq(REQUESTER, QUOTE_REQ_ID)).rfqId();
        Objects.requireNonNull(callQuote(DEALER, quote(RfqIds.venueRfqId(x), qn, "100", "101", 10L, 10L)));
        rejections.clear();

        assertThat(callAnswer(DEALER, standardResponse("A-1", qn, 6))).isNull();
        RfqCommand asDealer = callAnswer(DEALER, quoteResponse(RfqIds.venueRfqId(x), "A-2", qn, 6));
        RfqCommand asRequester = callAnswer(DEALER, quoteResponse("QR-Y", "A-3", qn, 6));

        assertThat(rejections).containsExactly(
                "BMR:0:QuoteID names both a quote shown to this session and one of its own: send QuoteReqID (131)");
        assertThat(asDealer).isNotNull().satisfies(c -> {
            assertThat(c.side()).isEqualTo(RfqCommand.RESPONSE_DEALER_DECLINES);
            assertThat(c.rfqId()).isEqualTo(x);
        });
        assertThat(asRequester).isNotNull().satisfies(c -> {
            assertThat(c.side()).as("the requester's pass").isEqualTo(RfqCommand.RESPONSE_PASS);
            assertThat(c.rfqId()).isEqualTo(y);
        });
    }

    @Test
    @DisplayName("a killed dealer's accept is refused about its quote")
    void aKilledDealersAcceptIsRefusedAboutItsQuote() {
        counteredQuote();
        killSwitch.blockSession(DEALER);

        assertThat(callAnswer(DEALER, standardResponse("D-1", "DLR-Q-1", 1))).isNull();

        assertThat(rejections).singleElement().asString().startsWith("QUOTE:5:Kill switch");
    }

    @Test
    @DisplayName("a hit with an over precise Price is taken: only a counter or an accept reads Price")
    void aHitWithAnOverPrecisePriceIsTakenOnlyACounterOrAnAcceptReadsPrice() {
        String quoteId = counteredQuote();
        QuoteResponseEncoder hit = standardResponse("H-1", quoteId, 1);
        hit.price(100_123_456_789_1L, 13);
        QuoteResponseEncoder counter = standardResponse("C-9", quoteId, 2);
        counter.price(100_123_456_789_1L, 13);

        assertThat(callQuoteResponse(REQUESTER, hit)).isNotNull();
        assertThat(callQuoteResponse(REQUESTER, counter)).as("refused as inexact").isNull();
        assertThat(rejections).singleElement().asString().startsWith("ORDER");
    }

    @Test
    @DisplayName("a dealer only session naming no quote of its own is told the QuoteID is unknown")
    void aDealerOnlySessionNamingNoQuoteOfItsOwnIsToldTheQuoteIdIsUnknown() {
        seedRfq(REQUESTER, QUOTE_REQ_ID);

        assertThat(callAnswer(DEALER_ONLY, standardResponse("S-1", "NOT-MINE", 6))).isNull();

        assertThat(rejections).containsExactly("BMR:1:Unknown QuoteID: NOT-MINE (no quote of this dealer's)");
    }

    // ---------------------------------------------------------------- helpers

    private @Nullable RfqCommand callQuoteRequest(final int sessionId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuoteRequest(
                f.buffer(), f.offset(), f.length(), sessionId, 0, "CLIENT1", null, rejectCallback());
    }

    private @Nullable RfqCommand callQuote(final int sessionId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuote(f.buffer(), f.offset(), f.length(), sessionId,
                dealerIdOf(sessionId), 0, null, rejectCallback());
    }

    private @Nullable RfqCommand callQuoteCancel(final int sessionId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuoteCancel(f.buffer(), f.offset(), f.length(), sessionId,
                dealerIdOf(sessionId), null, rejectCallback());
    }

    private @Nullable RfqCommand callQuoteResponse(final int sessionId, final Encoder enc) {
        return callQuoteResponse(sessionId, 0, enc);
    }

    private @Nullable RfqCommand callQuoteResponse(final int sessionId, final int firmId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuoteResponse(f.buffer(), f.offset(), f.length(), sessionId, firmId,
                null, rejectCallback());
    }

    /// T-0357: a QuoteResponse from a session, with its dealer id, as the acceptor sends it.
    private @Nullable RfqCommand callAnswer(final int sessionId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuoteResponse(f.buffer(), f.offset(), f.length(), sessionId,
                dealerIdOf(sessionId), 0, null, rejectCallback());
    }

    private @Nullable RfqCommand callQuote(final int sessionId, final int firmId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuote(f.buffer(), f.offset(), f.length(), sessionId,
                dealerIdOf(sessionId), firmId, null, rejectCallback());
    }

    /// The id the engine knows a session by as a dealer: DEALER1's on each of its logons.
    private static int dealerIdOf(final int sessionId) {
        return sessionId == DEALER || sessionId == DEALER_AGAIN ? DEALER_ID : sessionId;
    }

    private long seedRfq(final int sessionId, final String quoteReqId) {
        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(sessionId, quoteRequest(quoteReqId, "AAPL", '1', 5L)));
        rejections.clear();
        return cmd.rfqId();
    }

    private ArtioFixTranslator.RejectionCallback rejectCallback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override public void rejectOrder(final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }

            @Override public void rejectOrderWithReason(final long orderId, final int ordRejReason,
                    final String reason) {
                lastOrdRejReason = ordRejReason;
                rejectOrder(orderId, reason);
            }

            @Override public void rejectCancel(final String reason) {
                rejections.add("CANCEL:" + reason);
            }

            @Override public void rejectQuote(final String quoteReqId, final @Nullable String quoteId,
                    final int quoteStatus, final String reason) {
                rejections.add("QUOTE:" + quoteStatus + ":" + reason);
            }

            @Override public void rejectBusiness(final int businessRejectReason, final String refId,
                    final String reason) {
                rejections.add("BMR:" + businessRejectReason + ":" + reason);
            }

            @Override public void rejectQuoteRequest(final String quoteReqId, final String symbol,
                    final int reason, final String text) {
                rejections.add("AG:" + reason + ":" + text);
            }

            @Override public void rejectQuoteStatusRequest(final String quoteStatusReqId,
                    final @Nullable String quoteId, final int quoteStatus, final String reason) {
                rejections.add("QSR" + quoteStatus + ":" + quoteStatusReqId + ":" + reason);
            }
        };
    }

    private static QuoteRequestEncoder quoteRequest(final String quoteReqId, final String symbol,
                                                     final char side, final long qty) {
        return quoteRequest(quoteReqId, symbol, side, qty, -1);
    }

    /// T-0311: Parties inside the request's NoRelatedSym entry, each `{PartyID, PartyIDSource,
    /// PartyRole}`; a null leaves that field out.
    private static void parties(final QuoteRequestEncoder enc, final String[]... entries) {
        PartiesEncoder.PartyIDsGroupEncoder party = enc.relatedSymGroup(1).parties().partyIDsGroup(entries.length);
        for (final String[] e : entries) {
            party.partyID(e[0]);
            if (e[1] != null) {
                party.partyIDSource(e[1].charAt(0));
            }
            if (e[2] != null) {
                party.partyRole(Integer.parseInt(e[2]));
            }
            party = party.next();
        }
    }

    /// T-0342: with QuoteType (537), unless `quoteType` is negative.
    private static QuoteRequestEncoder quoteRequest(final String quoteReqId, final String symbol,
                                                     final char side, final long qty, final int quoteType) {
        QuoteRequestEncoder enc = new QuoteRequestEncoder();
        enc.quoteReqID(quoteReqId);
        QuoteRequestEncoder.RelatedSymGroupEncoder group = enc.relatedSymGroup(1);
        group.instrument().symbol(symbol);
        if (side != '\0') {
            group.side(side);
        }
        if (qty > 0) {
            group.orderQtyData().orderQty(qty, 0);
        }
        if (quoteType >= 0) {
            group.quoteType(quoteType);
        }
        return enc;
    }

    private static QuoteEncoder quote(final String quoteReqId, final String quoteId,
                                       final String bidPx, final String askPx,
                                       final long bidSize, final long askSize) {
        QuoteEncoder enc = new QuoteEncoder();
        enc.quoteReqID(quoteReqId);
        enc.quoteID(quoteId);
        enc.bidPx(Long.parseLong(bidPx), 0);
        enc.offerPx(Long.parseLong(askPx), 0);
        enc.bidSize(bidSize, 0);
        enc.offerSize(askSize, 0);
        return enc;
    }

    private static QuoteCancelEncoder quoteCancel(final String quoteReqId, final String quoteId, final int type) {
        QuoteCancelEncoder enc = new QuoteCancelEncoder();
        enc.quoteReqID(quoteReqId);
        enc.quoteID(quoteId);
        enc.quoteCancelType(type);
        return enc;
    }

    private static QuoteResponseEncoder quoteResponse(final String quoteReqId, final String quoteRespId,
                                                       final String quoteId, final int quoteRespType) {
        QuoteResponseEncoder enc = new QuoteResponseEncoder();
        enc.quoteRespID(quoteRespId);
        enc.quoteReqID(quoteReqId);
        enc.quoteID(quoteId);
        enc.quoteRespType(quoteRespType);
        return enc;
    }

    /// T-0351: a QuoteResponse as FIX 4.4 has it: no QuoteReqID.
    private static QuoteResponseEncoder standardResponse(final String quoteRespId, final String quoteId,
                                                         final int quoteRespType) {
        QuoteResponseEncoder enc = new QuoteResponseEncoder();
        enc.quoteRespID(quoteRespId);
        enc.quoteID(quoteId);
        enc.quoteRespType(quoteRespType);
        return enc;
    }
}
