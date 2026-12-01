/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.otf.OtfParser;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182: what the first scan of a message reads, with a data field in it.
@Tag("unit")
class InboundDataFieldScanTest {

    private static final String INSIDE = "x|11=EVIL|41=EVIL|54=2|55=EVIL|1128=7|43=Y|49=EVIL|34=99|530=7|y";
    private static final int START = 13; // the message is not at the buffer's start

    @Test
    @DisplayName("on FIXT.1.1, what is inside a data field of an order message is not read, and what follows it is")
    void whatIsInsideADataFieldIsNotRead() {
        for (final String type : new String[] {"D", "F", "G", "q"}) {
            InboundOrderContext scan = scan("FIXT.1.1", type, "354=" + INSIDE.length() + "|355=" + INSIDE + "|");
            assertThat(scan.clOrdId).as(type).isEqualTo("C-1");
            assertThat(scan.origClOrdId).as(type).isEqualTo("O-1");
            assertThat(scan.symbol).as("%s: after the data", type).isEqualTo("AAPL");
            assertThat((char) scan.side).as(type).isEqualTo('1');
            assertThat(scan.possDup).as(type).isFalse();
            assertThat(scan.senderMismatch).as(type).isFalse();
            assertThat(scan.msgSeqNum).as(type).isEqualTo(5);
            assertThat(scan.massCancelRequestType).as(type).isEqualTo('1');
            assertThat(scan.applVerIdDiffers("9".getBytes(StandardCharsets.US_ASCII))).as(type).isFalse();
        }
    }

    @Test
    @DisplayName("a wrong length, a pair of another message and a length past the end hide nothing")
    void aWrongLengthHidesNothing() {
        for (final String data : new String[] {"354=3|355=x|11=SEEN|", "1401=9|1402=x|11=SEEN|",
            "354=99999|355=x|11=SEEN|", "354=x|355=x|11=SEEN|", "355=x|11=SEEN|", "354=9|58=t|355=x|11=SEEN|"}) {
            assertThat(scan("FIXT.1.1", "q", data).clOrdId).as(data).isEqualTo("SEEN");
        }
    }

    @Test
    @DisplayName("a MsgSeqNum that cannot be read hides nothing after it, and the last that can be is kept")
    void aBadMsgSeqNumHidesNothing() {
        for (final String bad : new String[] {"34=x|", "34=|", "34=-1|", "34=99999999999|", "34=2147483648|"}) {
            InboundOrderContext scan = scan("FIXT.1.1", "G", bad + "11=SEEN|41=SEEN2|1128=7|");
            assertThat(scan.clOrdId).as(bad).isEqualTo("SEEN");
            assertThat(scan.origClOrdId).as(bad).isEqualTo("SEEN2");
            assertThat(scan.applVerIdDiffers("9".getBytes(StandardCharsets.US_ASCII))).as(bad).isTrue();
            assertThat(scan.msgSeqNum).as(bad).isEqualTo(5);
        }
        assertThat(scan("FIXT.1.1", "G", "34=2147483647|").msgSeqNum).as("ten digits").isEqualTo(2147483647);
    }

    @Test
    @DisplayName("FIX 4.4, and other messages, are read as they were")
    void fix44AndOtherMessagesAreReadAsTheyWere() {
        String data = "354=" + INSIDE.length() + "|355=" + INSIDE + "|";
        assertThat(scan("FIX.4.4", "D", data).clOrdId).isEqualTo("EVIL");
        assertThat(scan("FIXT.1.1", "R", data).clOrdId).isEqualTo("EVIL");
    }

    private static InboundOrderContext scan(final String version, final String type, final String data) {
        String rest = "35=" + type + "|49=CLIENT|56=V|34=5|52=20260101-00:00:00.000|1128=9|11=C-1|41=O-1|530=1|54=1|"
                + data + "55=AAPL|";
        String message = ("8=" + version + "|9=" + rest.length() + "|" + rest + "10=000|").replace('|', '\u0001');
        byte[] bytes = new byte[START + message.length() + 40];
        java.util.Arrays.fill(bytes, (byte) 1); // an SOH wherever a length past the end points
        System.arraycopy(message.getBytes(StandardCharsets.US_ASCII), 0, bytes, START, message.length());
        InboundOrderContext scan = new InboundOrderContext();
        scan.reset();
        scan.expectedSender = "CLIENT";
        scan.scan(new OtfParser(scan, new LongDictionary()), new UnsafeBuffer(bytes), START, message.length(),
                type.charAt(0));
        return scan;
    }
}
