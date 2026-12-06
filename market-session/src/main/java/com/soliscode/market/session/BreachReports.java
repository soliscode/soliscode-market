/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BreachLimit;

/// T-0588 (ADR 060, section 3) — what the shards have reported of the firms' breach levels, as the
/// decider ([BreachDecider]) reads it: a gateway's [LogBlocks] off a cluster, and a deciding
/// replica's tables (its `BlockStates`) on one.
public interface BreachReports {

    /// Every shard's breach states, as the decider takes them up at its start (a copy).
    ///
    /// @return the states, each with its shard, firm and limit
    List<LogBlocks.ShardBreach> breaches();

    /// A shard's last record of a firm's breach level of one limit.
    ///
    /// @param shard the shard
    /// @param firm the firm
    /// @param limit the limit
    /// @return the record's values, or `null` when the shard holds no level of it
    LogBlocks.@Nullable Breach breachOf(int shard, int firm, BreachLimit limit);

    /// A number that grows with each record of a shard, firm and limit that was taken (a "none"
    /// state's too), so that a decider that notes it when it sends knows when the shard has written
    /// one since.
    ///
    /// @param shard the shard
    /// @param firm the firm
    /// @param limit the limit
    /// @return the number
    long breachRecords(int shard, int firm, BreachLimit limit);

    /// T-0588 (ADR 060, section 4): the last release that a shard's last breach record of a firm and limit
    /// names (its decider's last applied release), so that a release's answer counts only once shard 0 has
    /// recorded a state that names it.
    ///
    /// @param shard the shard
    /// @param firm the firm
    /// @param limit the limit
    /// @return the release's shard-0 record number; 0 if none (and always off a cluster)
    default long releaseReflected(final int shard, final int firm, final BreachLimit limit) {
        return 0L;
    }
}
