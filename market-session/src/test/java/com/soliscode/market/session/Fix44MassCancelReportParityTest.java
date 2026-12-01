/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.session.artiogen.builder.OrderMassCancelReportEncoder;
import com.soliscode.market.session.fixoe.MutableOeMassCancelReportView;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;
import com.soliscode.market.session.fixoe.plugins.fix50sp2standard.Fix50Sp2OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182: FIX 4.4's `35=r`, which its dialect now writes, is byte for byte what Artio's generated
/// encoder wrote before, for every shape the venue sends. FIX 4.4 has no `MassActionReportID (1369)`.
@Tag("unit")
class Fix44MassCancelReportParityTest {

    private static final long TIME = Instant.parse("2026-03-09T14:07:05.042Z").toEpochMilli();
    private static final char SOH = '\u0001';

    private final Fix44OeStandardPlugin plugin = new Fix44OeStandardPlugin();
    private final byte[] out = new byte[8 * 1024];

    @Test
    @DisplayName("every accepted and rejected mass cancel report is byte identical, with no 1369")
    void everyMassCancelReportIsByteIdentical() {
        int compared = 0;
        for (final char type : new char[] {'1', '7', '5', 'A'}) {
            for (final @Nullable String text : new String[] {null, "", "Timed out: 2 of 3 confirmed"}) {
                for (final @Nullable String symbol : new String[] {null, "", "AAPL"}) {
                    for (final int affected : new int[] {0, 3, 100_000}) {
                        assertSame(new MutableOeMassCancelReportView()
                                .accepted("M1", type, affected, symbol, text, TIME));
                        compared++;
                    }
                }
                for (final @Nullable String clOrdId : new String[] {null, "M1"}) {
                    for (final String reason : new String[] {"99", "0"}) {
                        assertSame(new MutableOeMassCancelReportView().rejected(clOrdId, type, reason, text, TIME));
                        compared++;
                    }
                }
            }
        }
        assertThat(compared).isEqualTo(4 * 3 * (3 * 3 + 2 * 2));
    }

    @Test
    @DisplayName("T-0487: on both versions a report with the longest ClOrdID, Symbol and text fits in 8 KiB, and one "
            + "whose type is a NUL byte is written")
    void theLongestReportFits() {
        byte[] body = new byte[8192];
        String id = "M".repeat(1024);
        for (final OeFixFormatPlugin dialect : List.of(new Fix44OeStandardPlugin(), new Fix50Sp2OeStandardPlugin())) {
            for (final char type : new char[] {'7', (char) 0}) {
                for (final MutableOeMassCancelReportView view : List.of(
                        new MutableOeMassCancelReportView().accepted(id, type, 100_000, "S".repeat(64), null, TIME),
                        new MutableOeMassCancelReportView().rejected(id, type, "1", "SecurityID " + "I".repeat(64)
                                + " (SecurityIDSource " + "1".repeat(64) + ") is not Symbol " + "S".repeat(64),
                                TIME))) {
                    int length = dialect.encodeMassCancelReportBody(view.massActionReportId("1234abcd-1"), body, 0);
                    assertThat(length).isPositive();
                    assertThat(new String(body, 0, length, StandardCharsets.US_ASCII))
                            .contains(SOH + "11=" + id + SOH, SOH + "530=" + type + SOH);
                }
            }
        }
    }

    @Test
    @DisplayName("T-0487: on both versions, a report of a request with no ClOrdID has no tag 11")
    void aReportOfARequestWithNoClOrdIdHasNoTag11() {
        for (final OeFixFormatPlugin dialect : List.of(new Fix44OeStandardPlugin(), new Fix50Sp2OeStandardPlugin())) {
            for (final MutableOeMassCancelReportView view : List.of(
                    new MutableOeMassCancelReportView().accepted("", '7', 1, null, null, TIME),
                    new MutableOeMassCancelReportView().rejected("", '7', "99", "text", TIME),
                    new MutableOeMassCancelReportView().rejected(null, '7', "99", "text", TIME))) {
                assertThat(view.clOrdId().toString()).isEmpty();
                int length = dialect.encodeMassCancelReportBody(view.massActionReportId("1234abcd-1"), out, 0);
                assertThat(new String(out, 0, length, StandardCharsets.US_ASCII)).contains(SOH + "37=NONE" + SOH)
                        .doesNotContain(SOH + "11=");
            }
        }
    }

    @Test
    @DisplayName("a report that does not fit is not written")
    void aReportThatDoesNotFitIsNotWritten() {
        MutableOeMassCancelReportView view = new MutableOeMassCancelReportView()
                .accepted("M1", '7', 1, null, null, TIME);
        assertThat(plugin.encodeMassCancelReportBody(view, new byte[16], 0)).isEqualTo(-1);
        assertThat(plugin.encodeMassCancelReportBody(view, out, out.length - 8)).isEqualTo(-1);
    }

    private void assertSame(final MutableOeMassCancelReportView view) {
        view.massActionReportId("1234abcd-1");
        int length = plugin.encodeMassCancelReportBody(view, out, 0);
        assertThat(length).isPositive();
        String body = new String(out, 0, length, StandardCharsets.US_ASCII);
        assertThat(body).isEqualTo(generated(view)).doesNotContain(SOH + "1369=");
    }

    /// What `ArtioSessionSink` sent before, call for call, without the header and trailer.
    private static String generated(final MutableOeMassCancelReportView view) {
        OrderMassCancelReportEncoder enc = new OrderMassCancelReportEncoder();
        enc.orderID(view.orderId());
        enc.clOrdID(view.clOrdId());
        enc.massCancelRequestType(view.massCancelRequestType());
        enc.massCancelResponse(view.massCancelResponse());
        if (view.hasMassCancelRejectReason()) {
            enc.massCancelRejectReason(view.massCancelRejectReason());
        }
        if (view.hasTotalAffectedOrders()) {
            enc.totalAffectedOrders(view.totalAffectedOrders());
        }
        if (view.hasSymbol()) {
            enc.instrument().symbol(view.symbol());
        }
        if (view.hasText()) {
            enc.text(view.text());
        }
        enc.transactTime("20260309-14:07:05.042".getBytes(StandardCharsets.US_ASCII));
        String message = new String(ArtioOutboundTestFrames.bytes(enc), StandardCharsets.US_ASCII);
        // the body's own fields, after the header's, and before the checksum
        String header = "|8|9|35|49|56|34|52|";
        return "35=r" + SOH + String.join("", Arrays.stream(message.split(String.valueOf(SOH)))
                .filter(f -> !header.contains("|" + f.substring(0, f.indexOf('=')) + "|") && !f.startsWith("10="))
                .map(f -> f + SOH).toList());
    }
}
