/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.reference;

import tools.jackson.databind.JsonNode;

/// Reads the venue's typed admin REST API for the reference-data resync (ADR-037 §4, T-0189).
///
/// The admin broadcast only carries mutations made after the venue started; YAML boot seeds never
/// reach it. So every cold start (and every gap, and a venue reset) rebuilds the reference tables
/// from these GETs, then continues from the broadcast.
public interface AdminSnapshotSource {

    /// Reads one admin endpoint.
    ///
    /// @param path the path below the admin base URL, e.g. `/admin/instruments`
    /// @return the parsed JSON response body
    /// @throws SnapshotUnavailableException if the endpoint cannot be read (unreachable, non-2xx,
    ///         unparsable); the caller retries later
    JsonNode get(String path);
}
