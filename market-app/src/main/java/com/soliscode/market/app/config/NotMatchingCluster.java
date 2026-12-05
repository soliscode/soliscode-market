/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/// T-0522 (ADR 057, section 3): matches unless the matching channel is a matching cluster
/// (`market.transport.matching-channel.type=CLUSTER`), where a gateway's order-id count comes from
/// the shards' logs only, and ADR 022's watermark file is not used.
public final class NotMatchingCluster implements Condition {

    /// Creates the condition.
    public NotMatchingCluster() {
    }

    @Override
    public boolean matches(final ConditionContext context, final AnnotatedTypeMetadata metadata) {
        return !"CLUSTER".equalsIgnoreCase(context.getEnvironment().getProperty(
                "market.transport.matching-channel.type", ""));
    }
}
