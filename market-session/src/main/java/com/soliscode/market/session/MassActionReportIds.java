/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicLong;

/// Makes each mass cancel report's id: a random 64-bit value drawn at start-up, in hex, then `-` and
/// a counter. So no two processes or starts share one, whatever the shard.
///
/// Thread safety: any thread.
final class MassActionReportIds {

    private final String prefix = Long.toHexString(new SecureRandom().nextLong()) + "-";
    private final AtomicLong counter = new AtomicLong();

    /// Returns the next id.
    ///
    /// @return the id, no other report's
    String next() {
        return prefix + counter.incrementAndGet();
    }
}
