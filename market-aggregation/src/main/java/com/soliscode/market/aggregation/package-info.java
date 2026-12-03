/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// The aggregation cluster (ADR 054, ADR 055): a replica reads every matching shard's output and
/// log recordings and keeps each client order's record, with checkpoints that are a store.
@NullMarked
package com.soliscode.market.aggregation;

import org.jspecify.annotations.NullMarked;
