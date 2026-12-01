/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.standard;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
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
import com.soliscode.market.session.InstrumentDiscovery;
import com.soliscode.market.session.OeOutboundSender;
import com.soliscode.market.session.artiogen.builder.SecurityDefinitionRequestEncoder;
import com.soliscode.market.session.artiogen.builder.SecurityListEncoder;
import com.soliscode.market.session.artiogen.builder.SecurityListRequestEncoder;
import com.soliscode.market.session.artiogen.builder.SecurityStatusEncoder;
import com.soliscode.market.session.artiogen.builder.TradingSessionStatusEncoder;
import com.soliscode.market.session.artiogen.decoder.SecurityDefinitionRequestDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityListRequestDecoder;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0182 (Feature 040 §6.2): the venue's messages outside the dialects, as an SP2 session gets them,
/// are ones the reference dictionary has: each group's first field and order among the rest. (RFQ's
/// are checked on the wire by the system tests.)
@Tag("unit")
class Sp2EncodedMessagesTest {

    private static final int BUFFER_BYTES = 8 * 1024;
    private static final int HEADER_ROOM_BYTES = 2 * 1024;

    private final InMemoryInstrumentService instruments = new InMemoryInstrumentService();
    private final InstrumentDiscovery discovery =
            new InstrumentDiscovery(instruments, BUFFER_BYTES - HEADER_ROOM_BYTES);
    private final OeOutboundSender sender = new OeOutboundSender(
            OeSessionDialects.single(new Fix50Sp2OeStandardPlugin()), BUFFER_BYTES);
    private final List<String> sent = new ArrayList<>();

    @BeforeEach
    void instruments() {
        add(1, "AAPL", InstrumentReference.NONE);
        add(2, "UST10Y", new InstrumentReference("TNOTE", "91282CJL6", SecurityIdSource.CUSIP, new BigDecimal("4.5"),
                LocalDate.of(2033, 11, 15), LocalDate.of(2023, 11, 15), "USD"));
        add(3, "BILL", new InstrumentReference("TBILL", "912797KX4", SecurityIdSource.CUSIP, null,
                LocalDate.of(2027, 1, 15), null, "USD"));
    }

    @Test
    @DisplayName("35=y is SP2's, whole, with one entry and with none")
    void securityListsAreSp2s() {
        assertThat(list(4, null)).hasSize(1);
        assertThat(sent.getFirst()).contains("|146=3|").contains("|225=20231115|969=0.01|223=4.5|561=100|15=USD|");
        list(0, "UST10Y");
        list(0, "NOBODY");
        assertThat(sent).hasSize(3).allSatisfy(Sp2EncodedMessagesTest::conforms);
    }

    @Test
    @DisplayName("a 35=y in fragments is SP2's, each fits the session buffer, and none is lost")
    void fragmentsFitTheSessionBuffer() {
        for (int id = 4; id <= 400; id++) {
            add(id, "SYMBOL" + id, new InstrumentReference("TNOTE", "CUSIP" + id, SecurityIdSource.CUSIP,
                    new BigDecimal("4.5"), LocalDate.of(2033, 11, 15), LocalDate.of(2023, 11, 15), "USD"));
        }
        assertThat(list(4, null)).hasSizeGreaterThan(3);
        assertThat(sent).allSatisfy(Sp2EncodedMessagesTest::conforms)
                .allSatisfy(message -> assertThat(message.length()).isLessThanOrEqualTo(BUFFER_BYTES));
        assertThat(String.join("", sent).split("\\|55=", -1)).as("every instrument, once").hasSize(401);
        assertThat(sent.subList(0, sent.size() - 1)).allMatch(m -> m.contains("|893=N|"));
        assertThat(sent.getLast()).contains("|893=Y|");
    }

    @Test
    @DisplayName("35=d is SP2's, with the instrument and without it, and has no RoundLot")
    void securityDefinitionsAreSp2s() {
        for (final String symbol : new String[] {"AAPL", "UST10Y", "BILL", "NOBODY"}) {
            SecurityDefinitionRequestEncoder request = new SecurityDefinitionRequestEncoder().securityReqID("R")
                    .securityRequestType(0);
            request.instrument().symbol(symbol);
            SecurityDefinitionRequestDecoder decoder = new SecurityDefinitionRequestDecoder();
            MutableAsciiBuffer buffer = new MutableAsciiBuffer(new byte[1024]);
            long encoded = encode(request, buffer);
            decoder.decode(buffer, Encoder.offset(encoded), Encoder.length(encoded));
            send(discovery.securityDefinition(decoder));
        }
        assertThat(sent).hasSize(4).allSatisfy(Sp2EncodedMessagesTest::conforms)
                .noneMatch(m -> m.contains("|561="));
    }

    @Test
    @DisplayName("35=f is SP2's")
    void securityStatusIsSp2s() {
        for (final int status : new int[] {2, 9, 17, 18, 20, 21, 22}) {
            SecurityStatusEncoder message = new SecurityStatusEncoder();
            message.instrument().symbol("AAPL");
            send(message.securityTradingStatus(status));
        }
        assertThat(sent).hasSize(7).allSatisfy(Sp2EncodedMessagesTest::conforms);
    }

    /// The dictionary lists only numbered values. The specification (OnixS, FIX 5.0 SP2) allows both of
    /// these: 336 can have "Bilaterally agreed values of data type "String" that start with a
    /// character", and 340 "any value conforming to the data type Reserved100Plus".
    @Test
    @DisplayName("the rate warning's 35=h is SP2's, with a session name and a status of the venue's own")
    void theRateWarningIsSp2s() {
        send(new TradingSessionStatusEncoder().tradingSessionID("SESSION").tradSesStatus(101).text("Rate limit"));
        assertThat(problems(sent.getFirst())).containsExactlyInAnyOrder(
                "TradingSessionID (336) has no value SESSION", "TradSesStatus (340) has no value 101");
    }

    private static void conforms(final String message) {
        assertThat(problems(message)).as(message).isEmpty();
    }

    private static List<String> problems(final String message) {
        assertThat(message).startsWith("8=FIXT.1.1|").contains("|1128=9|");
        String type = message.replaceAll("^.*?\\|(35=[^|]*\\|).*$", "$1");
        String fields = message.substring(message.indexOf("|1128=9|") + "|1128=9|".length(),
                message.lastIndexOf("|10=") + 1);
        return FixDictionary.fix50Sp2().problems((type + fields).replace('|', '\u0001'));
    }

    private List<SecurityListEncoder> list(final int type, final @Nullable String symbol) {
        SecurityListRequestEncoder request = new SecurityListRequestEncoder().securityReqID("R")
                .securityListRequestType(type);
        if (symbol != null) {
            request.instrument().symbol(symbol);
        }
        SecurityListRequestDecoder decoder = new SecurityListRequestDecoder();
        MutableAsciiBuffer buffer = new MutableAsciiBuffer(new byte[1024]);
        long encoded = encode(request, buffer);
        decoder.decode(buffer, Encoder.offset(encoded), Encoder.length(encoded));
        List<SecurityListEncoder> answer = discovery.securityList(decoder);
        answer.forEach(this::send);
        return answer;
    }

    private static long encode(final Encoder message, final MutableAsciiBuffer into) {
        message.header().beginString("FIX.4.4").senderCompID("C").targetCompID("V").msgSeqNum(1)
                .sendingTime("20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII));
        return message.encode(into, 0);
    }

    private void send(final Encoder message) {
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("V".repeat(60));
        when(key.remoteCompId()).thenReturn("C".repeat(60));
        Session session = mock(Session.class);
        when(session.compositeKey()).thenReturn(key);
        when(session.lastSentMsgSeqNum()).thenReturn(1_000_000);
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong())).thenAnswer(inv -> {
            byte[] bytes = new byte[(int) inv.getArgument(2)];
            inv.getArgument(0, DirectBuffer.class).getBytes(inv.getArgument(1), bytes);
            sent.add(new String(bytes, StandardCharsets.US_ASCII).replace('\u0001', '|'));
            return 1L;
        });
        assertThat(sender.sendEncoded(session, message)).isPositive();
    }

    private void add(final int id, final String symbol, final InstrumentReference reference) {
        instruments.applyInstrumentCreated(new Instrument(id, symbol, PriceScale.parse("0.01"), 0L, 0L, 100L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L,
                InstrumentConfigOverrides.NONE, reference), Principal.SYSTEM);
    }
}
