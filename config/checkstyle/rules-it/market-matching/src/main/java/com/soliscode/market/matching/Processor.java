/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.transport.Transport;

/// Matching code that holds a transport.
public class Processor {

    private final Transport transport;

    /// A processor on a transport.
    ///
    /// @param channel the transport
    public Processor(final Transport channel) {
        this.transport = channel;
    }

    /// The transport.
    ///
    /// @return the transport
    public Transport transport() {
        return transport;
    }
}
