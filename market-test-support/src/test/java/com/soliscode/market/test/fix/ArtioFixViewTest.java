/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Verifies [ArtioFixView] resolves FIX 4.4 tags via OtfParser-backed
/// lookups. Fixture messages are hand-constructed FIX byte strings so
/// the test has no dependency on QFJ encoders (the layer being
/// retired) or Artio generated encoders (downstream module).
@Tag("unit")
class ArtioFixViewTest {

    private static byte[] fix(final String body) {
        return body.replace('|', (char) 0x01).getBytes(StandardCharsets.US_ASCII);
    }

    @Test
    @DisplayName("msg type resolves as string")
    void msgTypeResolvesAsString() {
        FixView view = new ArtioFixView(fix("8=FIX.4.4|9=12|35=8|150=0|10=000|"));
        assertThat(view.msgType()).isEqualTo("8");
    }

    @Test
    @DisplayName("get string returns tag value")
    void getStringReturnsTagValue() {
        FixView view = new ArtioFixView(fix("8=FIX.4.4|9=20|35=8|11=ORD-001|55=AAPL|10=000|"));
        assertThat(view.getString(FixTags.CL_ORD_ID)).isEqualTo("ORD-001");
        assertThat(view.getString(FixTags.SYMBOL)).isEqualTo("AAPL");
    }

    @Test
    @DisplayName("get string throws when tag absent")
    void getStringThrowsWhenTagAbsent() {
        FixView view = new ArtioFixView(fix("8=FIX.4.4|9=12|35=8|150=0|10=000|"));
        assertThatThrownBy(() -> view.getString(FixTags.LEAVES_QTY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("tag 151");
    }

    @Test
    @DisplayName("get int parses numeric value")
    void getIntParsesNumericValue() {
        FixView view = new ArtioFixView(fix("8=FIX.4.4|9=20|35=8|151=42|14=100|10=000|"));
        assertThat(view.getInt(FixTags.LEAVES_QTY)).isEqualTo(42);
        assertThat(view.getInt(FixTags.CUM_QTY)).isEqualTo(100);
    }

    @Test
    @DisplayName("get long parses long value")
    void getLongParsesLongValue() {
        FixView view = new ArtioFixView(fix("8=FIX.4.4|9=24|35=8|37=281474976710657|10=000|"));
        assertThat(view.getLong(FixTags.ORDER_ID)).isEqualTo(281474976710657L);
    }

    @Test
    @DisplayName("get char returns first byte")
    void getCharReturnsFirstByte() {
        FixView view = new ArtioFixView(fix("8=FIX.4.4|9=14|35=8|150=F|39=2|10=000|"));
        assertThat(view.getChar(FixTags.EXEC_TYPE)).isEqualTo('F');
        assertThat(view.getChar(FixTags.ORD_STATUS)).isEqualTo('2');
    }

    @Test
    @DisplayName("get double parses decimal")
    void getDoubleParsesDecimal() {
        FixView view = new ArtioFixView(fix("8=FIX.4.4|9=20|35=8|31=12.345|32=100|10=000|"));
        assertThat(view.getDouble(FixTags.LAST_PX)).isEqualTo(12.345);
        assertThat(view.getDouble(FixTags.LAST_QTY)).isEqualTo(100.0);
    }

    @Test
    @DisplayName("is set field distinguishes present and absent tags")
    void isSetFieldDistinguishesPresentAndAbsentTags() {
        FixView view = new ArtioFixView(fix("8=FIX.4.4|9=20|35=8|11=ORD-001|55=AAPL|10=000|"));
        assertThat(view.isSetField(FixTags.CL_ORD_ID)).isTrue();
        assertThat(view.isSetField(FixTags.SYMBOL)).isTrue();
        assertThat(view.isSetField(FixTags.LEAVES_QTY)).isFalse();
        assertThat(view.isSetField(FixTags.ORDER_ID)).isFalse();
    }

    @Test
    @DisplayName("captures bytes defensively isolated from caller mutation")
    void capturesBytesDefensivelyIsolatedFromCallerMutation() {
        byte[] src = fix("8=FIX.4.4|9=12|35=8|150=0|10=000|");
        FixView view = new ArtioFixView(src);
        // Mutate the source array after construction — view must hold its own copy.
        for (int i = 0; i < src.length; i++) {
            src[i] = '!';
        }
        assertThat(view.msgType()).isEqualTo("8");
        assertThat(view.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
    }

    @Test
    @DisplayName("offset ctor respects slice bounds")
    void offsetCtorRespectsSliceBounds() {
        byte[] padded = new byte[64];
        byte[] msg = fix("8=FIX.4.4|9=12|35=A|108=30|10=000|");
        // Place the message in the middle of a larger buffer to verify offset/length handling.
        System.arraycopy(msg, 0, padded, 8, msg.length);
        FixView view = new ArtioFixView(padded, 8, msg.length);
        assertThat(view.msgType()).isEqualTo("A");
        assertThat(view.getInt(108)).isEqualTo(30); // FIX HeartBtInt
    }

    @Test
    @DisplayName("multi char msg type preserved")
    void multiCharMsgTypePreserved() {
        FixView view = new ArtioFixView(fix("8=FIX.4.4|9=14|35=AB|11=ORD-001|10=000|"));
        assertThat(view.msgType()).isEqualTo("AB");
    }

    @Test
    @DisplayName("bytes returns captured snapshot")
    void bytesReturnsCapturedSnapshot() {
        byte[] src = fix("8=FIX.4.4|9=12|35=8|150=0|10=000|");
        ArtioFixView view = new ArtioFixView(src);
        assertThat(view.bytes()).isEqualTo(src);
    }
}
