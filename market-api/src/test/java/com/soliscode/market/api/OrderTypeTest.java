/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class OrderTypeTest {

    @Test
    @DisplayName("should have correct wire value for limit")
    void shouldHaveCorrectWireValueForLimit() {
        assertThat(OrderType.LIMIT.wireValue()).isEqualTo(0);
    }

    @Test
    @DisplayName("should have correct wire value for market")
    void shouldHaveCorrectWireValueForMarket() {
        assertThat(OrderType.MARKET.wireValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("should have correct wire value for ioc")
    void shouldHaveCorrectWireValueForIoc() {
        assertThat(OrderType.IOC.wireValue()).isEqualTo(2);
    }

    @Test
    @DisplayName("should have correct wire value for fok")
    void shouldHaveCorrectWireValueForFok() {
        assertThat(OrderType.FOK.wireValue()).isEqualTo(3);
    }

    @Test
    @DisplayName("should have correct wire value for stop")
    void shouldHaveCorrectWireValueForStop() {
        assertThat(OrderType.STOP.wireValue()).isEqualTo(4);
    }

    @Test
    @DisplayName("should have correct wire value for stop limit")
    void shouldHaveCorrectWireValueForStopLimit() {
        assertThat(OrderType.STOP_LIMIT.wireValue()).isEqualTo(5);
    }

    @Test
    @DisplayName("should have correct wire value for moo")
    void shouldHaveCorrectWireValueForMoo() {
        assertThat(OrderType.MOO.wireValue()).isEqualTo(6);
    }

    @Test
    @DisplayName("should have correct wire value for loo")
    void shouldHaveCorrectWireValueForLoo() {
        assertThat(OrderType.LOO.wireValue()).isEqualTo(7);
    }

    @Test
    @DisplayName("should have correct wire value for moc")
    void shouldHaveCorrectWireValueForMoc() {
        assertThat(OrderType.MOC.wireValue()).isEqualTo(8);
    }

    @Test
    @DisplayName("should have correct wire value for loc")
    void shouldHaveCorrectWireValueForLoc() {
        assertThat(OrderType.LOC.wireValue()).isEqualTo(9);
    }

    @Test
    @DisplayName("should have no duplicate wire values")
    void shouldHaveNoDuplicateWireValues() {
        Set<Integer> wireValues = Arrays.stream(OrderType.values())
                .map(OrderType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(OrderType.values().length);
    }

    @ParameterizedTest
    @MethodSource("requiresParticipantPriceCases")
    @DisplayName("should return expected for requires participant price")
    void shouldReturnExpectedForRequiresParticipantPrice(final OrderType type, final boolean expected) {
        assertThat(type.requiresParticipantPrice()).isEqualTo(expected);
    }

    static Stream<Arguments> requiresParticipantPriceCases() {
        return Stream.of(
                Arguments.of(OrderType.LIMIT,       true),
                Arguments.of(OrderType.MARKET,      false),
                Arguments.of(OrderType.IOC,         true),
                Arguments.of(OrderType.FOK,         true),
                Arguments.of(OrderType.STOP,        false),
                Arguments.of(OrderType.STOP_LIMIT,  true),
                Arguments.of(OrderType.MOO,         false),
                Arguments.of(OrderType.LOO,         true),
                Arguments.of(OrderType.MOC,         false),
                Arguments.of(OrderType.LOC,         true)
        );
    }

    @Test
    @DisplayName("should cover every enum value in requires participant price cases")
    void shouldCoverEveryEnumValueInRequiresParticipantPriceCases() {
        // Guards against silent gaps when new OrderType values are added.
        Set<OrderType> covered = requiresParticipantPriceCases()
                .map(args -> (OrderType) args.get()[0])
                .collect(Collectors.toSet());
        assertThat(covered).containsExactlyInAnyOrder(OrderType.values());
    }
}
