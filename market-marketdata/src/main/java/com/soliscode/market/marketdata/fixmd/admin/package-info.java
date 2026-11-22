/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Off-critical-path admin-event pipeline for the FIX market-data plugin subsystem.
///
/// [SafePluginProxy][com.soliscode.market.marketdata.fixmd.SafePluginProxy] enqueues an
/// [AdminEvent] onto [AdminEventQueue] whenever a plugin crosses the consecutive-failure
/// threshold; [AdminEventWriterThread] drains the queue and publishes the event through
/// the platform's admin broadcast channel. Pool-backed event records keep the producer
/// allocation-free.
@NullMarked
package com.soliscode.market.marketdata.fixmd.admin;

import org.jspecify.annotations.NullMarked;
