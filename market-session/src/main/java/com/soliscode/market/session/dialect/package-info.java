/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Per-session dialect resolution for the F-038 FIX market-data plugin subsystem.
///
/// Holds the SenderCompID → `formatId` mapping table and the Logon-time validation
/// path that issues `Logout (35=5)` for any of the four DIA-* failure modes
/// (INVALID_DIALECT_CONFIG, DIALECT_NOT_LOADED, BEGINSTRING_MISMATCH,
/// APPLVERID_MISMATCH). The market-data request views that plugins read through
/// the JDK-only [com.soliscode.market.api.fixmd.spi.MdRequestView] SPI live in
/// the `market-marketdata` FIX-MD plugin path.
@NullMarked
package com.soliscode.market.session.dialect;

import org.jspecify.annotations.NullMarked;
