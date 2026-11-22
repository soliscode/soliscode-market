/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;

/// T-0270: the ports this process's acceptors and web server actually bound, by the key that
/// configures each. A caller may give a port key as `0` to have the venue choose a free port;
/// the readiness file and the `VENUE_READY` line ([VenueReadiness]) report what was bound.
///
/// Thread safety: thread-safe. A FIX engine reports its port from its framer thread, the web
/// server from the thread that starts it.
public final class BoundPorts {

    /// `market.order-entry.port`: the order-entry FIX acceptor.
    public static final String ORDER_ENTRY = "market.order-entry.port";
    /// `market.market-data.port`: the market-data FIX acceptor.
    public static final String MARKET_DATA = "market.market-data.port";
    /// `market.drop-copy.port`: the drop-copy FIX acceptor.
    public static final String DROP_COPY = "market.drop-copy.port";
    /// `server.port`: the HTTP server (admin REST API, actuator).
    public static final String HTTP = "server.port";
    /// `market.order-entry.fixp.port`: the binary order-entry (FIXP) acceptor (T-0439).
    public static final String FIXP = "market.order-entry.fixp.port";
    /// `market.md-sbe.control-plane.fix.port`: the SBE market data's FIX control plane (T-0439).
    public static final String MD_SBE_CONTROL_PLANE = "market.md-sbe.control-plane.fix.port";

    private final Map<String, Integer> ports = new ConcurrentHashMap<>();
    private final Map<String, Integer> planned = new ConcurrentHashMap<>();

    /// Creates an empty record.
    public BoundPorts() {}

    /// Records the port bound for a key (the latest bind wins: an acceptor unbound and bound
    /// again may get another port when it was configured as `0`).
    ///
    /// @param key the port's configuration key
    /// @param port the port bound
    public void bound(final String key, final int port) {
        ports.put(key, port);
    }

    /// A listener that records the ports bound for a key.
    ///
    /// @param key the port's configuration key
    /// @return the listener
    public IntConsumer listener(final String key) {
        return port -> bound(key, port);
    }

    /// The port bound for a key.
    ///
    /// @param key the port's configuration key
    /// @return the port, or empty if nothing has bound for it
    public OptionalInt port(final String key) {
        Integer port = ports.get(key);
        return port == null ? OptionalInt.empty() : OptionalInt.of(port);
    }

    /// T-0439: records the port an acceptor or server of this process is configured to listen on,
    /// when it is created and before it binds (now, or when the process is named active), so that the
    /// binary port can be checked against every other port the process binds (Feature 042 Rule
    /// SET-1).
    ///
    /// @param key the port's configuration key
    /// @param port the configured port (`0` binds a free one, which cannot collide)
    public void planned(final String key, final int port) {
        planned.put(key, port);
    }

    /// T-0439: the ports the process's acceptors and servers are configured to listen on.
    ///
    /// @return each port's configuration key and port
    public Map<String, Integer> planned() {
        return Map.copyOf(planned);
    }

    /// Refuses a port key given as `0` where the process does not bind it at start, and so
    /// cannot report the port chosen when it is ready.
    ///
    /// @param key the port's configuration key
    /// @param port the configured port
    /// @param bindsAtStart whether the process binds this port before it reports itself ready
    /// @param why why it does not, for the message
    /// @throws IllegalStateException if the port is `0` and is not bound at start
    public static void requireReportable(final String key, final int port, final boolean bindsAtStart,
            final String why) {
        if (port == 0 && !bindsAtStart) {
            throw new IllegalStateException(key + "=0 is not supported here: " + why
                    + ", so the venue could not report the port it chose. Give the port explicitly.");
        }
    }
}
