/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.eventfeed.reference.JsonRows;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JsonRowsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    @DisplayName("flattens scalars nested objects and arrays omitting nulls")
    void flattensScalarsNestedObjectsAndArraysOmittingNulls() {
        JsonNode entity = JSON.readTree("""
                {"id": 7, "symbol": "AAPL", "halted": false, "ratio": 1.5, "groupId": null,
                 "configOverrides": {"priceBandJson": "{}",
                                     "riskLimits": {"maxOrderNotional": 1000, "maxOrderRate": null}},
                 "rfqDealers": ["b", "a", "c"], "allowedInstrumentIds": [3, 1, 2],
                 "legs": [{"x": 1}]}
                """);

        FeedRow row = JsonRows.addFields(entity, FeedRow.builder(1, 5L, 6L)).build();

        assertThat(List.copyOf(row.fields().keySet())).containsExactly("v", "srcSeq", "ts", "id", "symbol", "halted",
                "ratio", "configOverridesPriceBandJson", "configOverridesRiskLimitsMaxOrderNotional", "rfqDealers",
                "allowedInstrumentIds", "legs");
        assertThat(row.fields())
                .containsEntry("id", 7L).containsEntry("symbol", "AAPL").containsEntry("halted", false)
                .containsEntry("ratio", 1.5).containsEntry("configOverridesRiskLimitsMaxOrderNotional", 1000L)
                .containsEntry("rfqDealers", "a,b,c").containsEntry("allowedInstrumentIds", "1,2,3")
                .containsEntry("legs", "[{\"x\":1}]");
    }

    @Test
    @DisplayName("the same set in a different order flattens to the same row")
    void theSameSetInADifferentOrderFlattensToTheSameRow() {
        FeedRow a = JsonRows.addFields(JSON.readTree("{\"s\": [\"x\", \"y\"]}"), FeedRow.builder(1, 0L, 0L)).build();
        FeedRow b = JsonRows.addFields(JSON.readTree("{\"s\": [\"y\", \"x\"]}"), FeedRow.builder(1, 0L, 0L)).build();
        assertThat(a).isEqualTo(b);
    }

    @Test
    @DisplayName("non objects are rejected")
    void nonObjectsAreRejected() {
        assertThatThrownBy(() -> JsonRows.addFields(JSON.readTree("[1, 2]"), FeedRow.builder(1, 0L, 0L)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
