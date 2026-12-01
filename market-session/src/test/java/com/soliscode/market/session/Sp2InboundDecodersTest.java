/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.artiogen.decoder.OrderMassStatusRequestDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityDefinitionRequestDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityListRequestDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityStatusRequestDecoder;

import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182 (Feature 040 §6.2): the generated FIX 4.4 decoders that order entry reads requests with give
/// the same values when the request has fields only SP2 has, wherever they are.
@Tag("unit")
class Sp2InboundDecodersTest {

    private static final String[] HEADER = {"49=C", "56=V", "34=2", "52=20260101-00:00:00.000"};
    /// Fields FIX 4.4 does not have: on the Instrument, on the message, and a group with one in it.
    private static final List<List<String>> SP2_ONLY = List.of(List.of("1227=X"), List.of("2422=7"),
            List.of("1151=G", "2891=U"), List.of("1018=1", "1019=P", "1050=D", "1051=1", "2376=24"),
            List.of("453=1", "448=P", "447=D", "452=1", "2376=24"));

    @Test
    @DisplayName("35=AF, e, x and c are read the same with SP2-only fields anywhere, and 1128 anywhere in the header")
    void requestsAreReadTheSameWithSp2OnlyFieldsAnywhere() {
        assertSame("AF", List.of("584=MS-1", "585=1", "55=AAPL", "48=91282CJL6", "22=1"), fix -> {
            OrderMassStatusRequestDecoder d = new OrderMassStatusRequestDecoder();
            d.decode(fix, 0, fix.capacity());
            return d.massStatusReqIDAsString() + " " + d.massStatusReqType() + " " + d.symbolAsString() + " "
                    + d.securityIDAsString() + " " + d.securityIDSourceAsString();
        });
        assertSame("e", List.of("324=SS-1", "55=AAPL", "48=91282CJL6", "22=1", "263=1"), fix -> {
            SecurityStatusRequestDecoder d = new SecurityStatusRequestDecoder();
            d.decode(fix, 0, fix.capacity());
            return d.securityStatusReqIDAsString() + " " + d.symbolAsString() + " " + d.securityIDAsString() + " "
                    + d.subscriptionRequestType();
        });
        assertSame("x", List.of("320=R-1", "559=0", "55=AAPL", "48=91282CJL6", "22=1"), fix -> {
            SecurityListRequestDecoder d = new SecurityListRequestDecoder();
            d.decode(fix, 0, fix.capacity());
            return d.securityReqIDAsString() + " " + d.securityListRequestType() + " " + d.symbolAsString() + " "
                    + d.securityIDAsString() + " " + d.securityIDSourceAsString();
        });
        assertSame("c", List.of("320=R-1", "321=0", "55=AAPL", "48=91282CJL6", "22=1"), fix -> {
            SecurityDefinitionRequestDecoder d = new SecurityDefinitionRequestDecoder();
            d.decode(fix, 0, fix.capacity());
            return d.securityReqIDAsString() + " " + d.securityRequestType() + " " + d.symbolAsString() + " "
                    + d.securityIDAsString() + " " + d.securityIDSourceAsString();
        });
    }

    private static void assertSame(final String msgType, final List<String> body,
            final Function<MutableAsciiBuffer, String> read) {
        List<String> plain = new ArrayList<>(List.of(HEADER));
        plain.addAll(body);
        String expected = read.apply(message(msgType, plain));
        assertThat(expected).as("read at all").contains("AAPL").contains("91282CJL6");
        for (int at = 0; at <= HEADER.length; at++) {
            List<String> fields = new ArrayList<>(plain);
            fields.add(at, "1128=9");
            assertThat(read.apply(message(msgType, fields))).as("%s %s", msgType, fields).isEqualTo(expected);
        }
        for (final List<String> added : SP2_ONLY) {
            for (int at = HEADER.length; at <= plain.size(); at++) {
                List<String> fields = new ArrayList<>(plain);
                fields.addAll(at, added);
                fields.add(HEADER.length, "1128=9");
                assertThat(read.apply(message(msgType, fields))).as("%s %s", msgType, fields).isEqualTo(expected);
            }
        }
    }

    private static MutableAsciiBuffer message(final String msgType, final List<String> fields) {
        String rest = "35=" + msgType + "|" + String.join("|", fields) + "|";
        String head = ("8=FIXT.1.1|9=" + rest.length() + "|" + rest).replace('|', '\u0001');
        int sum = head.chars().sum() & 0xFF;
        return new MutableAsciiBuffer((head + String.format("10=%03d\u0001", sum))
                .getBytes(StandardCharsets.US_ASCII));
    }
}
