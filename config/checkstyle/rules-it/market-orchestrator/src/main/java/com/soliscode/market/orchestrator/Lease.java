/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator;

import org.springframework.stereotype.Component;

/// A lease timed by real time, in the orchestrator.
@Component
public class Lease {

    /// The time of day.
    ///
    /// @return milliseconds since the epoch
    public long now() {
        return System.currentTimeMillis();
    }
}
