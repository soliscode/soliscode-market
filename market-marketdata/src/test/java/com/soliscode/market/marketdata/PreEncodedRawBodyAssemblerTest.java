package com.soliscode.market.marketdata;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Verifies `PreEncodedRawBodyAssembler`'s splice + MsgType-strip logic per
/// `substrate-refactor-design.md §3`. Tests the assembler in isolation; the
/// QFJ-typed wrapper classes are exercised end-to-end in
/// `PreEncodedRawBodyMessageTest`.
@Tag("unit")
class PreEncodedRawBodyAssemblerTest {

    private static final char SOH = (char) 0x01;

    @Test
    void splice_writesMdReqIdImmediatelyAfterMsgTypeStripWhenSpliceEqualsPrefixLen() {
        // body: "35=X<SOH>83=42<SOH>55=INST-1<SOH>"
        final byte[] body = ascii("35=X" + SOH + "83=42" + SOH + "55=INST-1" + SOH);
        final int spliceOffset = 5; // immediately after "35=X<SOH>"

        final PreEncodedRawBodyAssembler asm = new PreEncodedRawBodyAssembler(256);
        asm.buildBody(ascii("REQ-7"), 0, 5, body, 0, body.length, spliceOffset);

        // Assembled body should be: "262=REQ-7<SOH>83=42<SOH>55=INST-1<SOH>"
        // — MsgType prefix stripped, MDReqID spliced, rest of body preserved.
        assertThat(toString(asm)).isEqualTo("262=REQ-7" + SOH + "83=42" + SOH + "55=INST-1" + SOH);
    }

    @Test
    void splice_writesPreSpliceBytesWhenSpliceGreaterThanPrefixLen() {
        // Theoretical: a future plugin reserves a pre-262 field, say "1129=X<SOH>".
        // body: "35=X<SOH>1129=X<SOH>83=42<SOH>"
        // spliceOffset = 5 + 7 = 12 (after `1129=X<SOH>` (7 bytes), before `83`)
        final byte[] body = ascii("35=X" + SOH + "1129=X" + SOH + "83=42" + SOH);
        final int spliceOffset = 5 + 7;

        final PreEncodedRawBodyAssembler asm = new PreEncodedRawBodyAssembler(256);
        asm.buildBody(ascii("REQ-9"), 0, 5, body, 0, body.length, spliceOffset);

        assertThat(toString(asm))
                .isEqualTo("1129=X" + SOH + "262=REQ-9" + SOH + "83=42" + SOH);
    }

    @Test
    void noSplice_stripsMsgTypeAndWritesBodyVerbatim() {
        // body: "35=h<SOH>340=2<SOH>" (TradingSessionStatus — no MDReqID)
        final byte[] body = ascii("35=h" + SOH + "340=2" + SOH);

        final PreEncodedRawBodyAssembler asm = new PreEncodedRawBodyAssembler(256);
        asm.buildBody(ascii("UNUSED"), 0, 6, body, 0, body.length, -1);

        // MsgType stripped; no 262= inserted; body otherwise verbatim.
        assertThat(toString(asm)).isEqualTo("340=2" + SOH);
        assertThat(toString(asm)).doesNotContain("262=");
        assertThat(toString(asm)).doesNotContain("35=");
    }

    @Test
    void splice_handlesMultiCharMsgType() {
        // FIX 5.0 uses 2-char MsgTypes (e.g., "35=AB<SOH>"); the assembler must
        // scan for the first SOH rather than assume a fixed prefix length.
        final byte[] body = ascii("35=AB" + SOH + "83=10" + SOH);
        final int spliceOffset = 6; // after "35=AB<SOH>"

        final PreEncodedRawBodyAssembler asm = new PreEncodedRawBodyAssembler(256);
        asm.buildBody(ascii("REQ-X"), 0, 5, body, 0, body.length, spliceOffset);

        assertThat(toString(asm)).isEqualTo("262=REQ-X" + SOH + "83=10" + SOH);
    }

    @Test
    void splice_honorsBodyOffsetWhenBodyEmbeddedInLargerBuffer() {
        // Plugin emits into a per-plugin shared buffer at arbitrary offsets.
        // Assembler must honor the offset parameter, not assume offset=0.
        final byte[] outer = new byte[256];
        final byte[] payload = ascii("35=X" + SOH + "83=99" + SOH);
        final int bodyOffset = 64;
        System.arraycopy(payload, 0, outer, bodyOffset, payload.length);

        final PreEncodedRawBodyAssembler asm = new PreEncodedRawBodyAssembler(256);
        asm.buildBody(ascii("REQ-O"), 0, 5, outer, bodyOffset, payload.length, 5);

        assertThat(toString(asm)).isEqualTo("262=REQ-O" + SOH + "83=99" + SOH);
    }

    @Test
    void splice_supportsMdReqIdWithMixedAscii() {
        // MDReqID is typically opaque alphanumeric + dash; verify char-by-char copy
        // doesn't mangle the value.
        final byte[] body = ascii("35=X" + SOH + "268=0" + SOH);
        final PreEncodedRawBodyAssembler asm = new PreEncodedRawBodyAssembler(256);

        asm.buildBody(ascii("client-A-req.42_BIDS"), 0, 20, body, 0, body.length, 5);

        assertThat(toString(asm))
                .isEqualTo("262=client-A-req.42_BIDS" + SOH + "268=0" + SOH);
    }

    @Test
    void buildBody_reusesBufferAcrossCallsWithoutLeakingPriorContent() {
        final PreEncodedRawBodyAssembler asm = new PreEncodedRawBodyAssembler(256);

        // First call with a long MDReqID.
        final byte[] body1 = ascii("35=X" + SOH + "83=1" + SOH);
        asm.buildBody(ascii("LONG-REQUEST-ID-AAAAAA"), 0, 22, body1, 0, body1.length, 5);
        final String first = toString(asm);

        // Second call with a much shorter MDReqID — must not see trailing
        // bytes from the prior assembled content.
        final byte[] body2 = ascii("35=W" + SOH + "268=0" + SOH);
        asm.buildBody(ascii("R"), 0, 1, body2, 0, body2.length, 5);
        final String second = toString(asm);

        assertThat(first).isEqualTo("262=LONG-REQUEST-ID-AAAAAA" + SOH + "83=1" + SOH);
        assertThat(second).isEqualTo("262=R" + SOH + "268=0" + SOH);
        assertThat(second).doesNotContain("AAA");
    }

    @Test
    void buildBody_throwsWhenBodyHasNoSohTerminatingMsgType() {
        final byte[] malformed = "35=X with no SOH".getBytes(StandardCharsets.US_ASCII);
        final PreEncodedRawBodyAssembler asm = new PreEncodedRawBodyAssembler(256);

        assertThatThrownBy(() -> asm.buildBody(ascii("REQ-X"), 0, 5, malformed, 0, malformed.length, 5))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("`35=<MsgType><SOH>`");
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static byte[] ascii(final String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static String toString(final PreEncodedRawBodyAssembler asm) {
        final StringBuilder sb = new StringBuilder();
        asm.appendTo(sb);
        return sb.toString();
    }
}
