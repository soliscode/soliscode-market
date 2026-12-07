/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

/// T-0524 — the operator's fork of a restored shard log ([ForkShardLogMain]), for the tests of other modules (the
/// consumers that read across a fork): the command line's run, without its exit.
public final class ShardLogForks {

    private ShardLogForks() {
    }

    /// Forks a shard's log, as the command line does.
    ///
    /// @param args the command line's arguments
    /// @return its exit status: 0 forked
    public static int run(final String... args) {
        return ForkShardLogMain.run(args);
    }
}
