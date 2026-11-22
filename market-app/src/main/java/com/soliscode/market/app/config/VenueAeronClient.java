/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;

/// T-0092 — an Aeron client the venue opens for one of its cross-host channels (the matching
/// channel, the admin broadcast), connected to the process's media driver.
///
/// Not an `Aeron` bean: the venue's other Aeron clients are injected by type, and a second
/// `Aeron` bean would make them ambiguous. A channel bean that uses it depends on it, so Spring
/// closes the channel first.
public final class VenueAeronClient implements AutoCloseable {

    private final Aeron aeron;

    private VenueAeronClient(final Aeron aeronArg) {
        this.aeron = aeronArg;
    }

    /// Connects a client.
    ///
    /// @param directory the media driver's directory; blank for the process's embedded driver
    /// @param mediaDriver the process's embedded media driver, if it has one
    /// @param guard stops the process in an orderly way if the client terminates (T-0225), if
    ///        available
    /// @param clientName the client's name in logs
    /// @param directoryKey the configuration key of `directory`, for the error message
    /// @return the connected client
    /// @throws IllegalStateException if there is no media driver to connect to
    static VenueAeronClient connect(final String directory, final @Nullable MediaDriver mediaDriver,
            final @Nullable AeronClientTerminationGuard guard, final String clientName, final String directoryKey) {
        String dir = directory;
        if (dir.isBlank()) {
            if (mediaDriver == null) {
                throw new IllegalStateException(clientName + " needs a media driver: the embedded one "
                        + "(market.artio.enabled) or " + directoryKey);
            }
            dir = mediaDriver.aeronDirectoryName();
        }
        Aeron.Context context = new Aeron.Context().aeronDirectoryName(dir);
        if (guard != null) {
            guard.protect(context, clientName, 0L);
        }
        return new VenueAeronClient(Aeron.connect(context));
    }

    /// The connected client.
    ///
    /// @return the client
    public Aeron aeron() {
        return aeron;
    }

    @Override
    public void close() {
        aeron.close();
    }
}
