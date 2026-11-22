/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// In-tree reference plugin for the standard FIX 4.4 market-data wire format.
///
/// Strangler-fig extraction of F-026's `DeltaEncoder` and `SnapshotEncoder` —
/// produces the same body fields and framing F-026 emits today, packaged behind
/// the [com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin] interface so the
/// F-038 plugin runtime can dispatch through it. F-026's encoders remain in the
/// module under Rule MIG-5 (rollback safety until the byte-identity gate clears).
@NullMarked
package com.soliscode.market.marketdata.fixmd.plugins.fix44standard;

import org.jspecify.annotations.NullMarked;
