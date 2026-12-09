/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/// T-0197 fork group 5: the market event feed's Kafka output tests. They need `market-event-feed`
/// and the embedded Kafka broker on the classpath, which groups 1–4 exclude (rule I-1: every venue
/// process, and the dev-mode WebUI plugin, run without Kafka). Surefire runs this suite in its own
/// execution (`kafka-feed-system-tests`), one fork, with Kafka present.
///
/// T-0617: and `TopologyBRfqDownstreamSystemTest`, whose feed reads RFQ's output through `market-event-feed`'s
/// `RfqFeedSource`.
///
/// **Adding a test class?** Only a feed test that needs `market-event-feed` belongs here;
/// `ForkGroupMembershipTest` fails the build if a `*SystemTest` class is in no group or in two.
@Suite
@SelectClasses({
        TopologyBDualOutputEquivalenceSystemTest.class,
        TopologyBEventFeedRoleSystemTest.class,
        TopologyBKafkaEventTopicsSystemTest.class,
        TopologyBKafkaFeedSystemTest.class,
        TopologyBRfqDownstreamSystemTest.class
})
public class ForkGroup5KafkaSuite {
}
