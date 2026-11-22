/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0169 — unit tests for [MdIncrementalReplayRing]: append/read round-trip,
/// drop-oldest wrap (aged-out), write-head tracking, and defensive input handling.
final class MdIncrementalReplayRingTest {

    private static byte[] body(final String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    @Test
    void appendThenReadRoundTripsBodyMetadata() {
        final MdIncrementalReplayRing ring = new MdIncrementalReplayRing(16, 256);
        final byte[] src = body("35=X|83=5|");
        ring.append(5L, /*pluginIndex=*/ 2, src, 0, src.length, /*spliceOffset=*/ 4);

        final int idx = ring.indexFor(5L);
        assertThat(idx).isGreaterThanOrEqualTo(0);
        assertThat(ring.lengthAt(idx)).isEqualTo(src.length);
        assertThat(ring.spliceAt(idx)).isEqualTo(4);
        assertThat(ring.pluginAt(idx)).isEqualTo(2);
        assertThat(new String(ring.bodyAt(idx), 0, ring.lengthAt(idx), StandardCharsets.US_ASCII))
                .isEqualTo("35=X|83=5|");
        assertThat(ring.writeHead()).isEqualTo(5L);
        assertThat(ring.slotCount()).isEqualTo(16);
    }

    @Test
    void unknownSeqReturnsNotHeld() {
        final MdIncrementalReplayRing ring = new MdIncrementalReplayRing(16, 64);
        ring.append(5L, 0, body("a"), 0, 1, -1);
        assertThat(ring.indexFor(6L)).isEqualTo(-1); // never appended
        assertThat(ring.indexFor(0L)).isEqualTo(-1); // non-positive
        assertThat(ring.indexFor(-1L)).isEqualTo(-1);
    }

    @Test
    void wrapAgesOutOldestSequence() {
        final MdIncrementalReplayRing ring = new MdIncrementalReplayRing(4, 64);
        for (long s = 1L; s <= 6L; s++) {
            ring.append(s, 0, body("s" + s), 0, ("s" + s).length(), -1);
        }
        // slotCount=4: seq 1 (slot 1) was overwritten by seq 5 (slot 1) → aged out.
        assertThat(ring.indexFor(1L)).isEqualTo(-1);
        assertThat(ring.indexFor(2L)).isEqualTo(-1); // overwritten by seq 6
        // The most recent slotCount sequences remain.
        assertThat(ring.indexFor(3L)).isGreaterThanOrEqualTo(0);
        assertThat(ring.indexFor(4L)).isGreaterThanOrEqualTo(0);
        assertThat(ring.indexFor(5L)).isGreaterThanOrEqualTo(0);
        assertThat(ring.indexFor(6L)).isGreaterThanOrEqualTo(0);
        assertThat(ring.writeHead()).isEqualTo(6L);
    }

    @Test
    void oversizeOrNonPositiveAppendIsIgnored() {
        final MdIncrementalReplayRing ring = new MdIncrementalReplayRing(8, 8);
        ring.append(3L, 0, body("way-too-long-body"), 0, 17, -1); // exceeds capacity
        ring.append(0L, 0, body("x"), 0, 1, -1);                   // non-positive seq
        ring.append(4L, 0, body("x"), 0, 0, -1);                   // zero length
        assertThat(ring.indexFor(3L)).isEqualTo(-1);
        assertThat(ring.indexFor(4L)).isEqualTo(-1);
        assertThat(ring.writeHead()).isZero();
    }

    @Test
    void rejectsNonPositiveCapacities() {
        assertThatThrownBy(() -> new MdIncrementalReplayRing(0, 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MdIncrementalReplayRing(8, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
