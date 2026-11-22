/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// The order-entry FIX dialect plugin SPI (F-040 / ADR-036): the plugin interface, its manifest
/// and capabilities, the dialect-agnostic inbound views a plugin fills on decode, and the
/// outbound views it reads on encode. No engine type (Artio, Agrona) appears here.
///
/// @see com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin
@NullMarked
package com.soliscode.market.api.fixoe.spi;

import org.jspecify.annotations.NullMarked;
