/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import java.util.regex.Pattern;

/// Topic names for one venue (ADR-037 §3): `<prefix>.<venue>.state.<entity>` for the log-compacted
/// state tables and `<prefix>.<venue>.events.<type>` for the retained event streams. The prefix is
/// `market` unless configured otherwise.
///
/// @param prefix the leading name segment (`market`)
/// @param venueId the venue id, so several venues can share a cluster
public record FeedTopics(String prefix, String venueId) {

    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_-]+");

    /// Validates both segments: they must be legal in a Kafka topic name and contain no dot.
    public FeedTopics {
        requireSegment(prefix, "prefix");
        requireSegment(venueId, "venueId");
    }

    /// The compacted topic holding a state entity's rows.
    ///
    /// @param entity the state entity, e.g. `book`
    /// @return `<prefix>.<venue>.state.<entity>`
    public String state(final String entity) {
        return prefix + '.' + venueId + ".state." + requireSegment(entity, "entity");
    }

    /// The retained topic holding an event stream's records.
    ///
    /// @param stream the event stream, e.g. `trades`
    /// @return `<prefix>.<venue>.events.<stream>`
    public String events(final String stream) {
        return prefix + '.' + venueId + ".events." + requireSegment(stream, "stream");
    }

    /// Whether `topic` is one of this venue's state topics.
    ///
    /// @param topic a topic name
    /// @return `true` for a `<prefix>.<venue>.state.*` topic
    public boolean isState(final String topic) {
        return topic.startsWith(prefix + '.' + venueId + ".state.");
    }

    private static String requireSegment(final String value, final String name) {
        if (value == null || !SEGMENT.matcher(value).matches()) {
            throw new IllegalArgumentException(name + " must match " + SEGMENT + ": " + value);
        }
        return value;
    }
}
