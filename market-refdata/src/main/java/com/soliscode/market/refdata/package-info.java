/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// In-memory reference-data implementations of the `market-api` service
/// interfaces (T-0144).
///
/// This module exists so `market-api` can stay a pure contract kernel:
/// the concrete membership / instrument / instrument-group / system-config
/// services and the three-tier effective-config resolver live here, while
/// every business-logic module (`market-session`, `market-matching`,
/// `market-rfq`, `market-marketdata`) continues to depend only on the
/// `market-api` interfaces ([com.soliscode.market.api.MembershipService],
/// [com.soliscode.market.api.MembershipStore],
/// [com.soliscode.market.api.InstrumentService],
/// [com.soliscode.market.api.EffectiveConfigLookup], …).
///
/// ## Design constraints
///
///   - Annotation-free: no Spring, no framework imports — wiring happens
///     in `market-app`, the only production module that depends on
///     `market-refdata` at compile scope. Business-logic modules may add
///     a **test-scope** dependency to use these implementations as test
///     fixtures.
///   - Depends only on `market-api` (and the JDK).
@NullMarked
package com.soliscode.market.refdata;

import org.jspecify.annotations.NullMarked;
