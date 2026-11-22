/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.TradingMode;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.DoubleNode;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.StringNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [JsonValueCoercer] — a pure function table-tested across every
/// supported target type and every failure branch. Feature 031 Phase 2 / T-0164.
@Tag("unit")
class JsonValueCoercerTest {

    private static StringNode text(final String value) {
        return StringNode.valueOf(value);
    }

    // ------------------------------------------------------------------
    // long / Long
    // ------------------------------------------------------------------

    @Test
    @DisplayName("coerce long from numeric node")
    void coerceLongFromNumericNode() {
        assertThat(JsonValueCoercer.coerce(long.class, LongNode.valueOf(42L)))
                .isEqualTo(42L);
        assertThat(JsonValueCoercer.coerce(Long.class, IntNode.valueOf(7)))
                .isEqualTo(7L);
    }

    @Test
    @DisplayName("coerce long from numeric text")
    void coerceLongFromNumericText() {
        assertThat(JsonValueCoercer.coerce(Long.class, text("123")))
                .isEqualTo(123L);
        assertThat(JsonValueCoercer.coerce(long.class, text("-9")))
                .isEqualTo(-9L);
    }

    @Test
    @DisplayName("coerce long from non numeric text throws iae")
    void coerceLongFromNonNumericTextThrowsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Long.class, text("abc")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected long")
                .hasMessageContaining("abc");
    }

    @Test
    @DisplayName("coerce long from wrong json type throws iae")
    void coerceLongFromWrongJsonTypeThrowsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Long.class, BooleanNode.TRUE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected long")
                .hasMessageContaining("BOOLEAN");
    }

    // ------------------------------------------------------------------
    // int / Integer
    // ------------------------------------------------------------------

    @Test
    @DisplayName("coerce int from numeric node")
    void coerceIntFromNumericNode() {
        assertThat(JsonValueCoercer.coerce(int.class, IntNode.valueOf(5)))
                .isEqualTo(5);
        assertThat(JsonValueCoercer.coerce(Integer.class, LongNode.valueOf(11L)))
                .isEqualTo(11);
    }

    @Test
    @DisplayName("coerce int from numeric text")
    void coerceIntFromNumericText() {
        assertThat(JsonValueCoercer.coerce(Integer.class, text("88")))
                .isEqualTo(88);
    }

    @Test
    @DisplayName("coerce int from non numeric text throws iae")
    void coerceIntFromNonNumericTextThrowsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(int.class, text("x12")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected int")
                .hasMessageContaining("x12");
    }

    @Test
    @DisplayName("coerce int from wrong json type throws iae")
    void coerceIntFromWrongJsonTypeThrowsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Integer.class, BooleanNode.FALSE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected int")
                .hasMessageContaining("BOOLEAN");
    }

    @Test
    @DisplayName("coerce int from out of range long falls to text branch throws iae")
    void coerceIntFromOutOfRangeLongFallsToTextBranchThrowsIae() {
        // A long that cannot convert to int and is not textual hits the wrong-type branch.
        assertThatThrownBy(() -> JsonValueCoercer.coerce(int.class,
                LongNode.valueOf(Long.MAX_VALUE)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected int");
    }

    // ------------------------------------------------------------------
    // boolean / Boolean
    // ------------------------------------------------------------------

    @Test
    @DisplayName("coerce boolean from boolean node")
    void coerceBooleanFromBooleanNode() {
        assertThat(JsonValueCoercer.coerce(boolean.class, BooleanNode.TRUE))
                .isEqualTo(true);
        assertThat(JsonValueCoercer.coerce(Boolean.class, BooleanNode.FALSE))
                .isEqualTo(false);
    }

    @Test
    @DisplayName("coerce boolean from truthy text")
    void coerceBooleanFromTruthyText() {
        assertThat(JsonValueCoercer.coerce(Boolean.class, text("true"))).isEqualTo(true);
        assertThat(JsonValueCoercer.coerce(Boolean.class, text("TRUE"))).isEqualTo(true);
        assertThat(JsonValueCoercer.coerce(Boolean.class, text("1"))).isEqualTo(true);
    }

    @Test
    @DisplayName("coerce boolean from falsy text")
    void coerceBooleanFromFalsyText() {
        assertThat(JsonValueCoercer.coerce(boolean.class, text("false"))).isEqualTo(false);
        assertThat(JsonValueCoercer.coerce(boolean.class, text("False"))).isEqualTo(false);
        assertThat(JsonValueCoercer.coerce(boolean.class, text("0"))).isEqualTo(false);
    }

    @Test
    @DisplayName("coerce boolean from bad text throws iae")
    void coerceBooleanFromBadTextThrowsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Boolean.class, text("yes")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected boolean")
                .hasMessageContaining("yes");
    }

    @Test
    @DisplayName("coerce boolean from wrong json type throws iae")
    void coerceBooleanFromWrongJsonTypeThrowsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Boolean.class, IntNode.valueOf(3)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected boolean")
                .hasMessageContaining("NUMBER");
    }

    // ------------------------------------------------------------------
    // String
    // ------------------------------------------------------------------

    @Test
    @DisplayName("coerce string from text node")
    void coerceStringFromTextNode() {
        assertThat(JsonValueCoercer.coerce(String.class, text("hello")))
                .isEqualTo("hello");
    }

    @Test
    @DisplayName("coerce string from non text node throws iae")
    void coerceStringFromNonTextNodeThrowsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(String.class, IntNode.valueOf(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected string")
                .hasMessageContaining("NUMBER");
    }

    // ------------------------------------------------------------------
    // enum
    // ------------------------------------------------------------------

    @Test
    @DisplayName("coerce enum valid constant")
    void coerceEnumValidConstant() {
        assertThat(JsonValueCoercer.coerce(TradingMode.class, text("RFQ")))
                .isEqualTo(TradingMode.RFQ);
        assertThat(JsonValueCoercer.coerce(TradingMode.class, text("BOTH")))
                .isEqualTo(TradingMode.BOTH);
    }

    @Test
    @DisplayName("coerce enum unknown constant throws iae")
    void coerceEnumUnknownConstantThrowsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(TradingMode.class, text("NOPE")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown enum constant")
                .hasMessageContaining("NOPE")
                .hasMessageContaining("TradingMode");
    }

    @Test
    @DisplayName("coerce enum non text node throws iae")
    void coerceEnumNonTextNodeThrowsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(TradingMode.class, IntNode.valueOf(0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected enum-string")
                .hasMessageContaining("NUMBER");
    }

    // ------------------------------------------------------------------
    // null / NullNode
    // ------------------------------------------------------------------

    @Test
    @DisplayName("coerce null node throws iae")
    void coerceNullNodeThrowsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Long.class, NullNode.getInstance()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be null")
                .hasMessageContaining("Long");
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("coerce java null throws iae")
    void coerceJavaNullThrowsIae() {
        final JsonNode nullNode = null;
        assertThatThrownBy(() -> JsonValueCoercer.coerce(String.class, nullNode))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be null");
    }

    // ------------------------------------------------------------------
    // unsupported target type
    // ------------------------------------------------------------------

    @Test
    @DisplayName("coerce unsupported type throws iae")
    void coerceUnsupportedTypeThrowsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Double.class,
                DoubleNode.valueOf(1.5d)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsupported ConfigKey type")
                .hasMessageContaining("Double");
    }

    // ------------------------------------------------------------------
    // coerceFromString — round-trips through a synthetic TextNode
    // ------------------------------------------------------------------

    @Test
    @DisplayName("coerce from string long round trip")
    void coerceFromStringLongRoundTrip() {
        assertThat(JsonValueCoercer.coerceFromString(Long.class, "456"))
                .isEqualTo(456L);
    }

    @Test
    @DisplayName("coerce from string int round trip")
    void coerceFromStringIntRoundTrip() {
        assertThat(JsonValueCoercer.coerceFromString(int.class, "13"))
                .isEqualTo(13);
    }

    @Test
    @DisplayName("coerce from string boolean round trip")
    void coerceFromStringBooleanRoundTrip() {
        assertThat(JsonValueCoercer.coerceFromString(Boolean.class, "true"))
                .isEqualTo(true);
        assertThat(JsonValueCoercer.coerceFromString(boolean.class, "0"))
                .isEqualTo(false);
    }

    @Test
    @DisplayName("coerce from string string round trip")
    void coerceFromStringStringRoundTrip() {
        assertThat(JsonValueCoercer.coerceFromString(String.class, "raw"))
                .isEqualTo("raw");
    }

    @Test
    @DisplayName("coerce from string enum round trip")
    void coerceFromStringEnumRoundTrip() {
        assertThat(JsonValueCoercer.coerceFromString(TradingMode.class, "ORDER"))
                .isEqualTo(TradingMode.ORDER);
    }

    @Test
    @DisplayName("coerce from string bad number throws iae")
    void coerceFromStringBadNumberThrowsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerceFromString(Long.class, "nope"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected long");
    }

    @Test
    @DisplayName("coerce from string uses json node factory text node")
    void coerceFromStringUsesJsonNodeFactoryTextNode() {
        // Sanity: a StringNode built by the factory behaves identically to coerceFromString.
        final JsonNode node = JsonNodeFactory.instance.textNode("99");
        assertThat(JsonValueCoercer.coerce(Long.class, node)).isEqualTo(99L);
    }
}
