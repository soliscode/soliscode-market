/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// A mocked [ArtioFixTranslator] for tests of what uses one. T-0520: it has the client blocks of new
/// orders that a real translator has, since the acceptor dispatches every command through them.
final class MockTranslators {

    private MockTranslators() {
    }

    /// A mocked translator whose every translation gives nothing, with real client blocks.
    ///
    /// @return the mock
    static ArtioFixTranslator translator() {
        ArtioFixTranslator translator = mock(ArtioFixTranslator.class);
        when(translator.blocks()).thenReturn(new NewOrderBlocks());
        return translator;
    }
}
