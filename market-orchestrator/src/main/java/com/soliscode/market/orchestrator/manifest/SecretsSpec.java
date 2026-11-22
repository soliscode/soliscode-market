/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.manifest;

/// Where the orchestrator finds runtime secrets (FIX session passwords,
/// etcd client certs, drop-copy keys).
///
/// Per ADR-026's "OSI-OSS only" rule, the v1 source is `FILE` —
/// `0400`-permissioned files under [#path]. Future sources (HSM via
/// PKCS#11, OpenBao) extend this enum.
///
/// @param source where secrets live (`FILE` for v1)
/// @param path directory or store reference appropriate to the source
public record SecretsSpec(
    Source source,
    String path
) {
    /// Where the orchestrator's runtime secrets live.
    public enum Source {
        /// Secrets in `0400`-permissioned files (the v1 source).
        FILE,
        /// Secrets in a hardware security module via PKCS#11.
        HSM,
        /// Secrets in an OpenBao store.
        OPENBAO
    }

    /// Validates that the source and path are present.
    public SecretsSpec {
        if (source == null) {
            throw new IllegalArgumentException("SecretsSpec.source is required");
        }
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("SecretsSpec.path is required");
        }
    }
}
