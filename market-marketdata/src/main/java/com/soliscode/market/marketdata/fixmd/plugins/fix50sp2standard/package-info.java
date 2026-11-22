/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// In-tree reference plugin for the standard FIX 5.0 SP2 market-data wire format
/// over FIXT.1.1 transport (T-0034 / ADR-034).
///
/// A separate, independently-versionable sibling of the FIX 4.4 reference plugin
/// that shares the version-stable MD body encoding via
/// [com.soliscode.market.marketdata.fixmd.plugins.fix44standard.AbstractStandardMdFormatPlugin].
/// Activated only when enabled via `market.md-fix.plugins.fix.5.0sp2.standard.enabled`.
@NullMarked
package com.soliscode.market.marketdata.fixmd.plugins.fix50sp2standard;

import org.jspecify.annotations.NullMarked;
