/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.failover;

import java.util.function.Consumer;

/// Abstract observer of one matching shard's etcd lease key.
///
/// Two implementations:
///
///   - `EtcdLeaseObserver` — production, jetcd `Watch.watch()` on the
///     lease key; DELETE events fire `onLeaseLost`.
///   - In-memory test substitute (in `src/test`) for unit-testing
///     [FailoverPolicy] without etcd.
///
/// Implementations must be thread-safe — `subscribe` may be called from
/// the policy's setup thread; the observer's internal callback runs on
/// a watch-thread; `close` may run on the policy's teardown thread.
public interface LeaseObserver extends AutoCloseable {

    /// Begins watching the lease key. The callback fires once per
    /// observed lease loss (DELETE event from etcd). The observer
    /// re-subscribes after callback invocation so subsequent losses are
    /// also reported.
    ///
    /// @param shardId the shard whose lease key to watch
    /// @param onLeaseLost invoked with the shard id whose lease was lost
    void subscribe(int shardId, Consumer<Integer> onLeaseLost);

    @Override
    void close();
}
