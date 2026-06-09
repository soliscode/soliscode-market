package com.soliscode.market.admin.config;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.soliscode.market.api.TradingMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [JsonValueCoercer] — a pure function table-tested across every
/// supported target type and every failure branch. Feature 031 Phase 2 / T-0164.
@Tag("unit")
class JsonValueCoercerTest {

    private static TextNode text(final String value) {
        return TextNode.valueOf(value);
    }

    // ------------------------------------------------------------------
    // long / Long
    // ------------------------------------------------------------------

    @Test
    void coerce_long_fromNumericNode() {
        assertThat(JsonValueCoercer.coerce(long.class, LongNode.valueOf(42L)))
                .isEqualTo(42L);
        assertThat(JsonValueCoercer.coerce(Long.class, IntNode.valueOf(7)))
                .isEqualTo(7L);
    }

    @Test
    void coerce_long_fromNumericText() {
        assertThat(JsonValueCoercer.coerce(Long.class, text("123")))
                .isEqualTo(123L);
        assertThat(JsonValueCoercer.coerce(long.class, text("-9")))
                .isEqualTo(-9L);
    }

    @Test
    void coerce_long_fromNonNumericText_throwsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Long.class, text("abc")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected long")
                .hasMessageContaining("abc");
    }

    @Test
    void coerce_long_fromWrongJsonType_throwsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Long.class, BooleanNode.TRUE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected long")
                .hasMessageContaining("BOOLEAN");
    }

    // ------------------------------------------------------------------
    // int / Integer
    // ------------------------------------------------------------------

    @Test
    void coerce_int_fromNumericNode() {
        assertThat(JsonValueCoercer.coerce(int.class, IntNode.valueOf(5)))
                .isEqualTo(5);
        assertThat(JsonValueCoercer.coerce(Integer.class, LongNode.valueOf(11L)))
                .isEqualTo(11);
    }

    @Test
    void coerce_int_fromNumericText() {
        assertThat(JsonValueCoercer.coerce(Integer.class, text("88")))
                .isEqualTo(88);
    }

    @Test
    void coerce_int_fromNonNumericText_throwsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(int.class, text("x12")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected int")
                .hasMessageContaining("x12");
    }

    @Test
    void coerce_int_fromWrongJsonType_throwsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Integer.class, BooleanNode.FALSE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected int")
                .hasMessageContaining("BOOLEAN");
    }

    @Test
    void coerce_int_fromOutOfRangeLong_fallsToTextBranch_throwsIae() {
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
    void coerce_boolean_fromBooleanNode() {
        assertThat(JsonValueCoercer.coerce(boolean.class, BooleanNode.TRUE))
                .isEqualTo(true);
        assertThat(JsonValueCoercer.coerce(Boolean.class, BooleanNode.FALSE))
                .isEqualTo(false);
    }

    @Test
    void coerce_boolean_fromTruthyText() {
        assertThat(JsonValueCoercer.coerce(Boolean.class, text("true"))).isEqualTo(true);
        assertThat(JsonValueCoercer.coerce(Boolean.class, text("TRUE"))).isEqualTo(true);
        assertThat(JsonValueCoercer.coerce(Boolean.class, text("1"))).isEqualTo(true);
    }

    @Test
    void coerce_boolean_fromFalsyText() {
        assertThat(JsonValueCoercer.coerce(boolean.class, text("false"))).isEqualTo(false);
        assertThat(JsonValueCoercer.coerce(boolean.class, text("False"))).isEqualTo(false);
        assertThat(JsonValueCoercer.coerce(boolean.class, text("0"))).isEqualTo(false);
    }

    @Test
    void coerce_boolean_fromBadText_throwsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Boolean.class, text("yes")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected boolean")
                .hasMessageContaining("yes");
    }

    @Test
    void coerce_boolean_fromWrongJsonType_throwsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Boolean.class, IntNode.valueOf(3)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected boolean")
                .hasMessageContaining("NUMBER");
    }

    // ------------------------------------------------------------------
    // String
    // ------------------------------------------------------------------

    @Test
    void coerce_string_fromTextNode() {
        assertThat(JsonValueCoercer.coerce(String.class, text("hello")))
                .isEqualTo("hello");
    }

    @Test
    void coerce_string_fromNonTextNode_throwsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(String.class, IntNode.valueOf(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected string")
                .hasMessageContaining("NUMBER");
    }

    // ------------------------------------------------------------------
    // enum
    // ------------------------------------------------------------------

    @Test
    void coerce_enum_validConstant() {
        assertThat(JsonValueCoercer.coerce(TradingMode.class, text("RFQ")))
                .isEqualTo(TradingMode.RFQ);
        assertThat(JsonValueCoercer.coerce(TradingMode.class, text("BOTH")))
                .isEqualTo(TradingMode.BOTH);
    }

    @Test
    void coerce_enum_unknownConstant_throwsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(TradingMode.class, text("NOPE")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown enum constant")
                .hasMessageContaining("NOPE")
                .hasMessageContaining("TradingMode");
    }

    @Test
    void coerce_enum_nonTextNode_throwsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(TradingMode.class, IntNode.valueOf(0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected enum-string")
                .hasMessageContaining("NUMBER");
    }

    // ------------------------------------------------------------------
    // null / NullNode
    // ------------------------------------------------------------------

    @Test
    void coerce_nullNode_throwsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerce(Long.class, NullNode.getInstance()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be null")
                .hasMessageContaining("Long");
    }

    @Test
    @SuppressWarnings("NullAway")
    void coerce_javaNull_throwsIae() {
        final JsonNode nullNode = null;
        assertThatThrownBy(() -> JsonValueCoercer.coerce(String.class, nullNode))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be null");
    }

    // ------------------------------------------------------------------
    // unsupported target type
    // ------------------------------------------------------------------

    @Test
    void coerce_unsupportedType_throwsIae() {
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
    void coerceFromString_long_roundTrip() {
        assertThat(JsonValueCoercer.coerceFromString(Long.class, "456"))
                .isEqualTo(456L);
    }

    @Test
    void coerceFromString_int_roundTrip() {
        assertThat(JsonValueCoercer.coerceFromString(int.class, "13"))
                .isEqualTo(13);
    }

    @Test
    void coerceFromString_boolean_roundTrip() {
        assertThat(JsonValueCoercer.coerceFromString(Boolean.class, "true"))
                .isEqualTo(true);
        assertThat(JsonValueCoercer.coerceFromString(boolean.class, "0"))
                .isEqualTo(false);
    }

    @Test
    void coerceFromString_string_roundTrip() {
        assertThat(JsonValueCoercer.coerceFromString(String.class, "raw"))
                .isEqualTo("raw");
    }

    @Test
    void coerceFromString_enum_roundTrip() {
        assertThat(JsonValueCoercer.coerceFromString(TradingMode.class, "ORDER"))
                .isEqualTo(TradingMode.ORDER);
    }

    @Test
    void coerceFromString_badNumber_throwsIae() {
        assertThatThrownBy(() -> JsonValueCoercer.coerceFromString(Long.class, "nope"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected long");
    }

    @Test
    void coerceFromString_usesJsonNodeFactoryTextNode() {
        // Sanity: a TextNode built by the factory behaves identically to coerceFromString.
        final JsonNode node = JsonNodeFactory.instance.textNode("99");
        assertThat(JsonValueCoercer.coerce(Long.class, node)).isEqualTo(99L);
    }
}
