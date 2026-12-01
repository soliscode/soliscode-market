/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.otf.OtfParser;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0182 (Feature 040 §6.2): Side (54) on a session-level `35=8` reject, from the request's bytes to
/// the reject's. SP2 repeats 1, 2, 5 and 6 and writes 7 for anything else, so a longer value must not
/// be taken for its first character. FIX 4.4 does as it did.
@Tag("unit")
class OeRejectSideTest {

    @Test
    @DisplayName("on SP2 only a whole 1, 2, 5 or 6 is repeated, and anything else is 7")
    void onSp2OnlyAWholeValueIsRepeated() {
        OeFixFormatPlugin sp2 = new Fix50Sp2OeStandardPlugin();
        for (final String side : new String[] {"1", "2", "5", "6"}) {
            assertThat(rejected(sp2, "54=" + side + "|")).as(side).contains("|54=" + side + "|");
        }
        for (final String side : new String[] {"12", "21", "55", "6 ", "1.0", "01", "3", "7", "H", "0", " 1"}) {
            assertThat(rejected(sp2, "54=" + side + "|")).as("'%s'", side).contains("|54=7|");
        }
        assertThat(rejected(sp2, "")).as("missing").contains("|54=7|");
        assertThat(rejected(sp2, "54=1|54=12|")).as("the last one counts").contains("|54=7|");
        assertThat(rejected(sp2, "54=12|54=1|")).as("the last one counts").contains("|54=1|");
    }

    @Test
    @DisplayName("FIX 4.4 still repeats a longer value's first character")
    void fix44StillRepeatsTheFirstCharacter() {
        OeFixFormatPlugin fix44 = new Fix44OeStandardPlugin();
        assertThat(rejected(fix44, "54=12|")).contains("|54=1|");
        assertThat(rejected(fix44, "54=21|")).contains("|54=2|");
        assertThat(rejected(fix44, "54=55|")).isEqualTo(rejected(fix44, "54=5|"));
    }

    @Test
    @DisplayName("a control byte is never taken for a digit: FIX 4.4 writes 1, as it did, and SP2 writes 7")
    void aControlByteIsNotADigit() {
        for (final char c : new char[] {2, 5, 6, 9}) {
            assertThat(rejected(new Fix44OeStandardPlugin(), "54=" + c + "|")).as("%d", (int) c).contains("|54=1|");
            assertThat(rejected(new Fix50Sp2OeStandardPlugin(), "54=" + c + "|")).as("%d", (int) c)
                    .contains("|54=7|");
        }
    }

    /// The reject of an order with `fields`, less what changes with the time.
    private static String rejected(final OeFixFormatPlugin dialect, final String fields) {
        AtomicReference<String> sent = new AtomicReference<>("");
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("V");
        when(key.remoteCompId()).thenReturn("C");
        Session session = mock(Session.class);
        when(session.compositeKey()).thenReturn(key);
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong())).thenAnswer(inv -> {
            byte[] bytes = new byte[(int) inv.getArgument(2)];
            inv.getArgument(0, DirectBuffer.class).getBytes(inv.getArgument(1), bytes);
            sent.set(new String(bytes, StandardCharsets.US_ASCII).replace('\u0001', '|'));
            return 1L;
        });
        InboundOrderContext context = new InboundOrderContext();
        context.reset();
        String rest = "35=D|49=C|56=V|34=2|52=20260101-00:00:00.000|11=O-1|55=AAPL|" + fields;
        byte[] request = ("8=FIX.4.4|9=" + rest.length() + "|" + rest + "10=000|").replace('|', '\u0001')
                .getBytes(StandardCharsets.US_ASCII);
        new OtfParser(context, new LongDictionary()).onMessage(new UnsafeBuffer(request), 0, request.length);

        new OeRejectSender(new OeOutboundSender(dialect)).sendOrderReject(session, 0L, 99, "Refused", context);

        assertThat(sent.get()).contains("|35=8|").contains("|11=O-1|");
        return sent.get().replaceAll("\\|(52|60|9|10)=[^|]*(?=\\|)", "");
    }
}
