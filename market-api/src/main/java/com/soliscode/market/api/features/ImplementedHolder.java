/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Lazy holder for the canonical [FeatureStatus.Implemented] singleton.
/// Lives outside [FeatureStatus] so that initialising the singleton does
/// not run inside the interface's static initializer — which would invite
/// `ClassInitializationDeadlock` between [FeatureStatus] and its permitted
/// subclass [FeatureStatus.Implemented].
///
/// Package-private and not directly callable; use
/// [FeatureStatus#implemented()] from outside this package.
final class ImplementedHolder {

    /// The single shared `Implemented` instance.
    static final FeatureStatus.Implemented INSTANCE = new FeatureStatus.Implemented();

    private ImplementedHolder() {}
}
