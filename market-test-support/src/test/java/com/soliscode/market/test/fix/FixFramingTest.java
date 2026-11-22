/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class FixFramingTest {

    private static final byte[] HEARTBEAT = FakeFixVenue.frame("35=0|34=1|");
    private static final byte[] LOGON = FakeFixVenue.frame("35=A|34=2|108=30|");

    @Test
    void theEndOfAMessageIsAfterTheSohThatEndsItsCheckSum() {
        assertThat(FixFraming.messageEnd(HEARTBEAT, 0, HEARTBEAT.length)).isEqualTo(HEARTBEAT.length);
    }

    @Test
    void aMessageWithoutAllOfItsCheckSumHasNoEndYet() {
        assertThat(FixFraming.messageEnd(HEARTBEAT, 0, HEARTBEAT.length - 1)).isEqualTo(-1);
        byte[] noCheckSum = ascii("8=FIX.4.4\u00019=5\u000135=0\u0001");
        assertThat(FixFraming.messageEnd(noCheckSum, 0, noCheckSum.length)).isEqualTo(-1);
    }

    @Test
    void readGivesEachMessageOfTheStreamInOrderAcrossReads() throws IOException {
        byte[] both = concat(HEARTBEAT, LOGON);
        List<String> types = new ArrayList<>();
        // One byte at a time: every message is split across reads.
        InputStream trickle = new ByteArrayInputStream(both) {
            @Override
            public synchronized int read(final byte[] b, final int off, final int len) {
                return super.read(b, off, Math.min(len, 1));
            }
        };

        FixFraming.read(trickle, 1024, () -> true,
                (bytes, offset, length) -> types.add(new ArtioFixView(bytes, offset, length).msgType()));

        assertThat(types).containsExactly("0", "A");
    }

    @Test
    void readStopsWhenToldTo() throws IOException {
        List<String> types = new ArrayList<>();
        FixFraming.read(new ByteArrayInputStream(HEARTBEAT), 1024, () -> false,
                (bytes, offset, length) -> types.add("read"));
        assertThat(types).isEmpty();
    }

    @Test
    void deliverKeepsAPartMessageAtTheStartOfTheBuffer() {
        byte[] buffer = new byte[256];
        byte[] partOfLogon = java.util.Arrays.copyOf(LOGON, 7);
        byte[] stream = concat(HEARTBEAT, partOfLogon);
        System.arraycopy(stream, 0, buffer, 0, stream.length);
        List<Integer> lengths = new ArrayList<>();

        int left = FixFraming.deliver(buffer, stream.length, (bytes, offset, length) -> lengths.add(length));

        assertThat(lengths).containsExactly(HEARTBEAT.length);
        assertThat(left).isEqualTo(7);
        assertThat(java.util.Arrays.copyOf(buffer, 7)).isEqualTo(partOfLogon);
    }

    @Test
    void aBufferFilledWithoutTheEndOfAMessageIsDropped() {
        byte[] buffer = ascii("8=FIX.4.4\u00019=999\u000135=W\u0001");
        List<Integer> lengths = new ArrayList<>();

        int left = FixFraming.deliver(buffer, buffer.length, (bytes, offset, length) -> lengths.add(length));

        assertThat(left).isZero();
        assertThat(lengths).isEmpty();
    }

    private static byte[] ascii(final String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] concat(final byte[] a, final byte[] b) {
        byte[] both = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, both, a.length, b.length);
        return both;
    }
}
