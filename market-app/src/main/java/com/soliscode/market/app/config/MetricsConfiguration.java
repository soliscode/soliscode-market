/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.ByteBuffer;

import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/// Allocates the Agrona `CountersManager` used by all domain modules for
/// low-overhead counters on the critical path.
///
/// Active only when `market.metrics.enabled=true`.
@Configuration
@ConditionalOnProperty(name = "market.metrics.enabled", havingValue = "true")
public class MetricsConfiguration {

    private static final int METADATA_BUFFER_LENGTH = 4096 * 256;
    private static final int VALUES_BUFFER_LENGTH   = 4096 * 256;

    /// Creates metrics configuration.
    public MetricsConfiguration() {}

    /// Shared Agrona counters manager. All metrics keys are claimed at startup from this
    /// manager by the domain modules that receive it as a constructor argument.
    ///
    /// @return counters manager
    @Bean
    public CountersManager countersManager() {
        UnsafeBuffer metadataBuffer = new UnsafeBuffer(
                ByteBuffer.allocateDirect(METADATA_BUFFER_LENGTH));
        UnsafeBuffer valuesBuffer = new UnsafeBuffer(
                ByteBuffer.allocateDirect(VALUES_BUFFER_LENGTH));
        return new CountersManager(metadataBuffer, valuesBuffer);
    }
}
