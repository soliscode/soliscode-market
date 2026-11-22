/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import com.soliscode.market.transport.aeron.AeronTransport.Endpoint;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;

/// T-0092 — the Aeron client of the matching channel's `AERON` mode
/// (`market.transport.matching-channel.type=AERON`), and its settings.
///
/// The matching channel crosses hosts in Topology C and D, where the processes share no file
/// system for Chronicle Queue. Each side connects its own Aeron client to its process's media
/// driver (the embedded one, unless `market.transport.matching-channel.aeron.directory` names
/// another) and opens the channel with [com.soliscode.market.transport.aeron.AeronTransport].
/// The settings, under `market.transport.matching-channel.aeron`:
///
/// | Key | Default | |
/// |-----|---------|---|
/// | `commands-channel` | (required) | this process's channel for the commands (session → matching) |
/// | `commands-destinations` | none | where a session-side process sends them: each matching process's endpoint |
/// | `commands-stream-id` | 3001 | their stream |
/// | `events-channel` | (required) | this process's channel for the events (matching → session) |
/// | `events-destinations` | none | where a matching process sends them: each session-side process's endpoint |
/// | `events-stream-id` | 3002 | their stream |
/// | `send-timeout-ms` | 2000 | how long a send waits for a subscriber or for back-pressure to clear before it fails |
/// | `directory` | the embedded driver's | the media driver to connect to |
///
/// A publishing side whose channel is a manual multi-destination one (`aeron:udp?control-mode=manual`)
/// sends to each of its destinations; a subscribing side's channel is its own endpoint
/// (`aeron:udp?endpoint=host:port`). The orchestrator's `ManifestHostResolver` sets them for each role
/// of a deployment.
///
/// Not an `Aeron` bean, so that the venue's other Aeron clients, injected by type, stay
/// unambiguous. The transports that use it depend on it, so it is closed after them.
public final class MatchingChannelAeron implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingChannelAeron.class);
    private static final String PREFIX = "market.transport.matching-channel.aeron.";

    private final VenueAeronClient client;
    private final Settings settings;

    private MatchingChannelAeron(final VenueAeronClient clientArg, final Settings settingsArg) {
        this.client = clientArg;
        this.settings = settingsArg;
    }

    /// Reads the settings and connects the client.
    ///
    /// @param environment the venue's configuration
    /// @param mediaDriver the process's embedded media driver, if it has one
    /// @param guard stops the process in an orderly way if the client terminates (T-0225), if
    ///        available
    /// @param clientName the client's name in logs
    /// @return the connected client
    /// @throws IllegalStateException if a channel is not set, or there is no media driver to use
    static MatchingChannelAeron connect(final Environment environment, final @Nullable MediaDriver mediaDriver,
            final @Nullable AeronClientTerminationGuard guard, final String clientName) {
        Settings settings = Settings.of(environment);
        VenueAeronClient client = VenueAeronClient.connect(environment.getProperty(PREFIX + "directory", ""),
                mediaDriver, guard, clientName, PREFIX + "directory");
        LOG.info("Matching channel ({}): AERON commands={} events={} sendTimeoutMs={} driver={}", clientName,
                settings.commands(), settings.events(), settings.sendTimeoutMillis(),
                client.aeron().context().aeronDirectoryName());
        return new MatchingChannelAeron(client, settings);
    }

    /// The connected client.
    ///
    /// @return the client
    public Aeron aeron() {
        return client.aeron();
    }

    /// The channel's settings.
    ///
    /// @return the settings
    public Settings settings() {
        return settings;
    }

    @Override
    public void close() {
        client.close();
    }

    /// The matching channel's Aeron settings.
    ///
    /// @param commands where commands go
    /// @param events where events go
    /// @param sendTimeoutMillis how long a send waits
    public record Settings(Endpoint commands, Endpoint events, long sendTimeoutMillis) {

        /// Reads them from the configuration.
        ///
        /// @param environment the venue's configuration
        /// @return the settings
        /// @throws IllegalStateException if a channel is not set
        static Settings of(final Environment environment) {
            return new Settings(
                    new Endpoint(required(environment, "commands-channel"),
                            environment.getProperty(PREFIX + "commands-stream-id", Integer.class, 3001),
                            list(environment, "commands-destinations")),
                    new Endpoint(required(environment, "events-channel"),
                            environment.getProperty(PREFIX + "events-stream-id", Integer.class, 3002),
                            list(environment, "events-destinations")),
                    environment.getProperty(PREFIX + "send-timeout-ms", Long.class, 2000L));
        }

        private static List<String> list(final Environment environment, final String key) {
            String[] values = environment.getProperty(PREFIX + key, String[].class, new String[0]);
            return List.of(values);
        }

        private static String required(final Environment environment, final String key) {
            String value = environment.getProperty(PREFIX + key, "");
            if (value.isBlank()) {
                throw new IllegalStateException(
                        "market.transport.matching-channel.type=AERON requires " + PREFIX + key);
            }
            return value;
        }
    }
}
