/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.config;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.StringNode;

/// Coerces a Jackson `JsonNode` into the runtime value type declared by
/// a `ConfigKey<?>`. Feature 031 Phase 2.
///
/// Supported target types:
/// - `Long` / `long` — from `LongNode`, `IntNode`, or a numeric text node
/// - `Integer` / `int` — from `IntNode` or a numeric text node
/// - `Boolean` / `boolean` — from `BooleanNode` or a text node `"true"`/`"false"`
/// - `String` — from any text node
/// - `Enum<E>` — from a text node matching an enum constant's `name()`
///
/// Every conversion that fails — missing node, wrong JSON shape, out of
/// range, unknown enum constant — throws `IllegalArgumentException`.
public final class JsonValueCoercer {

    private JsonValueCoercer() {}

    /// Parses a JSON node into a value of the given type.
    ///
    /// @param type the target runtime type
    /// @param node the JSON node (non-null)
    /// @return the coerced value
    @SuppressWarnings({"unchecked", "rawtypes"})
    static Object coerce(final Class<?> type, final JsonNode node) {
        if (node == null || node.isNull()) {
            throw new IllegalArgumentException(
                    "value must not be null for type " + type.getSimpleName());
        }
        if (type == Long.class || type == long.class) {
            return toLong(node);
        }
        if (type == Integer.class || type == int.class) {
            return toInt(node);
        }
        if (type == Boolean.class || type == boolean.class) {
            return toBoolean(node);
        }
        if (type == String.class) {
            if (node.isString()) {
                return node.asString();
            }
            throw new IllegalArgumentException(
                    "expected string, got JSON node of type " + node.getNodeType());
        }
        if (Enum.class.isAssignableFrom(type)) {
            return toEnum((Class<Enum>) type.asSubclass(Enum.class), node);
        }
        throw new IllegalArgumentException(
                "unsupported ConfigKey type: " + type.getName());
    }

    private static long toLong(final JsonNode node) {
        if (node.canConvertToLong()) {
            return node.asLong();
        }
        if (node.isString()) {
            try {
                return Long.parseLong(node.asString());
            } catch (final NumberFormatException e) {
                throw new IllegalArgumentException(
                        "expected long, got text '" + node.asString() + "'");
            }
        }
        throw new IllegalArgumentException(
                "expected long, got JSON node of type " + node.getNodeType());
    }

    private static int toInt(final JsonNode node) {
        if (node.canConvertToInt()) {
            return node.asInt();
        }
        if (node.isString()) {
            try {
                return Integer.parseInt(node.asString());
            } catch (final NumberFormatException e) {
                throw new IllegalArgumentException(
                        "expected int, got text '" + node.asString() + "'");
            }
        }
        throw new IllegalArgumentException(
                "expected int, got JSON node of type " + node.getNodeType());
    }

    private static boolean toBoolean(final JsonNode node) {
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (!node.isString()) {
            throw new IllegalArgumentException(
                    "expected boolean, got JSON node of type " + node.getNodeType());
        }
        String text = node.asString();
        if ("true".equalsIgnoreCase(text) || "1".equals(text)) {
            return true;
        }
        if ("false".equalsIgnoreCase(text) || "0".equals(text)) {
            return false;
        }
        throw new IllegalArgumentException(
                "expected boolean, got text '" + text + "'");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object toEnum(final Class<Enum> type, final JsonNode node) {
        if (!node.isString()) {
            throw new IllegalArgumentException(
                    "expected enum-string, got JSON node of type "
                            + node.getNodeType());
        }
        try {
            return Enum.valueOf(type, node.asString());
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "unknown enum constant '" + node.asString()
                            + "' for type " + type.getSimpleName());
        }
    }

    /// Parses a plain string (from FIX or other non-JSON sources) into a value
    /// of the given type. Delegates to `coerce` via a synthetic text `JsonNode`.
    ///
    /// @param type  the target runtime type
    /// @param value the string to parse (non-null)
    /// @return the coerced value
    public static Object coerceFromString(final Class<?> type, final String value) {
        StringNode node = StringNode.valueOf(value);
        return coerce(type, node);
    }
}
