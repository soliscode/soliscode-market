/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Platform-side implementation of the F-038 FIX market-data plugin SPI.
///
/// Holds the loaded plugin catalogue ([MdFixPluginRegistry]), the hand-rolled isolation
/// decorator ([SafePluginProxy]), the two-stage fan-out dispatcher
/// ([MdFixEventDispatcher]), and boot-time dictionary merging
/// ([DictionaryMerger]). The off-thread admin-event pipeline lives in the `admin`
/// sub-package; Micrometer metrics in `metrics`; FIX 4.4 reject reason constants in
/// `reject`.
///
/// Public SPI types are in `com.soliscode.market.api.fixmd.spi`; this package is the
/// internal platform side and is not on the plugin author's compile classpath.
@NullMarked
package com.soliscode.market.marketdata.fixmd;

import org.jspecify.annotations.NullMarked;
