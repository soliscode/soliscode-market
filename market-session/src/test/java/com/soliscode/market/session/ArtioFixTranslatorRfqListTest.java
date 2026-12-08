/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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

/// T-0355 (RQ-21): [ArtioFixTranslator] on an RFQ list, a QuoteRequest of several NoRelatedSym
/// entries (Feature 011 design "Lists", api-contracts "RFQ over FIX 4.4", "Lists"): the request-level
/// refusals, each answered alone; a line's refusal held until the command is sent (`INVALID_LINES`)
/// or refusing the list (`WHOLE_LIST`); the ids reserved only for a list sent; the one command; and
/// the dealer's messages naming a line by the list's id and the instrument.
@Tag("unit")
class ArtioFixTranslatorRfqListTest {

    private static final int REQUESTER = 1;
    private static final int DEALER = 2;
    private static final int DEALER_ONLY = 5;
    private static final String PAST = "20000101-00:00:00";

    @SuppressWarnings("NullAway")
    private ArtioFixTranslator translator;
    private final List<String> rejections = new ArrayList<>();
    /// ADR 065: the engine's ids, and the journal's records the poller takes in.
    @SuppressWarnings("NullAway")
    private RfqEngineEcho echo;
    private final SessionRegistry sessionRegistry = new SessionRegistry();

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrument(instrumentService, 1, "AAPL", TradingMode.RFQ);
        instrument(instrumentService, 2, "MSFT", TradingMode.RFQ);
        instrument(instrumentService, 3, "IBM", TradingMode.RFQ);
        instrument(instrumentService, 4, "BOOK", TradingMode.ORDER);
        InMemoryMembershipService membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);

        register(REQUESTER, "CLIENT1", RfqRole.BOTH);
        register(DEALER, "DEALER1", RfqRole.BOTH);
        register(DEALER_ONLY, "SELLSIDE", RfqRole.DEALER);

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        for (int i = 1; i <= 4; i++) {
            tc.setState(i, TradingState.CONTINUOUS);
        }
        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, sessionRegistry, new KillSwitchRegistry(), membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
        translator = new ArtioFixTranslator(instrumentService, membershipService, sessionRegistry,
                new OrderContextStore(), preTradeValidator, new ArtioStubMatchingCommandFactory());
        echo = new RfqEngineEcho(translator.rfqIds(), sessionRegistry);
    }

    /// The RFQ id the engine gave line `line` of the list it opened for `open`.
    private long line(final RfqCommand open, final int line) {
        return echo.idOf(open) + 1 + line;
    }

    /// Whether the requester's QuoteReqID names a request the engine took.
    private boolean known(final String quoteReqId) {
        return translator.rfqIds().requesterRfq("CLIENT1", quoteReqId) != null
                || translator.rfqIds().requesterList("CLIENT1", quoteReqId) != null;
    }

    // ---------------------------------------------------------------- the list

    @Test
    @DisplayName("a list is one command; the engine gives the list's id and its lines' after it")
    void aListIsOneCommandItsLinesEachAnRfqIdOfTheirOwnTheListLogged() {
        QuoteRequestEncoder enc = list("L-1", "AAPL", "MSFT", "IBM");
        for (int line = 0; line < 3; line++) {
            namedDealer(enc, 3, line, "1");
        }
        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(REQUESTER, enc));

        assertThat(rejections).isEmpty();
        assertThat(cmd.commandType()).isEqualTo(1);
        assertThat(cmd.lineCount()).isEqualTo(3);
        assertThat(cmd.rfqId()).as("ADR 065: the engine gives it").isZero();
        assertThat(cmd.clientId().toString()).isEqualTo("L-1");
        RfqIds.RfqList list = Objects.requireNonNull(translator.rfqIds().list(echo.idOf(cmd)));
        assertThat(list.quoteReqId()).isEqualTo("L-1");
        for (int i = 0; i < 3; i++) {
            assertThat(cmd.lineRfqId(i)).isZero();
            assertThat(list.lineRfqId(i)).isEqualTo(line(cmd, i));
            assertThat(cmd.lineInstrumentId(i)).isEqualTo(i + 1);
            assertThat(cmd.lineQuantity(i)).isEqualTo(100L * (i + 1));
            assertThat(cmd.lineSide(i)).as("buy").isZero();
            assertThat(Objects.requireNonNull(translator.rfqIds().rfq(line(cmd, i))).listId())
                    .isEqualTo(echo.idOf(cmd));
        }
        assertThat(cmd.lineNamedDealerCount(1)).isEqualTo(1);
        assertThat(cmd.lineNamedDealer(1, 0)).isEqualTo(1);
        assertThat(cmd.lineNumber(2)).isEqualTo(3);
        assertThat(translator.rfqIds().requesterList("CLIENT1", "L-1")).isNotNull();
    }

    @Test
    @DisplayName("a single request is not a list")
    void aSingleRequestIsNotAList() {
        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(REQUESTER, list("S-1", "AAPL")));
        assertThat(cmd.lineCount()).isZero();
        assertThat(cmd.instrumentId()).isEqualTo(1);
        assertThat(cmd.quantity()).isEqualTo(100L);
    }

    // ---------------------------------------------------------------- the request as a whole

    @Test
    @DisplayName("each request level refusal names every line and reserves nothing")
    void eachRequestLevelRefusalNamesEveryLineAndReservesNothing() {
        assertThat(callQuoteRequest(DEALER_ONLY, list("R-1", "AAPL", "MSFT"))).isNull();
        assertThat(rejections).containsExactly(
                "LIST:6:[AAPL, MSFT]:Session may not request quotes (its RFQ role is DEALER)");
        rejections.clear();

        translator.setListSettings(2, false, false);
        assertThat(callQuoteRequest(REQUESTER, list("R-2", "AAPL", "MSFT", "IBM"))).isNull();
        assertThat(rejections).containsExactly("LIST:3:[AAPL, MSFT, IBM]:List of 3 lines: the most is 2");
        rejections.clear();

        translator.setListSettings(50, false, false);
        assertThat(callQuoteRequest(REQUESTER, list("R-3", "AAPL", "MSFT", "AAPL"))).isNull();
        assertThat(rejections).containsExactly("LIST:99:[AAPL, MSFT, AAPL]:Instrument AAPL is on lines 1 and 3");
        rejections.clear();

        QuoteRequestEncoder shortList = new QuoteRequestEncoder();
        shortList.quoteReqID("R-4");
        QuoteRequestEncoder.RelatedSymGroupEncoder g = shortList.relatedSymGroup(2);
        g.instrument().symbol("AAPL");
        g.orderQtyData().orderQty(1L, 0);
        assertThat(callQuoteRequest(REQUESTER, shortList)).isNull();
        assertThat(rejections).singleElement().asString().startsWith("LIST:99:")
                .endsWith("NoRelatedSym (146) is 2 but 1 entries were read; each begins with Symbol (55)");
        for (final String id : List.of("R-1", "R-2", "R-3", "R-4")) {
            assertThat(known(id)).as(id).isFalse();
        }
    }

    @Test
    @DisplayName("a quote req id used already goes to the engine; one too long for its log refuses the list")
    void aQuoteReqIdUsedAlreadyRefusesTheList() {
        assertThat(callQuoteRequest(REQUESTER, list("D-1", "AAPL", "MSFT"))).isNotNull();
        assertThat(callQuoteRequest(REQUESTER, list("D-1", "IBM", "MSFT"))).as("ADR 065: the engine's").isNotNull();
        assertThat(callQuoteRequest(REQUESTER, list("D".repeat(65), "IBM", "MSFT"))).isNull();
        assertThat(rejections).containsExactly(
                "LIST:99:[IBM, MSFT]:QuoteReqID (131) is longer than 64 characters");
    }

    // ---------------------------------------------------------------- a line refused

    @Test
    @DisplayName("an invalid line is refused alone once the command is sent")
    void anInvalidLineIsRefusedAloneOnceTheCommandIsSent() {
        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(REQUESTER, list("I-1", "AAPL", "XYZ", "BOOK")));
        assertThat(cmd.lineCount()).isEqualTo(1);
        assertThat(cmd.lineInstrumentId(0)).isEqualTo(1);
        assertThat(rejections).as("held until sent").isEmpty();

        translator.rfqLists().afterDispatch(true, rejectCallback());
        assertThat(rejections).containsExactly("AG:XYZ:1:Unknown symbol: XYZ",
                "AG:BOOK:2:Instrument does not support RFQ trading mode");
        rejections.clear();
        translator.rfqLists().afterDispatch(true, rejectCallback());
        assertThat(rejections).as("sent once").isEmpty();
    }

    @Test
    @DisplayName("a list not sent drops its line refusals")
    void aListNotSentDropsItsLineRefusals() {
        assertThat(callQuoteRequest(REQUESTER, list("N-1", "AAPL", "XYZ"))).isNotNull();
        translator.rfqLists().afterDispatch(false, rejectCallback());
        translator.rfqLists().afterDispatch(true, rejectCallback());
        assertThat(rejections).isEmpty();
        assertThat(known("N-1")).as("used, as a single request's")
                .isTrue();
    }

    @Test
    @DisplayName("a list with no line valid gets one refusal a line and reserves nothing")
    void aListWithNoLineValidGetsOneRefusalALineAndReservesNothing() {
        QuoteRequestEncoder enc = list("V-1", "XYZ", "AAPL");
        enc.relatedSymGroup(2).next().expireTime(PAST.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        assertThat(callQuoteRequest(REQUESTER, enc)).isNull();
        assertThat(rejections).containsExactly("AG:XYZ:1:Unknown symbol: XYZ",
                "AG:AAPL:4:ExpireTime (126) has passed");
        assertThat(known("V-1")).isFalse();
    }

    @Test
    @DisplayName("under whole list a refused line refuses the list")
    void underWholeListARefusedLineRefusesTheList() {
        translator.setListSettings(50, true, false);
        assertThat(callQuoteRequest(REQUESTER, list("W-1", "AAPL", "XYZ", "MSFT"))).isNull();
        assertThat(rejections).containsExactly("LIST:1:[AAPL, XYZ, MSFT]:Line 2: Unknown symbol: XYZ");
        assertThat(known("W-1")).isFalse();
    }

    // ---------------------------------------------------------------- named dealers (T-0379)

    @Test
    @DisplayName("lines naming the same firms in another order or twice are one list naming them")
    void linesNamingTheSameFirmsInAnotherOrderOrTwiceAreOneListNamingThem() {
        QuoteRequestEncoder enc = list("ND-1", "AAPL", "MSFT", "IBM");
        name(enc, 3, 0, 2, 3);
        name(enc, 3, 1, 3, 2, 3);
        name(enc, 3, 2, 2, 3);
        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(REQUESTER, enc));

        assertThat(rejections).isEmpty();
        for (int i = 0; i < 3; i++) {
            assertThat(cmd.lineNamedDealerCount(i)).as("line %d", i + 1).isEqualTo(2);
        }
        assertThat(cmd.lineNamedDealer(1, 0)).isEqualTo(3);
        assertThat(cmd.lineNamedDealer(1, 1)).isEqualTo(2);
    }

    @Test
    @DisplayName("lines naming different firms or some none refuse the list and reserve nothing")
    void linesNamingDifferentFirmsOrSomeNoneRefuseTheListAndReserveNothing() {
        QuoteRequestEncoder different = list("ND-2", "AAPL", "MSFT", "IBM");
        name(different, 3, 0, 2, 3);
        name(different, 3, 1, 2, 3);
        name(different, 3, 2, 2, 4);
        assertThat(callQuoteRequest(REQUESTER, different)).isNull();
        assertThat(rejections).containsExactly("LIST:99:[AAPL, MSFT, IBM]:Lines 1 and 3 name different dealers");
        rejections.clear();

        QuoteRequestEncoder someNone = list("ND-3", "AAPL", "MSFT");
        name(someNone, 2, 1, 2);
        assertThat(callQuoteRequest(REQUESTER, someNone)).isNull();
        assertThat(rejections).containsExactly("LIST:99:[AAPL, MSFT]:Lines 1 and 2 name different dealers");
        assertThat(known("ND-2")).isFalse();
        assertThat(known("ND-3")).isFalse();
    }

    @Test
    @DisplayName("a line with malformed parties is refused alone and takes no part in the comparison")
    void aLineWithMalformedPartiesIsRefusedAloneAndTakesNoPartInTheComparison() {
        QuoteRequestEncoder enc = list("ND-4", "AAPL", "MSFT", "IBM");
        QuoteRequestEncoder.RelatedSymGroupEncoder g = enc.relatedSymGroup(3);
        g.parties().partyIDsGroup(1).partyID("4").partyIDSource('C').partyRole(35);
        name(enc, 3, 1, 2);
        name(enc, 3, 2, 2);
        RfqCommand cmd = Objects.requireNonNull(callQuoteRequest(REQUESTER, enc));

        assertThat(cmd.lineCount()).isEqualTo(2);
        assertThat(cmd.lineNumber(0)).as("the request's line 2").isEqualTo(2);
        assertThat(cmd.lineNumber(1)).isEqualTo(3);
        translator.rfqLists().afterDispatch(true, rejectCallback());
        assertThat(rejections).containsExactly(
                "AG:AAPL:99:PartyIDSource (447) of a named dealer must be D (the venue's firm id)");
    }

    @Test
    @DisplayName("the venues maximum is counted once for the list")
    void theVenuesMaximumIsCountedOnceForTheList() {
        translator.setMaxNamedDealers(2);
        QuoteRequestEncoder two = list("ND-5", "AAPL", "MSFT", "IBM");
        for (int line = 0; line < 3; line++) {
            name(two, 3, line, 2, 3);
        }
        assertThat(callQuoteRequest(REQUESTER, two)).as("two firms on three lines are two").isNotNull();
        assertThat(rejections).isEmpty();

        QuoteRequestEncoder three = list("ND-6", "AAPL", "MSFT");
        name(three, 2, 0, 2, 3, 4);
        name(three, 2, 1, 4, 3, 2);
        assertThat(callQuoteRequest(REQUESTER, three)).isNull();
        assertThat(rejections).containsExactly(
                "LIST:8:[AAPL, MSFT]:More dealers named (3) than the venue's maximum (2)");
    }

    // ---------------------------------------------------------------- the dealer, by the list's id

    @Test
    @DisplayName("a quote names a line by the lists id and the instrument")
    void aQuoteNamesALineByTheListsIdAndTheInstrument() {
        RfqCommand open = Objects.requireNonNull(callQuoteRequest(REQUESTER, list("Q-1", "AAPL", "MSFT")));
        String listId = RfqIds.venueListId(echo.idOf(open));

        RfqCommand quote = Objects.requireNonNull(callQuote(DEALER, quote(listId, "DQ-1", "MSFT")));
        assertThat(quote.rfqId()).as("line 2").isEqualTo(line(open, 1));

        assertThat(callQuote(DEALER, quote(listId, "DQ-2", "IBM"))).isNull();
        assertThat(rejections).containsExactly("QUOTE:5:Instrument IBM is not on list " + listId);
        rejections.clear();

        RfqCommand byLine = Objects.requireNonNull(
                callQuote(DEALER, quote(RfqIds.venueRfqId(line(open, 0)), "DQ-3", "AAPL")));
        assertThat(byLine.rfqId()).as("the line's own id").isEqualTo(line(open, 0));
    }

    @Test
    @DisplayName("a pass of several lines is one command and one not on the list passes none")
    void aPassOfSeveralLinesIsOneCommandAndOneNotOnTheListPassesNone() {
        RfqCommand open = Objects.requireNonNull(callQuoteRequest(REQUESTER, list("P-1", "AAPL", "MSFT", "IBM")));
        String listId = RfqIds.venueListId(echo.idOf(open));

        RfqCommand pass = Objects.requireNonNull(callPass(DEALER, pass(listId, "AAPL", "IBM", "AAPL")));
        assertThat(pass.commandType()).isEqualTo(6);
        assertThat(pass.rfqId()).isEqualTo(echo.idOf(open));
        assertThat(pass.lineCount()).as("a line named twice passed once").isEqualTo(2);
        assertThat(pass.lineRfqId(0)).isEqualTo(line(open, 0));
        assertThat(pass.lineRfqId(1)).isEqualTo(line(open, 2));

        assertThat(callPass(DEALER, pass(listId, "AAPL", "BOOK"))).isNull();
        assertThat(rejections).containsExactly("BMR:0:Instrument BOOK is not on list " + listId);
    }

    @Test
    @DisplayName("cancel all and a status request name the list by its id")
    void cancelAllAndAStatusRequestNameTheListByItsId() {
        RfqCommand open = Objects.requireNonNull(callQuoteRequest(REQUESTER, list("C-1", "AAPL", "MSFT")));
        String listId = RfqIds.venueListId(echo.idOf(open));

        QuoteCancelEncoder cancel = new QuoteCancelEncoder();
        cancel.quoteReqID(listId);
        cancel.quoteID("X");
        cancel.quoteCancelType(4);
        RfqCommand all = Objects.requireNonNull(callQuoteCancel(DEALER, cancel));
        assertThat(all.rfqId()).isEqualTo(echo.idOf(open));

        QuoteStatusRequestEncoder status = new QuoteStatusRequestEncoder();
        status.quoteStatusReqID("S-1");
        status.instrument().symbol("[N/A]");
        status.quoteID(listId);
        RfqCommand asked = Objects.requireNonNull(callStatus(DEALER, status));
        assertThat(asked.rfqId()).isEqualTo(echo.idOf(open));
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("a quote response naming the list needs a quote id")
    void aQuoteResponseNamingTheListNeedsAQuoteId() {
        assertThat(callQuoteRequest(REQUESTER, list("A-1", "AAPL", "MSFT"))).isNotNull();
        QuoteResponseEncoder response = new QuoteResponseEncoder();
        response.quoteRespID("HIT-1");
        response.quoteReqID("A-1");
        response.quoteRespType(1);
        assertThat(callQuoteResponse(REQUESTER, response)).isNull();
        assertThat(rejections).containsExactly("BMR:5:QuoteID (117) is required for a list");
    }

    @Test
    @DisplayName("a nored sym far above the entries sent is refused without sizing anything by it")
    void aNoRelatedSymFarAboveTheEntriesSentIsRefusedWithoutSizingAnythingByIt() {
        // MR review: the count sent must never size an allocation (146=2000000000 would ask for ~8 GB).
        RfqCommand cmd = callRaw(REQUESTER, edit(list("HUGE-1", "AAPL", "MSFT"), "146=2\u0001",
                "146=2000000000\u0001"));
        assertThat(cmd).isNull();
        assertThat(rejections).singleElement().asString().startsWith("LIST:99:[AAPL, MSFT]:NoRelatedSym (146) is "
                + "2000000000 but 2 entries were read");
    }

    @Test
    @DisplayName("a field of an entry sent before its symbol refuses the list instead of changing the line before")
    void aFieldOfAnEntrySentBeforeItsSymbolRefusesTheListInsteadOfChangingTheLineBefore() {
        // MR review: the parser counts a field in the entry under way until the next Symbol, so
        // 146=2|55=AAPL|54=1|38=100|54=2|38=500|55=MSFT|... would turn line 1 into a sell of 500.
        String raw = "146=2\u000155=AAPL\u000154=1\u000138=100\u000154=2\u000138=500\u000155=MSFT\u0001";
        RfqCommand cmd = callRaw(REQUESTER, edit(list("STRAY-1", "AAPL", "MSFT"),
                "146=2\u000155=AAPL\u000154=1\u000138=100\u000155=MSFT\u000154=1\u000138=200\u0001", raw));
        assertThat(cmd).isNull();
        assertThat(rejections).singleElement().asString().startsWith("LIST:99:");
        assertThat(known("STRAY-1")).as("nothing reserved").isFalse();
    }

    @Test
    @DisplayName("a status request naming the list carries its lines ids")
    void aStatusRequestNamingTheListCarriesItsLinesIds() {
        RfqCommand open = Objects.requireNonNull(callQuoteRequest(REQUESTER, list("S-2", "AAPL", "MSFT")));
        QuoteStatusRequestEncoder status = new QuoteStatusRequestEncoder();
        status.quoteStatusReqID("S-3");
        status.instrument().symbol("[N/A]");
        status.quoteID(RfqIds.venueListId(echo.idOf(open)));
        RfqCommand asked = Objects.requireNonNull(callStatus(REQUESTER, status));
        // What a disconnect ended is kept by line, so the engine is given the lines to match.
        assertThat(asked.lineCount()).isEqualTo(2);
        assertThat(asked.lineRfqId(0)).isEqualTo(line(open, 0));
        assertThat(asked.lineRfqId(1)).isEqualTo(line(open, 1));
    }

    @Test
    @DisplayName("a requester passes a line by the lines id and may not hit by it")
    void aRequesterPassesALineByTheLinesIdAndMayNotHitByIt() {
        RfqCommand open = Objects.requireNonNull(callQuoteRequest(REQUESTER, list("P-1", "AAPL", "MSFT")));
        String lineId = RfqIds.venueRfqId(line(open, 1));
        QuoteResponseEncoder pass = new QuoteResponseEncoder();
        pass.quoteRespID("PASS-1");
        pass.quoteReqID("P-1");
        pass.quoteID(lineId);
        pass.quoteRespType(6);
        RfqCommand passed = Objects.requireNonNull(callQuoteResponse(REQUESTER, pass));
        assertThat(passed.rfqId()).as("the line").isEqualTo(line(open, 1));
        assertThat(passed.quoteId()).as("no quote").isZero();

        QuoteResponseEncoder hit = new QuoteResponseEncoder();
        hit.quoteRespID("HIT-2");
        hit.quoteReqID("P-1");
        hit.quoteID(lineId);
        hit.quoteRespType(1);
        assertThat(callQuoteResponse(REQUESTER, hit)).isNull();
        assertThat(rejections).containsExactly("BMR:1:Unknown QuoteID: " + lineId);
    }

    @Test
    @DisplayName("a dealer is answered about a list under the lists id")
    void aDealerIsAnsweredAboutAListUnderTheListsId() {
        RfqCommand open = Objects.requireNonNull(callQuoteRequest(REQUESTER, list("D-1", "AAPL", "MSFT")));
        long listId = echo.idOf(open);
        assertThat(translator.rfqIds().dealerQuoteReqId(listId)).isEqualTo(RfqIds.venueListId(listId));
        assertThat(translator.rfqIds().venueIdOf(listId)).isEqualTo(RfqIds.venueListId(listId));
        assertThat(translator.rfqIds().venueIdOf(line(open, 0))).isEqualTo(RfqIds.venueRfqId(line(open, 0)));
    }

    @Test
    @DisplayName("a list refused as a whole names every line, [N/A] for a line with no symbol, one for none")
    void aListRefusedAsAWholeNamesEveryLine() {
        String two = ArtioOutboundTestSupport.encode(ArtioRfqListTranslator.listReject("LQ", List.of("AAPL", ""),
                99, "refused")).toString().replace('\u0001', '|');
        assertThat(two).contains("|131=LQ|", "|658=99|", "|146=2|", "|55=AAPL|", "|55=[N/A]|", "|58=refused|");
        String none = ArtioOutboundTestSupport.encode(ArtioRfqListTranslator.listReject("LQ", List.of(), 99,
                "refused")).toString().replace('\u0001', '|');
        assertThat(none).contains("|146=1|", "|55=[N/A]|");
    }

    // ---------------------------------------------------------------- helpers

    /// The encoded message with `from` replaced by `to` (the parser checks neither BodyLength nor
    /// CheckSum).
    private static byte[] edit(final Encoder enc, final String from, final String to) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        byte[] bytes = new byte[f.length()];
        f.buffer().getBytes(f.offset(), bytes);
        String message = new String(bytes, java.nio.charset.StandardCharsets.US_ASCII);
        assertThat(message).contains(from);
        return message.replace(from, to).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    private @Nullable RfqCommand callRaw(final int sessionId, final byte[] message) {
        org.agrona.concurrent.UnsafeBuffer buffer = new org.agrona.concurrent.UnsafeBuffer(message);
        return echo.sent(translator.translateQuoteRequest(buffer, 0, message.length, sessionId, 0, "CLIENT1", null,
                rejectCallback()));
    }

    private void register(final int sessionId, final String compId, final RfqRole role) {
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "MARKET", compId, 0, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true, role));
        sessionRegistry.bindSessionId(sessionId, Objects.requireNonNull(sessionRegistry.get("MARKET", compId)));
    }

    private static void instrument(final InMemoryInstrumentService service, final int id, final String symbol,
                                   final TradingMode mode) {
        service.applyInstrumentCreated(new Instrument(id, symbol, 1, 0, 0, 1, 0, mode,
                0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
    }

    /// A list of one line a symbol, line *k* buying 100 × *k*.
    private static QuoteRequestEncoder list(final String quoteReqId, final String... symbols) {
        QuoteRequestEncoder enc = new QuoteRequestEncoder();
        enc.quoteReqID(quoteReqId);
        QuoteRequestEncoder.RelatedSymGroupEncoder g = enc.relatedSymGroup(symbols.length);
        for (int i = 0; i < symbols.length; i++) {
            g.instrument().symbol(symbols[i]);
            g.side('1');
            g.orderQtyData().orderQty(100L * (i + 1), 0);
            if (i + 1 < symbols.length) {
                g = g.next();
            }
        }
        return enc;
    }

    private static void namedDealer(final QuoteRequestEncoder enc, final int lines, final int line,
                                    final String firm) {
        QuoteRequestEncoder.RelatedSymGroupEncoder g = enc.relatedSymGroup(lines);
        for (int i = 0; i < line; i++) {
            g = g.next();
        }
        PartiesEncoder.PartyIDsGroupEncoder party = g.parties().partyIDsGroup(1);
        party.partyID(firm);
        party.partyIDSource('D');
        party.partyRole(35);
    }

    /// T-0379: line `line` (from 0) of a list of `lines` names `firms` (PartyRole 35, PartyIDSource D).
    private static void name(final QuoteRequestEncoder enc, final int lines, final int line, final int... firms) {
        QuoteRequestEncoder.RelatedSymGroupEncoder g = enc.relatedSymGroup(lines);
        for (int i = 0; i < line; i++) {
            g = g.next();
        }
        PartiesEncoder.PartyIDsGroupEncoder party = g.parties().partyIDsGroup(firms.length);
        for (int i = 0; i < firms.length; i++) {
            party.partyID(Integer.toString(firms[i])).partyIDSource('D').partyRole(35);
            if (i + 1 < firms.length) {
                party = party.next();
            }
        }
    }

    private static QuoteEncoder quote(final String quoteReqId, final String quoteId, final String symbol) {
        QuoteEncoder enc = new QuoteEncoder();
        enc.quoteReqID(quoteReqId);
        enc.quoteID(quoteId);
        enc.instrument().symbol(symbol);
        enc.offerPx(11L, 0);
        enc.offerSize(100L, 0);
        return enc;
    }

    private static QuoteRequestRejectEncoder pass(final String quoteReqId, final String... symbols) {
        QuoteRequestRejectEncoder enc = new QuoteRequestRejectEncoder();
        enc.quoteReqID(quoteReqId);
        enc.quoteRequestRejectReason(10);
        QuoteRequestRejectEncoder.RelatedSymGroupEncoder g = enc.relatedSymGroup(symbols.length);
        for (int i = 0; i < symbols.length; i++) {
            g.instrument().symbol(symbols[i]);
            if (i + 1 < symbols.length) {
                g = g.next();
            }
        }
        return enc;
    }

    private @Nullable RfqCommand callQuoteRequest(final int sessionId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return echo.sent(translator.translateQuoteRequest(
                f.buffer(), f.offset(), f.length(), sessionId, 0, "CLIENT1", null, rejectCallback()));
    }

    private @Nullable RfqCommand callQuote(final int sessionId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return echo.sent(translator.translateQuote(f.buffer(), f.offset(), f.length(), sessionId, 0, null,
                rejectCallback()));
    }

    private @Nullable RfqCommand callPass(final int sessionId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return echo.sent(translator.translateQuoteRequestReject(f.buffer(), f.offset(), f.length(), sessionId,
                rejectCallback()));
    }

    private @Nullable RfqCommand callQuoteCancel(final int sessionId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return echo.sent(translator.translateQuoteCancel(f.buffer(), f.offset(), f.length(), sessionId, null,
                rejectCallback()));
    }

    private @Nullable RfqCommand callStatus(final int sessionId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return echo.sent(translator.translateQuoteStatusRequest(f.buffer(), f.offset(), f.length(), sessionId,
                rejectCallback()));
    }

    private @Nullable RfqCommand callQuoteResponse(final int sessionId, final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return echo.sent(translator.translateQuoteResponse(f.buffer(), f.offset(), f.length(), sessionId, 0, null,
                rejectCallback()));
    }

    private ArtioFixTranslator.RejectionCallback rejectCallback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override public void rejectOrder(final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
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
                rejections.add("AG:" + symbol + ":" + reason + ":" + text);
            }

            @Override public void rejectQuoteList(final String quoteReqId, final List<String> symbols,
                    final int reason, final String text) {
                rejections.add("LIST:" + reason + ":" + symbols + ":" + text);
            }

            @Override public void rejectQuoteStatusRequest(final String quoteStatusReqId,
                    final @Nullable String quoteId, final int quoteStatus, final String reason) {
                rejections.add("QSR" + quoteStatus + ":" + reason);
            }
        };
    }
}
