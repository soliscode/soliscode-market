package com.soliscode.market.marketdata;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// End-to-end wiring test for `PreEncodedRawIncrementalRefreshMessage` and
/// `PreEncodedRawSnapshotMessage`. Verifies each typed QFJ message correctly
/// delegates `buildBody` → assembler and `calculateString` → assembler-append,
/// producing the spliced body bytes when QFJ asks for them during message
/// serialization (`substrate-refactor-design.md §3`).
@Tag("unit")
class PreEncodedRawBodyMessageTest {

    private static final char SOH = (char) 0x01;

    @Test
    void incrementalRefreshMessage_writesSplicedBodyViaCalculateString() {
        final PreEncodedRawIncrementalRefreshMessage msg =
                new PreEncodedRawIncrementalRefreshMessage(512);

        // Plugin-emitted 35=X body: "35=X<SOH>83=42<SOH>55=INST-1<SOH>268=0<SOH>"
        final byte[] body = ascii("35=X" + SOH + "83=42" + SOH + "55=INST-1" + SOH + "268=0" + SOH);
        msg.buildBody(ascii("REQ-A"), 0, 5, body, 0, body.length, /*spliceOffset=*/ 5);

        final StringBuilder sb = new StringBuilder();
        msg.calculateString(sb, new int[0], new int[0]);

        // calculateString returns body fields only (QFJ writes 8/9/35/34/49/52/56/10
        // around them). MsgType is stripped because QFJ writes 35=X itself.
        assertThat(sb.toString())
                .isEqualTo("262=REQ-A" + SOH + "83=42" + SOH + "55=INST-1" + SOH + "268=0" + SOH);
        assertThat(sb.toString()).doesNotContain("35=X");
    }

    @Test
    void snapshotMessage_writesSplicedBodyViaCalculateString() {
        final PreEncodedRawSnapshotMessage msg = new PreEncodedRawSnapshotMessage(512);

        // Plugin-emitted 35=W body.
        final byte[] body = ascii("35=W" + SOH + "83=100" + SOH + "55=INST-7" + SOH + "268=2" + SOH);
        msg.buildBody(ascii("REQ-B"), 0, 5, body, 0, body.length, /*spliceOffset=*/ 5);

        final StringBuilder sb = new StringBuilder();
        msg.calculateString(sb, new int[0], new int[0]);

        assertThat(sb.toString())
                .isEqualTo("262=REQ-B" + SOH + "83=100" + SOH + "55=INST-7" + SOH + "268=2" + SOH);
        assertThat(sb.toString()).doesNotContain("35=W");
    }

    @Test
    void incrementalRefreshMessage_qfjSerializationIncludesSpliced262() {
        // End-to-end through QFJ: toString() invokes calculateString. The
        // resulting wire string must include the standard FIX header (QFJ-stamped
        // 35=X, 8=..., 9=..., 10=...) and the spliced 262 in the body.
        final PreEncodedRawIncrementalRefreshMessage msg =
                new PreEncodedRawIncrementalRefreshMessage(512);

        final byte[] body = ascii("35=X" + SOH + "83=7" + SOH + "55=ABC" + SOH + "268=0" + SOH);
        msg.buildBody(ascii("REQ-Z"), 0, 5, body, 0, body.length, 5);

        final String wire = msg.toString();

        // QFJ writes 35=X in the header. Body contains the spliced 262.
        assertThat(wire).contains("35=X");
        assertThat(wire).contains("262=REQ-Z");
        assertThat(wire).contains("83=7");
        assertThat(wire).contains("55=ABC");
        // No double-MsgType: there is exactly one "35=" in the message.
        assertThat(countOccurrences(wire, "35=")).isEqualTo(1);
    }

    @Test
    void snapshotMessage_qfjSerializationIncludesSpliced262() {
        final PreEncodedRawSnapshotMessage msg = new PreEncodedRawSnapshotMessage(512);

        final byte[] body = ascii("35=W" + SOH + "55=XYZ" + SOH + "268=0" + SOH);
        msg.buildBody(ascii("REQ-S"), 0, 5, body, 0, body.length, 5);

        final String wire = msg.toString();

        assertThat(wire).contains("35=W");
        assertThat(wire).contains("262=REQ-S");
        assertThat(wire).contains("55=XYZ");
        assertThat(countOccurrences(wire, "35=")).isEqualTo(1);
    }

    @Test
    void noSpliceFallback_writesBodyWithoutMdReqId() {
        // Some message types (e.g. 35=h TradingSessionStatus) do not carry MDReqID.
        // The dispatcher passes spliceOffset = -1; the assembler skips the splice
        // step. (Note: the wrapping typed class is still 35=X here since the
        // no-splice path can coexist with that MsgType; the test exercises the
        // assembler branch through the typed message API.)
        final PreEncodedRawIncrementalRefreshMessage msg =
                new PreEncodedRawIncrementalRefreshMessage(512);

        final byte[] body = ascii("35=X" + SOH + "55=NOSPL" + SOH + "268=0" + SOH);
        msg.buildBody(ascii("UNUSED"), 0, 6, body, 0, body.length, /*spliceOffset=*/ -1);

        final StringBuilder sb = new StringBuilder();
        msg.calculateString(sb, new int[0], new int[0]);

        assertThat(sb.toString()).isEqualTo("55=NOSPL" + SOH + "268=0" + SOH);
        assertThat(sb.toString()).doesNotContain("262=");
    }

    @Test
    void instanceReuseAcrossMultipleSubscribersProducesDistinctWires() {
        // Single shared message instance fan-out: one body bytes, two MDReqIDs.
        final PreEncodedRawIncrementalRefreshMessage msg =
                new PreEncodedRawIncrementalRefreshMessage(512);
        final byte[] body = ascii("35=X" + SOH + "83=1" + SOH + "55=INST" + SOH + "268=0" + SOH);

        msg.buildBody(ascii("SUB-A"), 0, 5, body, 0, body.length, 5);
        final StringBuilder sbA = new StringBuilder();
        msg.calculateString(sbA, new int[0], new int[0]);

        msg.buildBody(ascii("SUB-B"), 0, 5, body, 0, body.length, 5);
        final StringBuilder sbB = new StringBuilder();
        msg.calculateString(sbB, new int[0], new int[0]);

        assertThat(sbA.toString()).contains("262=SUB-A");
        assertThat(sbB.toString()).contains("262=SUB-B");
        assertThat(sbA.toString()).doesNotContain("SUB-B");
        assertThat(sbB.toString()).doesNotContain("SUB-A");
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static byte[] ascii(final String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static int countOccurrences(final String haystack, final String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) != -1) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
