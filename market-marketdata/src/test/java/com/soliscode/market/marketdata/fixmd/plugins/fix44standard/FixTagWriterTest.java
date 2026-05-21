package com.soliscode.market.marketdata.fixmd.plugins.fix44standard;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

final class FixTagWriterTest {

    private static final byte SOH = 0x01;

    @Test
    void writeIntFieldEmitsTagValueSoh() {
        final byte[] buf = new byte[16];
        final int end = FixTagWriter.writeIntField(buf, 0, 35, 123);
        assertThat(payload(buf, end)).isEqualTo("35=123");
        assertThat(buf[end - 1]).isEqualTo(SOH);
    }

    @Test
    void writeUintZero() {
        final byte[] buf = new byte[4];
        final int end = FixTagWriter.writeUint(buf, 0, 0);
        assertThat(end).isEqualTo(1);
        assertThat(buf[0]).isEqualTo((byte) '0');
    }

    @Test
    void writeLongFieldHandlesNegative() {
        final byte[] buf = new byte[16];
        final int end = FixTagWriter.writeLongField(buf, 0, 38, -42L);
        assertThat(payload(buf, end)).isEqualTo("38=-42");
        assertThat(buf[end - 1]).isEqualTo(SOH);
    }

    @Test
    void writePriceTrimsTrailingZeros() {
        final byte[] buf = new byte[16];
        final int end = FixTagWriter.writePriceField(buf, 0, 270, 1_005_000L);
        assertThat(payload(buf, end)).isEqualTo("270=100.5");
    }

    @Test
    void writePriceWholeNumberHasNoDecimal() {
        final byte[] buf = new byte[16];
        final int end = FixTagWriter.writePriceField(buf, 0, 270, 1_000_000L);
        assertThat(payload(buf, end)).isEqualTo("270=100");
    }

    @Test
    void writePriceFractional() {
        final byte[] buf = new byte[16];
        final int end = FixTagWriter.writePriceField(buf, 0, 270, 12_345L);
        assertThat(payload(buf, end)).isEqualTo("270=1.2345");
    }

    @Test
    void writeStringFieldEmitsAsciiBytes() {
        final byte[] buf = new byte[16];
        final int end = FixTagWriter.writeStringField(buf, 0, 49, "ABC");
        assertThat(payload(buf, end)).isEqualTo("49=ABC");
    }

    @Test
    void writeCharFieldEmitsSingleChar() {
        final byte[] buf = new byte[8];
        final int end = FixTagWriter.writeCharField(buf, 0, 269, '0');
        assertThat(payload(buf, end)).isEqualTo("269=0");
    }

    /// Returns the `tag=value` payload at `buf[0..end-1)`, stripping the
    /// trailing SOH the writer appends.
    private static String payload(final byte[] buf, final int end) {
        return new String(buf, 0, end - 1, StandardCharsets.US_ASCII);
    }
}
