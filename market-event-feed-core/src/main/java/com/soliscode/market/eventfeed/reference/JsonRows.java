/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.reference;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.soliscode.market.eventfeed.FeedRow;

import tools.jackson.databind.JsonNode;

/// Flattens a venue entity's JSON into [FeedRow] fields (ADR-037 §3 record rules, T-0189).
///
/// The admin broadcast's `ENTITY_JSON` frames and the typed admin REST GETs are both written by the
/// venue's own JSON mapper, so flattening either one yields identical rows — which is what lets the
/// cold-start REST snapshot and the live broadcast feed the same table.
///
/// Rules:
/// - a string, boolean or number becomes a column of the same type (integral → `int64`, otherwise
///   `float64`);
/// - a nested object's fields become columns prefixed with the parent name in camelCase
///   (`configOverrides.riskLimits.maxOrderNotional` → `configOverridesRiskLimitsMaxOrderNotional`);
/// - an array of scalars becomes one string column, its elements' text **sorted** and
///   comma-joined, so a set serialised in a different iteration order still yields the same row;
///   an array containing objects or arrays becomes its JSON text;
/// - `null` omits the column.
public final class JsonRows {

    private JsonRows() {
    }

    /// Adds every field of `entity` to `row`.
    ///
    /// @param entity a JSON object
    /// @param row the row builder to add to
    /// @return `row`
    /// @throws IllegalArgumentException if `entity` is not a JSON object
    public static FeedRow.Builder addFields(final JsonNode entity, final FeedRow.Builder row) {
        if (!entity.isObject()) {
            throw new IllegalArgumentException("expected a JSON object, got " + entity.getNodeType());
        }
        addObject("", entity, row);
        return row;
    }

    private static void addObject(final String prefix, final JsonNode object, final FeedRow.Builder row) {
        for (final Map.Entry<String, JsonNode> field : object.properties()) {
            String name = prefix.isEmpty() ? field.getKey() : prefix + capitalise(field.getKey());
            addValue(name, field.getValue(), row);
        }
    }

    private static void addValue(final String name, final JsonNode value, final FeedRow.Builder row) {
        if (value.isNull() || value.isMissingNode()) {
            return;
        }
        if (value.isObject()) {
            addObject(name, value, row);
        } else if (value.isArray()) {
            row.string(name, arrayText(value));
        } else if (value.isBoolean()) {
            row.bool(name, value.booleanValue());
        } else if (value.isIntegralNumber() && value.canConvertToLong()) {
            row.int64(name, value.longValue());
        } else if (value.isNumber()) {
            row.float64(name, value.doubleValue());
        } else {
            row.string(name, value.asString());
        }
    }

    private static String arrayText(final JsonNode array) {
        List<String> elements = new ArrayList<>(array.size());
        for (final JsonNode element : array) {
            if (element.isContainer()) {
                return array.toString();
            }
            elements.add(element.asString());
        }
        Collections.sort(elements);
        return String.join(",", elements);
    }

    private static String capitalise(final String name) {
        return name.isEmpty() ? name : Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }
}
