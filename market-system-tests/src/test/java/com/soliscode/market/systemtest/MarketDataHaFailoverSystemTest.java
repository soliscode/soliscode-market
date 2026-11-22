/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/// System tests for market-data-layer HA failover (Feature 013).
///
/// T-0121 Wave 4: disabled. The original test drove `StandbyPromotionWatcher`
/// to start the QFJ `MarketDataFIXAcceptor` after lease acquisition; that
/// watcher + acceptor pair retired with the QFJ MD layer. The Artio
/// MD acceptor binds at boot rather than lease-acquisition-time, so the
/// HA promotion semantics need to be redesigned around Artio's lifecycle
/// before this test can be rewritten — that's scheduled alongside T-0123's
/// session-layer Artio migration.
@Tag("system")
@Disabled("T-0121 Wave 4: rewrite for Artio HA semantics in T-0123.")
class MarketDataHaFailoverSystemTest {

    /// Placeholder. The class is kept so the test class name remains
    /// associated with the historical Feature 013 acceptance assertions in
    /// CI reporting; the body is restored alongside T-0123.
    @Test
    void placeholderPendingArtioHaRewrite() {
        // No-op until T-0123 (session-layer Artio + HA rewire).
    }
}
