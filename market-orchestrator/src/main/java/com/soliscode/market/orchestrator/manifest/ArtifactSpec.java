/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

/// The deployable artefact a manifest names: the JAR path on each host
/// and the config-overlay path that produces the per-deployment YAML
/// merge. Both are absolute paths on the target host's filesystem.
///
/// @param jar absolute path to the executable JAR (e.g.
///   `/var/lib/market/artifacts/market-app-1.42.0.jar`)
/// @param configOverlay absolute path to the YAML overlay (e.g.
///   `/etc/market/overlays/us-east-prod.yml`)
public record ArtifactSpec(
    String jar,
    String configOverlay
) {
    /// Validates that both the JAR and config-overlay paths are present.
    public ArtifactSpec {
        if (jar == null || jar.isBlank()) {
            throw new IllegalArgumentException("ArtifactSpec.jar is required");
        }
        if (configOverlay == null || configOverlay.isBlank()) {
            throw new IllegalArgumentException("ArtifactSpec.configOverlay is required");
        }
    }
}
