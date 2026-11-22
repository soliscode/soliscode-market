/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// The in-tree FIX 4.4 order-entry dialect plugin, `fix.4.4.oe.standard` (F-040 / ADR-036):
/// the pre-plugin order-entry decode and encode re-homed behind the
/// [com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin] SPI with no change on the wire.
@NullMarked
package com.soliscode.market.session.fixoe.plugins.fix44standard;

import org.jspecify.annotations.NullMarked;
