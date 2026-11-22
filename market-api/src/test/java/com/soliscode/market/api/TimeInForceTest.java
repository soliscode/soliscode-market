/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class TimeInForceTest {

    @Test
    @DisplayName("should have correct wire value for day")
    void shouldHaveCorrectWireValueForDay() {
        assertThat(TimeInForce.DAY.wireValue()).isEqualTo(0);
    }

    @Test
    @DisplayName("should have correct wire value for gtc")
    void shouldHaveCorrectWireValueForGtc() {
        assertThat(TimeInForce.GTC.wireValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("should have correct wire value for opg")
    void shouldHaveCorrectWireValueForOpg() {
        assertThat(TimeInForce.OPG.wireValue()).isEqualTo(2);
    }

    @Test
    @DisplayName("should have correct wire value for ioc")
    void shouldHaveCorrectWireValueForIoc() {
        assertThat(TimeInForce.IOC.wireValue()).isEqualTo(3);
    }

    @Test
    @DisplayName("should have correct wire value for fok")
    void shouldHaveCorrectWireValueForFok() {
        assertThat(TimeInForce.FOK.wireValue()).isEqualTo(4);
    }

    @Test
    @DisplayName("should have correct wire value for clo")
    void shouldHaveCorrectWireValueForClo() {
        assertThat(TimeInForce.CLO.wireValue()).isEqualTo(5);
    }

    @Test
    @DisplayName("should have correct wire value for gtd")
    void shouldHaveCorrectWireValueForGtd() {
        assertThat(TimeInForce.GTD.wireValue()).isEqualTo(6);
    }

    @Test
    @DisplayName("should have no duplicate wire values")
    void shouldHaveNoDuplicateWireValues() {
        Set<Integer> wireValues = Arrays.stream(TimeInForce.values())
                .map(TimeInForce::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(TimeInForce.values().length);
    }
}
