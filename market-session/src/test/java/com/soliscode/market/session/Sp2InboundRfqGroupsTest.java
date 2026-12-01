/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182 (Feature 040 §6.2): the RFQ messages read with their groups give the same entries when those
/// have fields only SP2 has, wherever they are in an entry.
@Tag("unit")
class Sp2InboundRfqGroupsTest {

    /// Fields FIX 4.4 does not have: on the Instrument, in the entry, and in Parties.
    private static final List<String> SP2_ONLY = List.of("1227=X", "2891=U", "1445=0", "2376=24");

    @Test
    @DisplayName("a list's QuoteRequest has the same lines with an SP2-only field anywhere in them")
    void aListsQuoteRequestHasTheSameLines() {
        List<String> plain = List.of("131=Q-1", "146=2",
                "55=AAPL", "48=111", "22=1", "537=1", "54=1", "38=100", "453=1", "448=11", "447=D", "452=35",
                "55=MSFT", "48=222", "22=1", "537=0", "54=2", "38=200", "453=2", "448=22", "447=D", "452=35",
                "448=33", "447=D", "452=35");
        assertThat(quoteRequest(plain)).isEqualTo("2 lines, 0 stray: AAPL/1/100/111/1/[11] MSFT/2/200/222/0/[22, 33]");
        assertEachSame(plain, Sp2InboundRfqGroupsTest::quoteRequest);
    }

    @Test
    @DisplayName("a list's QuoteRequestReject has the same entries with an SP2-only field anywhere in them")
    void aListsQuoteRequestRejectHasTheSameEntries() {
        assertEachSame(List.of("131=Q-1", "658=10", "146=2", "55=AAPL", "48=111", "22=1", "55=MSFT", "48=222",
                "22=1", "58=pass"), Sp2InboundRfqGroupsTest::quoteRequestReject);
    }

    @Test
    @DisplayName("a list's number of entries is what was sent, not what 146 says, so a wrong count is refused")
    void aWrongCountIsSeen() {
        List<String> two = List.of("55=AAPL", "54=1", "55=MSFT", "54=2");
        assertThat(quoteRequest(with("146=3", two))).startsWith("2 lines, 0 stray");
        List<String> three = new ArrayList<>(two);
        three.addAll(List.of("55=IBM", "54=1"));
        assertThat(quoteRequest(with("146=2", three))).startsWith("3 lines, 0 stray");
        List<String> before = new ArrayList<>(List.of("131=Q-1", "54=1"));
        before.addAll(with("146=2", two));
        assertThat(quoteRequest(before)).as("a line's field before the group").startsWith("2 lines");
        assertThat(quoteRequest(List.of("131=Q-1", "146=2", "48=111", "54=1", "48=222", "54=2")))
                .as("no Symbol: an entry begins with its own first field").startsWith("2 lines, 0 stray");
        assertThat(quoteRequest(List.of("131=Q-1", "146=2", "55=AAPL", "54=1", "54=2", "55=MSFT")))
                .as("a field twice in one entry").startsWith("2 lines, 1 stray");
    }

    @Test
    @DisplayName("a single request has its fields whatever their order, as in FIX 4.4")
    void aSingleRequestHasItsFieldsWhateverTheirOrder() {
        List<String> fields = List.of("131=Q-1", "38=100", "146=1", "55=AAPL", "1227=X", "54=2");
        assertThat(quoteRequest(fields)).startsWith("1 lines, 0 stray: AAPL/2/100/");
    }

    @Test
    @DisplayName("on FIX 4.4 the groups of its dictionary still end an entry at a field it does not have")
    void onFix44NothingChanges() {
        ArtioFixDecoders.QuoteRequestAcceptor acceptor = new ArtioFixDecoders.QuoteRequestAcceptor();
        acceptor.reset();
        byte[] bytes = message("R", with("146=2", List.of("55=AAPL", "1227=X", "54=1", "55=MSFT", "54=2")));
        new RelatedSymbolsParser(acceptor, "QuoteRequest").onMessage(false, new UnsafeBuffer(bytes), 0, bytes.length);
        assertThat(acceptor.linesRead).isEqualTo(1);
        assertThat(acceptor.strayFields).isPositive();
    }

    private static List<String> with(final String count, final List<String> entries) {
        List<String> fields = new ArrayList<>(List.of("131=Q-1", count));
        fields.addAll(entries);
        return fields;
    }

    private static void assertEachSame(final List<String> plain,
            final java.util.function.Function<List<String>, String> read) {
        String expected = read.apply(plain);
        assertThat(expected).contains("AAPL").contains("MSFT");
        List<String> wrong = new ArrayList<>();
        for (final String added : SP2_ONLY) {
            for (int at = plain.indexOf("146=2") + 2; at <= plain.size(); at++) {
                List<String> fields = new ArrayList<>(plain);
                fields.add(at, added);
                String actual = read.apply(fields);
                if (!actual.equals(expected)) {
                    wrong.add(added + " after " + plain.get(at - 1) + " (" + at + "): " + actual);
                }
            }
        }
        assertThat(wrong).as("expected %s", expected).isEmpty();
    }

    private static String quoteRequest(final List<String> fields) {
        ArtioFixDecoders.QuoteRequestAcceptor acceptor = new ArtioFixDecoders.QuoteRequestAcceptor();
        acceptor.reset();
        parse(new RelatedSymbolsParser(acceptor, "QuoteRequest"), "R", fields);
        StringBuilder read = new StringBuilder(acceptor.linesRead + " lines, " + acceptor.strayFields + " stray:");
        for (int i = 0; i < acceptor.linesRead; i++) {
            ArtioFixDecoders.RequestLine line = acceptor.line(i);
            line.parties.end();
            read.append(' ').append(line.symbol()).append('/').append(line.side).append('/').append(line.orderQty)
                    .append('/').append(line.securityId()).append('/').append(line.quoteType()).append('/')
                    .append(Arrays.toString(line.parties.named()));
        }
        return read.toString();
    }

    private static String quoteRequestReject(final List<String> fields) {
        ArtioFixDecoders.QuoteRequestRejectAcceptor acceptor = new ArtioFixDecoders.QuoteRequestRejectAcceptor();
        acceptor.reset();
        parse(new RelatedSymbolsParser(acceptor, "QuoteRequestReject"), "AG", fields);
        StringBuilder read = new StringBuilder(acceptor.entries + " entries:");
        for (int i = 0; i < acceptor.entries; i++) {
            read.append(' ').append(acceptor.entry(i).symbol()).append('/').append(acceptor.entry(i).securityId());
        }
        return read.toString();
    }

    private static void parse(final RelatedSymbolsParser parser, final String msgType, final List<String> fields) {
        byte[] bytes = message(msgType, fields);
        parser.onMessage(true, new UnsafeBuffer(bytes), 0, bytes.length);
    }

    private static byte[] message(final String msgType, final List<String> fields) {
        String rest = "35=" + msgType + "|49=C|56=V|34=2|52=20260101-00:00:00.000|1128=9|"
                + String.join("|", fields) + "|";
        String head = ("8=FIXT.1.1|9=" + rest.length() + "|" + rest).replace('|', '\u0001');
        int sum = head.chars().sum() & 0xFF;
        return (head + String.format("10=%03d\u0001", sum)).getBytes(StandardCharsets.US_ASCII);
    }
}
