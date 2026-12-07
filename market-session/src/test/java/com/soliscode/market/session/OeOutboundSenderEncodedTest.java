/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.session.artiogen.builder.QuoteRequestRejectEncoder;
import com.soliscode.market.session.artiogen.builder.SecurityDefinitionEncoder;
import com.soliscode.market.session.artiogen.builder.SecurityListEncoder;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.TestDialects;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0182 (Feature 040 §6.2): the messages outside the dialects ([OeOutboundSender#sendEncoded]).
@Tag("unit")
class OeOutboundSenderEncodedTest {

    private static final int BUFFER_BYTES = 2_048;

    private final OeSessionDialects dialects = dialects();
    private final OeOutboundSender sender = new OeOutboundSender(dialects, BUFFER_BYTES);
    private final List<String> sent = new ArrayList<>();

    @Test
    @DisplayName("on a FIX 4.4 session the encoder itself is given to Artio, unchanged")
    void onAFix44SessionTheEncoderItselfIsSent() {
        Session session = session(1L, "ANYONE");
        QuoteRequestRejectEncoder message = reject("No quotes");
        when(session.trySend(message)).thenReturn(7L);

        assertThat(sender.sendEncoded(session, message)).isEqualTo(7L);

        assertThat(message.header().hasSenderCompID()).as("no stand-in header").isFalse();
        assertThat(sent).isEmpty();
    }

    @Test
    @DisplayName("on a FIXT.1.1 session only the frame changes, with the session's next number")
    void onAFixtSessionOnlyTheFrameChanges() {
        assertThat(sender.sendEncoded(fixt(2L), reject("No quotes"))).isPositive();

        assertThat(sent).hasSize(1);
        assertThat(sent.getFirst()).startsWith("8=FIXT.1.1|9=").contains("|35=AG|49=MARKET|56=FIXTCLIENT|34=5|52=")
                .doesNotContain("49=S|").contains("|1128=9|131=Q-1|658=6|146=1|55=AAPL|58=No quotes|10=");
        assertThat(sent.getFirst().split("\\|1128=9\\|")).hasSize(2);
        requireFrame(sent.getFirst());
    }

    @Test
    @DisplayName("35=y: each entry has 969 in its Instrument, before 223 or last, then 561, then 15")
    void aSecurityListsEntriesAreInSp2sOrder() {
        SecurityListEncoder list = new SecurityListEncoder().securityReqID("R").securityResponseID("1")
                .securityRequestResult(0).totNoRelatedSym(3).lastFragment(true);
        SecurityListEncoder.RelatedSymGroupEncoder entry = list.relatedSymGroup(3);
        entry.instrument().symbol("BOND").securityID("91282CJL6").securityIDSource("1").couponRate(45, 1);
        entry.currency("USD").roundLot(1_000, 0).minPriceIncrement(1, 2);
        entry = entry.next();
        entry.instrument().symbol("STOCK");
        entry.roundLot(100, 0).minPriceIncrement(1, 2);
        entry = entry.next();
        entry.instrument().symbol("BARE");

        assertThat(sender.sendEncoded(fixt(3L), list)).isPositive();

        assertThat(sent.getFirst()).contains("|1128=9|320=R|322=1|560=0|393=3|893=Y|146=3|"
                + "55=BOND|48=91282CJL6|22=1|969=0.01|223=4.5|561=1000|15=USD|"
                + "55=STOCK|969=0.01|561=100|55=BARE|10=");
        requireFrame(sent.getFirst());
    }

    @Test
    @DisplayName("35=d has no 561, and 969 in its Instrument; one with no instrument is as it was")
    void aSecurityDefinitionHasNoRoundLot() {
        SecurityDefinitionEncoder found = new SecurityDefinitionEncoder().securityReqID("R").securityResponseID("1")
                .securityResponseType(1);
        found.instrument().symbol("BOND").couponRate(45, 1);
        found.currency("USD").roundLot(1_000, 0).minPriceIncrement(1, 2);
        sender.sendEncoded(fixt(4L), found);
        sender.sendEncoded(fixt(4L), new SecurityDefinitionEncoder().securityReqID("R").securityResponseID("2")
                .securityResponseType(6).text("Unknown instrument"));

        assertThat(sent.get(0)).contains("|1128=9|320=R|322=1|323=1|55=BOND|969=0.01|223=4.5|15=USD|10=");
        assertThat(sent.get(1)).contains("|1128=9|320=R|322=2|323=6|58=Unknown instrument|10=");
    }

    @Test
    @DisplayName("a message too large for the session buffer is refused, not thrown, with no number taken, and the "
            + "next is sent")
    void aMessageTooLargeIsRefused() {
        Session session = fixt(5L);
        int largest = 0;
        for (int size = BUFFER_BYTES - 400; size < BUFFER_BYTES + 400; size++) {
            long result = sender.sendEncoded(session, reject("x".repeat(size)));
            if (result > 0) {
                assertThat(largest).as("none is sent past the first refused").isEqualTo(sent.size() - 1);
                largest = sent.size();
                assertThat(sent.getLast().length()).isLessThanOrEqualTo(BUFFER_BYTES);
            } else {
                assertThat(result).isEqualTo(SessionOutboundWriter.MESSAGE_TOO_LARGE);
            }
        }
        assertThat(largest).as("some fit").isPositive().isLessThan(800);
        assertThat(sender.sendEncoded(session, reject("y".repeat(50_000))))
                .isEqualTo(SessionOutboundWriter.MESSAGE_TOO_LARGE);

        assertThat(sender.sendEncoded(session, reject("after"))).isPositive();
        assertThat(sent.getLast()).contains("|58=after|");
        requireFrame(sent.getLast());
    }

    @Test
    @DisplayName("nothing is sent on a refused session")
    void nothingIsSentOnARefusedSession() {
        Session session = session(6L, "FIXTCLIENT");
        assertThat(dialects.onAcquired(6L, "FIXTCLIENT", 1L, "FIX.4.4")).isNotNull();
        assertThat(sender.sendEncoded(session, reject("r"))).isEqualTo(OeOutboundSender.SESSION_REFUSED);
        verify(session, never()).trySend(any(Encoder.class));
        assertThat(sent).isEmpty();
    }

    /// A direct send would be FIX 4.4 on an SP2 session. Drop copy's is meant to be: its session ids
    /// overlap order entry's.
    @Test
    @DisplayName("no other class in this module sends an encoder, directly or by method reference")
    void noOtherClassSendsAnEncoder() throws IOException {
        Pattern direct = Pattern.compile("SessionOutboundWriter\\s*(\\.|::)\\s*send(Once)?\\b(?!NextInSequence)"
                + "|[sS]ession\\s*\\.\\s*trySend\\(\\s*[a-z]\\w*\\s*\\)");
        Set<String> found = new TreeSet<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (final Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String code = Files.readString(file).replaceAll("(?m)^\\s*//.*$", "");
                if (direct.matcher(code).find()) {
                    found.add(file.getFileName().toString());
                }
            }
        }
        assertThat(found).containsExactly("DropCopyService.java", "DropCopySessionHandler.java",
                "OeOutboundSender.java",
                "SessionOutboundWriter.java");
    }

    private static QuoteRequestRejectEncoder reject(final String text) {
        QuoteRequestRejectEncoder message = new QuoteRequestRejectEncoder().quoteReqID("Q-1")
                .quoteRequestRejectReason(6);
        message.relatedSymGroup(1).instrument().symbol("AAPL");
        return message.text(text);
    }

    private Session fixt(final long id) {
        assertThat(dialects.onAcquired(id, "FIXTCLIENT", 100L + id, "FIXT.1.1")).isNull();
        return session(id, "FIXTCLIENT");
    }

    private Session session(final long id, final String remote) {
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn(remote);
        Session session = mock(Session.class);
        when(session.id()).thenReturn(id);
        when(session.compositeKey()).thenReturn(key);
        when(session.lastSentMsgSeqNum()).thenReturn(4);
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong())).thenAnswer(inv -> {
            byte[] bytes = new byte[(int) inv.getArgument(2)];
            inv.getArgument(0, DirectBuffer.class).getBytes(inv.getArgument(1), bytes);
            sent.add(new String(bytes, StandardCharsets.ISO_8859_1).replace('\u0001', '|'));
            return 1L;
        });
        return session;
    }

    /// The frame's BodyLength and CheckSum are right.
    private static void requireFrame(final String message) {
        String fix = message.replace('|', '\u0001');
        int body = fix.indexOf("\u000135=") + 1;
        int trailer = fix.lastIndexOf("\u000110=") + 1;
        assertThat(fix.substring(0, body)).endsWith("\u00019=" + (trailer - body) + "\u0001");
        int sum = fix.substring(0, trailer).chars().sum() & 0xFF;
        assertThat(fix.substring(trailer)).isEqualTo(String.format("10=%03d\u0001", sum));
    }

    private static OeSessionDialects dialects() {
        List<OeFixFormatPlugin> plugins = List.of(TestDialects.standard(), TestDialects.fixt());
        SessionDialectResolver resolver = new SessionDialectResolver(Map.of("FIXTCLIENT", TestDialects.FIXT),
                id -> plugins.stream().map(OeFixFormatPlugin::manifest).filter(m -> m.formatId().equals(id))
                        .findFirst().map(DialectIdentity::of), TestDialects.STANDARD);
        return new OeSessionDialects(plugins, TestDialects.STANDARD, resolver, true,
                OeSessionSetup.byVersion("FIX.4.4"),
                new Fix44OeStandardPlugin());
    }
}
