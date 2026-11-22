/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.artiogen.builder.SecurityDefinitionRequestEncoder;
import com.soliscode.market.session.artiogen.builder.SecurityListEncoder;
import com.soliscode.market.session.artiogen.builder.SecurityListRequestEncoder;
import com.soliscode.market.session.artiogen.decoder.SecurityDefinitionRequestDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityListRequestDecoder;

import uk.co.real_logic.artio.CommonConfiguration;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 041 RD-6 (T-0294): SecurityList and SecurityDefinition, with each instrument's
/// reference data and its tick as MinPriceIncrement (969).
@Tag("unit")
class InstrumentDiscoveryTest {

    private final InMemoryInstrumentService instruments = new InMemoryInstrumentService();
    private final InstrumentDiscovery discovery = new InstrumentDiscovery(instruments);

    @BeforeEach
    void instruments() {
        instruments.applyInstrumentCreated(new Instrument(1, "AAPL", PriceScale.parse("0.01"), 0L, 0L, 100L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L), Principal.SYSTEM);
        instruments.applyInstrumentCreated(new Instrument(2, "UST10Y", PriceScale.parse("0.00390625"), 0L, 0L,
                1_000L, 0L, TradingMode.BOTH, 1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L,
                InstrumentConfigOverrides.NONE, new InstrumentReference("TNOTE", "91282CJL6", SecurityIdSource.CUSIP,
                        new BigDecimal("4.5"), LocalDate.of(2033, 11, 15), LocalDate.of(2023, 11, 15), "USD")),
                Principal.SYSTEM);
    }

    private String list(final int type, final String symbol, final String securityId, final String source) {
        List<SecurityListEncoder> answer = fragments(discovery, type, symbol, securityId, source);
        assertThat(answer).as("a small answer is one message").hasSize(1);
        return pipes(ArtioOutboundTestSupport.encode(answer.get(0)).toString());
    }

    private static List<SecurityListEncoder> fragments(final InstrumentDiscovery from, final int type,
            final String symbol, final String securityId, final String source) {
        SecurityListRequestEncoder request = new SecurityListRequestEncoder();
        request.securityReqID("REQ-1");
        request.securityListRequestType(type);
        if (!symbol.isEmpty()) {
            request.instrument().symbol(symbol);
        }
        if (!securityId.isEmpty()) {
            request.instrument().securityID(securityId);
            request.instrument().securityIDSource(source);
        }
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(request);
        SecurityListRequestDecoder decoder = new SecurityListRequestDecoder();
        decoder.decode(f.ascii(), f.offset(), f.length());
        return from.securityList(decoder);
    }

    private String definition(final String symbol, final String securityId) {
        SecurityDefinitionRequestEncoder request = new SecurityDefinitionRequestEncoder();
        request.securityReqID("DEF-1");
        request.securityRequestType(0);
        if (!symbol.isEmpty()) {
            request.instrument().symbol(symbol);
        }
        if (!securityId.isEmpty()) {
            request.instrument().securityID(securityId);
            request.instrument().securityIDSource("1");
        }
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(request);
        SecurityDefinitionRequestDecoder decoder = new SecurityDefinitionRequestDecoder();
        decoder.decode(f.ascii(), f.offset(), f.length());
        return pipes(ArtioOutboundTestSupport.encode(discovery.securityDefinition(decoder)).toString());
    }

    private static String pipes(final String fix) {
        return fix.replace('\u0001', '|');
    }

    @Test
    @DisplayName("a list of all securities has every instrument with its tick and reference data")
    void aListOfAllSecuritiesHasEveryInstrumentWithItsTickAndReferenceData() {
        String y = list(4, "", "", "");
        assertThat(y).contains("|35=y|").contains("|320=REQ-1|").contains("|560=0|").contains("|393=2|")
                .contains("|893=Y|").contains("|146=2|");
        assertThat(y).contains("|55=AAPL|").contains("|561=100|").contains("|969=0.01|");
        assertThat(y).contains("|55=UST10Y|48=91282CJL6|22=1|167=TNOTE|").contains("|541=20331115|")
                .contains("|225=20231115|").contains("|223=4.5|").contains("|15=USD|").contains("|969=0.00390625|");
        assertThat(y.indexOf("55=AAPL")).as("in id order").isLessThan(y.indexOf("55=UST10Y"));
    }

    @Test
    @DisplayName("a list for one instrument by cusip has only it")
    void aListForOneInstrumentByCusipHasOnlyIt() {
        String y = list(0, "", "91282CJL6", "1");
        assertThat(y).contains("|560=0|").contains("|146=1|").contains("|55=UST10Y|").doesNotContain("AAPL");
    }

    @Test
    @DisplayName("a list that matches nothing says so and an unsupported type is refused")
    void aListThatMatchesNothingSaysSoAndAnUnsupportedTypeIsRefused() {
        assertThat(list(0, "ZZZZ", "", "")).contains("|560=2|").doesNotContain("|146=");
        assertThat(list(0, "AAPL", "91282CJL6", "1")).as("a mismatch matches nothing").contains("|560=2|");
        assertThat(list(1, "", "", "")).as("by security type: not supported").contains("|560=1|");
    }

    @Test
    @DisplayName("a list naming the instrument by both its symbol and its cusip has it, and an unknown source "
            + "matches nothing")
    void aListNamingBothHasItAndAnUnknownSourceMatchesNothing() {
        assertThat(list(0, "UST10Y", "91282CJL6", "1")).contains("|560=0|", "|146=1|", "|55=UST10Y|");
        assertThat(list(0, "", "91282CJL6", "Z")).contains("|560=2|");
    }

    @Test
    @DisplayName("a definition describes the instrument or says it cannot match")
    void aDefinitionDescribesTheInstrumentOrSaysItCannotMatch() {
        String d = definition("", "91282CJL6");
        assertThat(d).contains("|35=d|").contains("|320=DEF-1|").contains("|323=1|")
                .contains("|55=UST10Y|48=91282CJL6|22=1|").contains("|969=0.00390625|").contains("|561=1000|");
        assertThat(definition("AAPL", "")).contains("|323=1|").contains("|55=AAPL|").contains("|969=0.01|");
        assertThat(definition("ZZZZ", "")).contains("|323=6|").contains("|58=Unknown instrument|")
                .doesNotContain("|55=");
    }

    /// T-0343: a list too large for one message is split into fragments that each fit, carrying
    /// TotNoRelatedSym and LastFragment as FIX 4.4 gives them, with every instrument once, in order.
    @Test
    @DisplayName("a large list is split into fragments that fit with every instrument once")
    void aLargeListIsSplitIntoFragmentsThatFitWithEveryInstrumentOnce() {
        InMemoryInstrumentService many = venueOf(250);
        int budget = 2_000;
        List<SecurityListEncoder> answer = fragments(new InstrumentDiscovery(many, budget), 4, "", "", "");
        assertThat(answer).hasSizeGreaterThan(5);
        List<String> symbols = new ArrayList<>();
        Set<String> responseIds = new HashSet<>();
        for (int i = 0; i < answer.size(); i++) {
            ArtioOutboundTestSupport.EncodedFrame frame = ArtioOutboundTestSupport.encode(answer.get(i));
            assertThat(frame.length()).as("fragment %d fits", i).isLessThanOrEqualTo(budget);
            String y = pipes(frame.toString());
            assertThat(y).contains("|320=REQ-1|").contains("|560=0|").contains("|393=250|")
                    .contains(i + 1 < answer.size() ? "|893=N|" : "|893=Y|");
            responseIds.add(field(y, "322"));
            Matcher symbol = Pattern.compile("\\|55=([^|]+)\\|").matcher(y);
            int count = 0;
            while (symbol.find()) {
                symbols.add(symbol.group(1));
                count++;
            }
            assertThat(y).contains("|146=" + count + "|");
        }
        assertThat(responseIds).as("one response").hasSize(1);
        assertThat(symbols).hasSize(250).doesNotHaveDuplicates();
        assertThat(symbols.get(0)).isEqualTo("SYM1");
        assertThat(symbols.get(249)).isEqualTo("SYM250");
    }

    /// T-0343: at the venue's default size, a list of thousands of instruments with full reference
    /// data is split into messages that fit Artio's session buffer with the session's header added.
    @Test
    @DisplayName("at the default size every fragment fits the session buffer")
    void atTheDefaultSizeEveryFragmentFitsTheSessionBuffer() {
        List<SecurityListEncoder> answer = fragments(new InstrumentDiscovery(venueOf(3_500)), 4, "", "", "");
        int total = 0;
        for (final SecurityListEncoder fragment : answer) {
            fragment.header().senderSubID("A-SENDER-SUB-ID").targetSubID("A-TARGET-SUB-ID")
                    .senderLocationID("LOCATION").targetLocationID("LOCATION");
            int length = ArtioOutboundTestSupport.encode(fragment).length();
            assertThat(length).isLessThan(CommonConfiguration.DEFAULT_SESSION_BUFFER_SIZE);
            total += Integer.parseInt(field(pipes(ArtioOutboundTestSupport.encode(fragment).toString()), "146"));
        }
        assertThat(answer).hasSizeGreaterThan(1);
        assertThat(total).isEqualTo(3_500);
    }

    private static InMemoryInstrumentService venueOf(final int count) {
        InMemoryInstrumentService service = new InMemoryInstrumentService();
        for (int id = 1; id <= count; id++) {
            service.applyInstrumentCreated(new Instrument(id, "SYM" + id, PriceScale.parse("0.00390625"), 0L, 0L,
                    1_000L, 0L, TradingMode.BOTH, 1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L,
                    InstrumentConfigOverrides.NONE, new InstrumentReference("TNOTE",
                            String.format("US%010d", id), SecurityIdSource.ISIN, new BigDecimal("4.125"),
                            LocalDate.of(2033, 11, 15), LocalDate.of(2023, 11, 15), "USD")),
                    Principal.SYSTEM);
        }
        return service;
    }

    private static String field(final String fix, final String tag) {
        Matcher m = Pattern.compile("\\|" + tag + "=([^|]*)\\|").matcher(fix);
        assertThat(m.find()).as("tag %s", tag).isTrue();
        return m.group(1);
    }
}
