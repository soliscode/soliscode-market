/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.plugin;

/// The version of the plugin API (ADR 051): `MAJOR.MINOR.PATCH`, the semantic version of the
/// `market-plugin-api` artifact, independent of the venue's own.
///
/// A plugin declares the version it was built against by implementing `pluginApiVersion()` of its
/// plugin interface with `return PluginApiVersion.CURRENT;`. `CURRENT` is a compile-time constant,
/// so the compiler copies its value into the plugin's class file: the plugin answers the version
/// it was compiled against, not the venue's.
///
/// **The rule.** A venue whose plugin API is `M.n.p` loads a plugin that declares `M.m.q` with
/// `m ≤ n`, whatever `q`; any other version, or one that is not three dot-separated non-negative
/// integers, refuses start-up.
public final class PluginApiVersion {

    /// The version of the plugin API this artifact is, copied into a plugin when it is compiled.
    public static final String CURRENT = "8.0.0";

    private PluginApiVersion() {
    }
}
