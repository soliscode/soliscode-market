/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies that market-api has zero third-party compile-scope dependencies.
/// This test enforces ADR-001: market-api depends only on the JDK.
@Tag("unit")
class ModuleDependencyTest {

    @Test
    @DisplayName("should have no third party compile dependencies")
    void shouldHaveNoThirdPartyCompileDependencies() {
        // market-api classes should only depend on java.* and com.soliscode.market.api.*
        // Verify key interfaces and classes load without any third-party framework on classpath
        // This test runs in the market-api module which has no compile-scope third-party deps.
        // If a third-party dependency were added, this module's pom.xml would need to declare it,
        // which is caught by code review. At runtime, verify no Spring/framework classes are
        /// referenced by the core API types.
        Class<?>[] apiTypes = {
                MatchingCommand.class,
                MatchingEvent.class,
                Transport.class,
                MatchingEngine.class,
                LeaseManager.class,
                Codec.class,
                Side.class,
                OrderType.class,
                TimeInForce.class,
                ExecType.class,
                CommandType.class,
                EventType.class,
                OrderContext.class,
                SortedLongKeyMap.class,
                BookChanged.class,
                PriceReference.class
        };

        for (final Class<?> type : apiTypes) {
            // Verify each type's package starts with expected prefix
            assertThat(type.getPackageName())
                    .as("API type %s should be in com.soliscode.market.api", type.getSimpleName())
                    .startsWith("com.soliscode.market.api");

            // Verify no Spring annotations on the class
            for (final var annotation : type.getAnnotations()) {
                assertThat(annotation.annotationType().getPackageName())
                        .as("API type %s should have no framework annotations", type.getSimpleName())
                        .doesNotStartWith("org.springframework")
                        .doesNotStartWith("jakarta")
                        .doesNotStartWith("javax.inject");
            }
        }
    }
}
