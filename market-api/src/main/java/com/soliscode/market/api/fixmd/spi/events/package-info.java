/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Event-argument interfaces handed to [com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin]
/// body-encoder methods.
///
/// Each event is a read-only view passed to the plugin on the matching dispatch thread.
/// Implementations may be flyweights — plugins MUST NOT retain references past the SPI
/// call return.
@NullMarked
package com.soliscode.market.api.fixmd.spi.events;

import org.jspecify.annotations.NullMarked;
