/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.agrona.concurrent.BackoffIdleStrategy;

import io.aeron.CommonContext;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

/// T-0614 (ADR 066, section 7): an orchestrated gateway's media driver for RFQ's cluster (its client and its copy
/// of the output), a driver of its own beside matching's, so that RFQ's client depends on nothing of matching's
/// wiring. In the application's Topologies B and C the gateway uses its member's driver instead.
public final class RfqClientDriver implements AutoCloseable {

    private final MediaDriver driver;

    /// Launches the driver, in a directory of its own named for the gateway's producer.
    ///
    /// @param settings RFQ's cluster
    public RfqClientDriver(final RfqClusterSettings settings) {
        this.driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.getAeronDirectoryName() + "-rfq-gateway-" + settings.producerId())
                .threadingMode(ThreadingMode.SHARED)
                .sharedIdleStrategy(new BackoffIdleStrategy())
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true));
    }

    /// The driver's directory, for the gateway's Aeron clients.
    ///
    /// @return the directory
    public String directory() {
        return driver.aeronDirectoryName();
    }

    @Override
    public void close() {
        driver.close();
    }
}
