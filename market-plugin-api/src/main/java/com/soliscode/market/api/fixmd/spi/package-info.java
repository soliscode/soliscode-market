/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Public Service Provider Interface for FIX market-data wire-format plugins (Feature 038).
///
/// Third-party plugin jars implement [com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin]
/// and are discovered at boot via `ServiceLoader`. The SPI is translation-only: plugins
/// own only body encoding, per-session framing, dialect MDReqGrp extension parsing, and
/// MDReqReject encoding. The platform retains ownership of the QuickFIX/J acceptor,
/// session machinery, shared subscription registry, frame fan-out, and entitlement model.
///
/// This package depends only on the JDK — no QuickFIX/J, no Agrona, no Spring. Platform
/// adapters in `market-session` and `market-marketdata` bridge between this SPI and the
/// engine-specific types those modules use internally.
///
/// @see com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin
@NullMarked
package com.soliscode.market.api.fixmd.spi;

import org.jspecify.annotations.NullMarked;
