/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// SolisCode WebUI plugins for the venue admin interface (T-0186, T-0198).
///
/// [com.soliscode.market.adminui.VenueDataSourcePlugin] is the WebUI output of the market event
/// feed (ADR-037, dev mode): it embeds `market-event-feed-core` in the WebUI monolith and serves
/// each feed entity as a live table, with no Kafka installed. It is packaged in this module's
/// shaded `-plugin` jar and registered through `META-INF/services`.
package com.soliscode.market.adminui;
