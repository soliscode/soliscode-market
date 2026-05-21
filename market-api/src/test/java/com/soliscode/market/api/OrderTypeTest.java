package com.soliscode.market.api;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class OrderTypeTest {

    @Test
    void should_haveCorrectWireValue_forLimit() {
        assertThat(OrderType.LIMIT.wireValue()).isEqualTo(0);
    }

    @Test
    void should_haveCorrectWireValue_forMarket() {
        assertThat(OrderType.MARKET.wireValue()).isEqualTo(1);
    }

    @Test
    void should_haveCorrectWireValue_forIoc() {
        assertThat(OrderType.IOC.wireValue()).isEqualTo(2);
    }

    @Test
    void should_haveCorrectWireValue_forFok() {
        assertThat(OrderType.FOK.wireValue()).isEqualTo(3);
    }

    @Test
    void should_haveCorrectWireValue_forStop() {
        assertThat(OrderType.STOP.wireValue()).isEqualTo(4);
    }

    @Test
    void should_haveCorrectWireValue_forStopLimit() {
        assertThat(OrderType.STOP_LIMIT.wireValue()).isEqualTo(5);
    }

    @Test
    void should_haveCorrectWireValue_forMoo() {
        assertThat(OrderType.MOO.wireValue()).isEqualTo(6);
    }

    @Test
    void should_haveCorrectWireValue_forLoo() {
        assertThat(OrderType.LOO.wireValue()).isEqualTo(7);
    }

    @Test
    void should_haveCorrectWireValue_forMoc() {
        assertThat(OrderType.MOC.wireValue()).isEqualTo(8);
    }

    @Test
    void should_haveCorrectWireValue_forLoc() {
        assertThat(OrderType.LOC.wireValue()).isEqualTo(9);
    }

    @Test
    void should_haveNoDuplicateWireValues() {
        Set<Integer> wireValues = Arrays.stream(OrderType.values())
                .map(OrderType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(OrderType.values().length);
    }

    @ParameterizedTest
    @MethodSource("requiresParticipantPriceCases")
    void should_returnExpected_forRequiresParticipantPrice(final OrderType type, final boolean expected) {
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
    void should_coverEveryEnumValue_inRequiresParticipantPriceCases() {
        // Guards against silent gaps when new OrderType values are added.
        Set<OrderType> covered = requiresParticipantPriceCases()
                .map(args -> (OrderType) args.get()[0])
                .collect(Collectors.toSet());
        assertThat(covered).containsExactlyInAnyOrder(OrderType.values());
    }
}
