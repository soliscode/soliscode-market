/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0034 / ADR-034 — unit tests for [MdArtioFixFramer]'s dialect-aware
/// framing: the FIXT.1.1 header (`8=FIXT.1.1` + `1128=<applVerId>`) and the
/// back-compatible FIX 4.4 shape (`8=FIX.4.4`, no `1128`). Both assert
/// `BodyLength (9)` and `CheckSum (10)` are internally consistent so the
/// framed bytes are valid FIX, not merely the right substrings.
final class MdArtioFixFramerTest {

    private static final byte SOH = 0x01;
    private static final char SOH_CH = (char) SOH;

    private final MdArtioFixFramer framer = new MdArtioFixFramer(1024);

    @Test
    void framesFixt11SnapshotWithApplVerIdAfterTargetCompId() {
        final byte[] body = ascii("35=W" + SOH_CH + "55=INST" + SOH_CH + "268=0" + SOH_CH);
        final byte[] beginString = ascii("8=FIXT.1.1");
        final byte[] applVerId = ascii("9");
        final byte[] sender = ascii("MARKET");
        final byte[] target = ascii("CLIENT-A");

        final int len = framer.frame(
                body, 0, body.length,
                MdArtioFramerConstants.EMPTY, 0, 0, /*spliceOffset=*/ -1,
                sender, 0, sender.length,
                target, 0, target.length,
                beginString, applVerId, 0, applVerId.length,
                /*seqNum=*/ 7, /*sendingTimeEpochMillis=*/ 1_700_000_000_000L);

        final String wire = wire(len);
        assertThat(wire).startsWith("8=FIXT.1.1" + SOH_CH + "9=");
        assertThat(wire).contains(SOH_CH + "35=W" + SOH_CH);
        assertThat(wire).contains(SOH_CH + "49=MARKET" + SOH_CH);
        assertThat(wire).contains(SOH_CH + "56=CLIENT-A" + SOH_CH);
        assertThat(wire).contains(SOH_CH + "1128=9" + SOH_CH);
        // 1128 rides in the header, immediately after 56=<targetCompId>.
        assertThat(wire).contains(SOH_CH + "56=CLIENT-A" + SOH_CH + "1128=9" + SOH_CH);
        assertValidBodyLengthAndChecksum(wire);
    }

    @Test
    void fix44DelegateEmitsNoApplVerIdAndKeepsLegacyShape() {
        final byte[] body = ascii("35=W" + SOH_CH + "55=INST" + SOH_CH + "268=0" + SOH_CH);
        final byte[] sender = ascii("MARKET");
        final byte[] target = ascii("CLIENT-A");

        // The back-compatible overload (no dialect args) must reproduce the
        // FIX 4.4 wire exactly — 8=FIX.4.4, no 1128.
        final int len = framer.frame(
                body, 0, body.length,
                MdArtioFramerConstants.EMPTY, 0, 0, /*spliceOffset=*/ -1,
                sender, 0, sender.length,
                target, 0, target.length,
                /*seqNum=*/ 7, /*sendingTimeEpochMillis=*/ 1_700_000_000_000L);

        final String wire = wire(len);
        assertThat(wire).startsWith("8=FIX.4.4" + SOH_CH + "9=");
        assertThat(wire).doesNotContain("1128=");
        assertValidBodyLengthAndChecksum(wire);
    }

    @Test
    void zeroLengthApplVerIdSuppressesField() {
        final byte[] body = ascii("35=W" + SOH_CH + "268=0" + SOH_CH);
        final byte[] beginString = ascii("8=FIX.4.4");
        final byte[] sender = ascii("MARKET");
        final byte[] target = ascii("CLIENT-A");

        final int len = framer.frame(
                body, 0, body.length,
                MdArtioFramerConstants.EMPTY, 0, 0, /*spliceOffset=*/ -1,
                sender, 0, sender.length,
                target, 0, target.length,
                beginString, MdArtioFramerConstants.EMPTY, 0, 0,
                /*seqNum=*/ 1, /*sendingTimeEpochMillis=*/ 1_700_000_000_000L);

        assertThat(wire(len)).doesNotContain("1128=");
    }

    @Test
    void aFourDigitBodyLengthIsFramedWithAValidHeaderAndChecksum() {
        final MdArtioFixFramer large = new MdArtioFixFramer(4096);
        final byte[] body = ascii("35=W" + SOH_CH + "58=" + "X".repeat(1200) + SOH_CH);
        final byte[] sender = ascii("MARKET");
        final byte[] target = ascii("CLIENT-A");

        final int len = large.frame(
                body, 0, body.length,
                MdArtioFramerConstants.EMPTY, 0, 0, /*spliceOffset=*/ -1,
                sender, 0, sender.length,
                target, 0, target.length,
                /*seqNum=*/ 12_345, /*sendingTimeEpochMillis=*/ 1_700_000_000_000L);

        final byte[] out = new byte[len];
        large.buffer().getBytes(large.frameOffset(), out);
        final String wire = new String(out, StandardCharsets.US_ASCII);
        final int bodyLength = Integer.parseInt(wire.substring(wire.indexOf("9=") + 2,
                wire.indexOf(SOH_CH, wire.indexOf("9="))));
        assertThat(bodyLength).isBetween(1000, 9999);
        assertThat(wire).contains(SOH_CH + "34=12345" + SOH_CH);
        assertValidBodyLengthAndChecksum(wire);
    }

    @Test
    void aBeginStringTooLongForTheHeaderReserveIsRefused() {
        final byte[] body = ascii("35=W" + SOH_CH + "268=0" + SOH_CH);
        final byte[] beginString = ascii("8=FIXT.1.1.WITH.A.LONG.SUFFIX");
        final byte[] sender = ascii("MARKET");
        final byte[] target = ascii("CLIENT-A");

        assertThatThrownBy(() -> framer.frame(
                body, 0, body.length,
                MdArtioFramerConstants.EMPTY, 0, 0, /*spliceOffset=*/ -1,
                sender, 0, sender.length,
                target, 0, target.length,
                beginString, MdArtioFramerConstants.EMPTY, 0, 0,
                /*seqNum=*/ 1, /*sendingTimeEpochMillis=*/ 1_700_000_000_000L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HEADER_RESERVE too small");
    }

    @Test
    void aBodyThatLeavesNoRoomForTheTrailerIsRefused() {
        final byte[] sender = ascii("M");
        final byte[] target = ascii("C");
        final byte[] probeBody = ascii("35=W" + SOH_CH);
        // Measure the frame of a minimal body, then size the buffer so the body fits and the
        // 7-byte `10=nnn<SOH>` trailer does not.
        final MdArtioFixFramer probe = new MdArtioFixFramer(1024);
        final int probeLen = probe.frame(probeBody, 0, probeBody.length,
                MdArtioFramerConstants.EMPTY, 0, 0, -1,
                sender, 0, sender.length, target, 0, target.length, 1, 1_700_000_000_000L);
        final int probeEnd = probe.frameOffset() + probeLen;
        final MdArtioFixFramer tight = new MdArtioFixFramer(probeEnd - 1);

        assertThatThrownBy(() -> tight.frame(probeBody, 0, probeBody.length,
                MdArtioFramerConstants.EMPTY, 0, 0, -1,
                sender, 0, sender.length, target, 0, target.length, 1, 1_700_000_000_000L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("frame buffer overflow");
    }

    private String wire(final int len) {
        final byte[] out = new byte[len];
        framer.buffer().getBytes(framer.frameOffset(), out);
        return new String(out, StandardCharsets.US_ASCII);
    }

    /// Recomputes `BodyLength (9)` (bytes from the field after `9=<len><SOH>`
    /// up to and including the `SOH` before `10=`) and `CheckSum (10)` (sum of
    /// every byte up to the `10=` field, mod 256) and asserts both match the
    /// framed values — i.e. the dialect header did not corrupt the framing.
    private static void assertValidBodyLengthAndChecksum(final String wire) {
        final byte[] bytes = wire.getBytes(StandardCharsets.US_ASCII);

        // Locate "9=" (BodyLength) — second field.
        final int nineEq = wire.indexOf("9=");
        final int nineValStart = nineEq + 2;
        final int nineValEnd = wire.indexOf(SOH_CH, nineValStart);
        final int declaredBodyLength = Integer.parseInt(wire.substring(nineValStart, nineValEnd));

        // Body starts right after the SOH that terminates 9=, ends right before "10=".
        final int bodyStart = nineValEnd + 1;
        final int checksumTag = wire.indexOf(SOH_CH + "10=") + 1;
        final int actualBodyLength = checksumTag - bodyStart;
        assertThat(actualBodyLength).as("BodyLength (9) matches actual body bytes")
                .isEqualTo(declaredBodyLength);

        int sum = 0;
        for (int i = 0; i < checksumTag; i++) {
            sum += bytes[i] & 0xFF;
        }
        final int declaredChecksum = Integer.parseInt(
                wire.substring(checksumTag + 3, checksumTag + 6));
        assertThat(sum & 0xFF).as("CheckSum (10) matches recomputed sum")
                .isEqualTo(declaredChecksum);
    }

    private static byte[] ascii(final String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
