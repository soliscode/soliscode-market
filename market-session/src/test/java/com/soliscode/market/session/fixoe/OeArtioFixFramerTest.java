/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeOrdStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0425: [OeArtioFixFramer]'s frame of a dialect plugin's body (the session header in Artio's
/// order, `PossResend`, `ApplVerID`, the body length at each width and the checksum) and its
/// refusals; and [MutableOeCancelRejectView#set]'s present and absent fields.
@Tag("unit")
class OeArtioFixFramerTest {

    private static final byte[] SENDER = ascii("VENUE");
    private static final byte[] TARGET = ascii("CLIENT1");
    private static final String SENT_AT = "52=19700101-00:00:00.000|";

    @Test
    @DisplayName("a FIX 4.4 body is framed with its session header, body length and checksum")
    void aFix44BodyIsFramed() {
        OeArtioFixFramer framer = new OeArtioFixFramer(1024);
        byte[] body = ascii("35=8|11=C-1|");

        String frame = frame(framer, body);

        String inner = "35=8|49=VENUE|56=CLIENT1|34=7|" + SENT_AT + "11=C-1|";
        String head = "8=FIX.4.4|9=" + inner.length() + "|";
        assertThat(frame).isEqualTo(head + inner + "10=" + checksum(head + inner) + "|");
    }

    @Test
    @DisplayName("a resend is marked PossResend, and a FIXT dialect's ApplVerID follows the header")
    void aResendAndAnApplVerIdAreFramed() {
        OeArtioFixFramer framer = new OeArtioFixFramer(1024);
        framer.possResend(true);
        byte[] applVerId = ascii("9");
        int length = framer.frame(ascii("35=8|11=C-1|"), 0, 12, SENDER, 0, SENDER.length, TARGET, 0,
                TARGET.length, ascii("8=FIXT.1.1"), applVerId, 0, applVerId.length, 7, 0L);

        String frame = text(framer, length);

        assertThat(frame).startsWith("8=FIXT.1.1|9=")
                .contains("|34=7|" + SENT_AT + "97=Y|1128=9|11=C-1|10=");
    }

    @Test
    @DisplayName("a possible resend is marked PossResend after SendingTime, and a plain frame has no flag")
    void aPossibleResendIsMarkedPossResend() {
        OeArtioFixFramer framer = new OeArtioFixFramer(4096);
        byte[] body = ascii("35=8|17=1|");

        framer.possResend(true);
        String marked = frame(framer, body);
        framer.possResend(false);
        String plain = frame(framer, body);

        assertThat(marked).contains("|52=").contains("|97=Y|");
        assertThat(plain).doesNotContain("97=");
    }

    @Test
    @DisplayName("the body length is written at its width, up to six digits")
    void theBodyLengthIsWrittenAtItsWidth() {
        for (final int size : new int[] {50, 500, 5_000, 50_000, 500_000}) {
            OeArtioFixFramer framer = new OeArtioFixFramer(size + 256);
            byte[] body = ascii("35=8|58=" + "x".repeat(size) + "|");

            String frame = frame(framer, body);

            String inner = frame.substring(frame.indexOf("|35=") + 1, frame.lastIndexOf("10="));
            assertThat(frame).as("size " + size).startsWith("8=FIX.4.4|9=" + inner.length() + "|35=8|");
        }
    }

    @Test
    @DisplayName("a BeginString too long for the header's room, a buffer without room for the trailer and a "
            + "body without its MsgType are refused")
    void framesThatDoNotFitAreRefused() {
        OeArtioFixFramer framer = new OeArtioFixFramer(1024);
        byte[] body = ascii("35=8|11=C-1|");
        assertThatThrownBy(() -> framer.frame(body, 0, body.length, SENDER, 0, SENDER.length, TARGET, 0,
                TARGET.length, ascii("8=" + "F".repeat(40)), new byte[0], 0, 0, 7, 0L))
                .isInstanceOf(IllegalStateException.class).hasMessageStartingWith("HEADER_RESERVE too small");

        String framed = frame(new OeArtioFixFramer(1024), body);
        int bodyLength = Integer.parseInt(framed.substring(framed.indexOf("|9=") + 3, framed.indexOf("|35=")));
        // The body starts 24 bytes in (the header's room) and the trailer is 7 bytes: one byte short.
        assertThatThrownBy(() -> frame(new OeArtioFixFramer(24 + bodyLength + 7 - 1), body))
                .isInstanceOf(IllegalStateException.class).hasMessage("frame buffer overflow");

        assertThatThrownBy(() -> frame(framer, ascii("35=8")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a cancel reject's ClOrdID, OrigClOrdID and Text are present only when given and not empty")
    void aCancelRejectsOptionalFieldsArePresentOnlyWhenGiven() {
        MutableOeCancelRejectView view = new MutableOeCancelRejectView();
        view.set("ORD-1", "C-2", "C-1", OeOrdStatus.NEW, true, 1, "Too late");
        assertThat(view.hasClOrdId()).isTrue();
        assertThat(view.clOrdId()).hasToString("C-2");
        assertThat(view.hasOrigClOrdId()).isTrue();
        assertThat(view.origClOrdId()).hasToString("C-1");
        assertThat(view.hasText()).isTrue();
        assertThat(view.text()).hasToString("Too late");

        view.set("NONE", null, null, OeOrdStatus.REJECTED, false, 0, null);
        assertThat(view.hasClOrdId()).isFalse();
        assertThat(view.clOrdId()).hasToString("");
        assertThat(view.hasOrigClOrdId()).isFalse();
        assertThat(view.origClOrdId()).hasToString("");
        assertThat(view.hasText()).isFalse();
        assertThat(view.text()).hasToString("");

        view.set("NONE", "", "", OeOrdStatus.REJECTED, false, 0, "");
        assertThat(view.hasClOrdId()).isFalse();
        assertThat(view.hasOrigClOrdId()).isFalse();
        assertThat(view.hasText()).isFalse();
    }

    private static String frame(final OeArtioFixFramer framer, final byte[] body) {
        return text(framer, framer.frame(body, 0, body.length, SENDER, 0, SENDER.length, TARGET, 0, TARGET.length,
                7, 0L));
    }

    private static String text(final OeArtioFixFramer framer, final int length) {
        byte[] bytes = new byte[length];
        framer.buffer().getBytes(framer.frameOffset(), bytes);
        assertThat(framer.frameLength()).isEqualTo(length);
        return new String(bytes, StandardCharsets.US_ASCII).replace('\u0001', '|');
    }

    private static String checksum(final String fields) {
        int sum = 0;
        for (final byte b : fields.replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII)) {
            sum += b & 0xFF;
        }
        return String.format("%03d", sum & 0xFF);
    }

    private static byte[] ascii(final String fields) {
        return fields.replace('|', '\u0001').getBytes(StandardCharsets.US_ASCII);
    }
}
