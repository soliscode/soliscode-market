/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.collections.Int2ObjectHashMap;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Session;

/// Subscription registry for the F-038 FIX market-data plugin subsystem.
///
/// **Concurrency model.**
/// - **Writes** (subscribe / unsubscribe / removeSession / replacePluginLocalState)
///   serialise on a monitor and perform a copy-on-write rebuild of an
///   `Int2ObjectHashMap<SubscriberSnapshot[]>` snapshot, then volatile-publish the
///   new reference.
/// - **Reads** (matching dispatch thread) issue a single volatile read of
///   [#snapshot()] and treat the returned map as immutable for the rest of the
///   event handler. A single primitive index walk over the returned array is
///   allocation-free per event.
///
/// The per-subscription `state` field (`PENDING_SNAPSHOT` → `ACTIVE`) lives on
/// [SessionStateHolder] inside each [SubscriberSnapshot]; transitions are a single
/// volatile write and do NOT rebuild the snapshot map.
///
/// **Empty-array convention.** A removed last subscription for an instrument
/// produces a missing key in the map (not a zero-length array); the matching
/// dispatch thread's `subscribersFor` returns a shared empty array so the hot path
/// can skip without an extra null check.
///
/// This registry is independent of the F-026 `SubscriptionRegistry`
/// that still backs the existing FIX 4.4 wire path. F-038's strangler-fig lifecycle
/// (MIG-5) keeps both alive until the pre-migration registry is removed.
public final class MdFixSubscriptionRegistry {

    private static final SubscriberSnapshot[] EMPTY = new SubscriberSnapshot[0];

    private final Object writerLock = new Object();
    private final AtomicLong epoch = new AtomicLong();

    /// Whole-map CoW under a volatile reference. The reader holds the returned
    /// reference for the duration of one event; the writer publishes a new map on
    /// every mutation.
    private volatile Int2ObjectHashMap<SubscriberSnapshot[]> snapshot =
            new Int2ObjectHashMap<>();

    /// T-0117: deduplicated per-session view — one [SubscriberSnapshot] per
    /// unique `Session.targetCompId()` regardless of how many instruments
    /// the session is subscribed to. Used by
    /// `MdFixEventDispatcher.dispatchSystemEvent` to send exactly one
    /// venue-wide `35=h` per logged-in session. CoW-maintained alongside
    /// [#snapshot] on every subscribe / removeSession.
    private volatile SubscriberSnapshot[] uniqueSessionSubscribers = EMPTY;

    /// Creates an empty subscription registry.
    public MdFixSubscriptionRegistry() {
    }

    /// Returns the next monotonically increasing subscription epoch. Callers use
    /// this to populate [SubscriberSnapshot#subscriptionEpoch()] when constructing
    /// records.
    ///
    /// @return the next epoch value
    public long nextEpoch() {
        return epoch.incrementAndGet();
    }

    /// Returns the current CoW snapshot map. The matching dispatch thread reads
    /// this once per event and treats the returned reference as immutable.
    ///
    /// @return the current snapshot map; never `null`
    public Int2ObjectHashMap<SubscriberSnapshot[]> snapshot() {
        return snapshot;
    }

    /// Returns the array of subscribers for the given instrument, or an empty
    /// array if there are none. Allocation-free.
    ///
    /// @param instrumentId the instrument identifier
    /// @return the subscriber array; never `null`
    public SubscriberSnapshot[] subscribersFor(final int instrumentId) {
        final SubscriberSnapshot[] arr = snapshot.get(instrumentId);
        return arr == null ? EMPTY : arr;
    }

    /// T-0117: returns one [SubscriberSnapshot] per unique session
    /// (`targetCompId`), regardless of how many instruments each session
    /// has subscribed to. Used by `MdFixEventDispatcher.dispatchSystemEvent`
    /// to fan venue-wide `35=h` exactly once per logged-in session.
    /// Allocation-free; reader sees a coherent CoW-published snapshot.
    ///
    /// @return the per-session dedup array; never `null`
    public SubscriberSnapshot[] uniqueSessionSubscribers() {
        return uniqueSessionSubscribers;
    }

    /// Adds a subscription. If a subscription already exists for
    /// `(instrumentId, subscription.session().targetCompId())` it is replaced
    /// in-place (CoW rebuild).
    ///
    /// @param instrumentId the instrument identifier
    /// @param subscription the new subscriber snapshot
    public void subscribe(final int instrumentId, final SubscriberSnapshot subscription) {
        Objects.requireNonNull(subscription, "subscription");
        synchronized (writerLock) {
            final SubscriberSnapshot[] existing = snapshot.get(instrumentId);
            final SubscriberSnapshot[] next = upsertSubscription(existing, subscription);
            final Int2ObjectHashMap<SubscriberSnapshot[]> copy = copySnapshot();
            copy.put(instrumentId, next);
            snapshot = copy;
            // T-0117: keep the unique-session view in sync. Add the
            // subscription's session if not already present (no-op when
            // the session already has another subscription).
            uniqueSessionSubscribers = upsertUniqueSession(
                    uniqueSessionSubscribers, subscription);
        }
    }

    // removeBySession returns the array it was given when it removes nothing: identity says so.
    /// Removes the subscription for `(instrumentId, session.targetCompId())`.
    /// No-op if no such subscription exists.
    ///
    /// @param instrumentId the instrument identifier
    /// @param session      the session whose subscription to remove
    @SuppressWarnings("ReferenceEquality")
    public void unsubscribe(final int instrumentId, final Session session) {
        Objects.requireNonNull(session, "session");
        synchronized (writerLock) {
            final SubscriberSnapshot[] existing = snapshot.get(instrumentId);
            if (existing == null || existing.length == 0) {
                return;
            }
            final SubscriberSnapshot[] next = removeBySession(existing, session);
            if (next == existing) {
                return;
            }
            final Int2ObjectHashMap<SubscriberSnapshot[]> copy = copySnapshot();
            if (next.length == 0) {
                copy.remove(instrumentId);
            } else {
                copy.put(instrumentId, next);
            }
            snapshot = copy;
            // T-0117: drop the session from the unique-session view only
            // if it has no remaining subscriptions on any instrument.
            if (!sessionHasAnySubscription(copy, session)) {
                uniqueSessionSubscribers = removeBySession(
                        uniqueSessionSubscribers, session);
            }
        }
    }

    // removeBySession returns the array it was given when it removes nothing: identity says so.
    /// Removes every subscription belonging to the given session across all
    /// instruments. Called on FIX `Logout` or session disconnect.
    ///
    /// @param session the session being removed
    @SuppressWarnings("ReferenceEquality")
    public void removeSession(final Session session) {
        Objects.requireNonNull(session, "session");
        synchronized (writerLock) {
            final Int2ObjectHashMap<SubscriberSnapshot[]> copy = copySnapshot();
            final var iter = copy.entrySet().iterator();
            boolean changed = false;
            while (iter.hasNext()) {
                final var entry = iter.next();
                final SubscriberSnapshot[] arr = entry.getValue();
                final SubscriberSnapshot[] next = removeBySession(arr, session);
                if (next == arr) {
                    continue;
                }
                changed = true;
                if (next.length == 0) {
                    iter.remove();
                } else {
                    entry.setValue(next);
                }
            }
            if (changed) {
                snapshot = copy;
                // T-0117: session is gone — drop from the unique-session view.
                uniqueSessionSubscribers = removeBySession(
                        uniqueSessionSubscribers, session);
            }
        }
    }

    /// Replaces the [SubscriberSnapshot#pluginLocalState()] for the matching
    /// subscription. Returns `true` if a replacement was made.
    ///
    /// @param instrumentId  the instrument identifier
    /// @param session       the subscribing session
    /// @param newState      the new opaque plugin-local state; may be `null`
    /// @return `true` if a subscription was found and replaced
    public boolean replacePluginLocalState(
            final int instrumentId, final Session session, final @Nullable Object newState) {
        Objects.requireNonNull(session, "session");
        synchronized (writerLock) {
            final SubscriberSnapshot[] existing = snapshot.get(instrumentId);
            if (existing == null) {
                return false;
            }
            final int idx = indexOf(existing, session);
            if (idx < 0) {
                return false;
            }
            final SubscriberSnapshot current = existing[idx];
            // T-0034 / ADR-034: carry the subscriber's dialect framing bytes
            // (BeginString + ApplVerID) through the plugin-local-state copy so a
            // FIXT.1.1 subscriber keeps its 8=FIXT.1.1 / 1128 framing after its
            // dialect-extension state is replaced.
            final SubscriberSnapshot replacement = new SubscriberSnapshot(
                    current.session(),
                    current.pluginIndex(),
                    current.stateHolder(),
                    newState,
                    current.mdReqId(),
                    current.subscriptionEpoch(),
                    current.incremental(),
                    current.beginStringPrefixAscii(),
                    current.applVerIdAscii(),
                    current.content());
            final SubscriberSnapshot[] next = existing.clone();
            next[idx] = replacement;
            final Int2ObjectHashMap<SubscriberSnapshot[]> copy = copySnapshot();
            copy.put(instrumentId, next);
            snapshot = copy;
            return true;
        }
    }

    /// Returns the total number of subscriptions across all instruments.
    ///
    /// @return the total subscriber count
    public int totalSubscriptions() {
        int total = 0;
        for (final SubscriberSnapshot[] arr : snapshot.values()) {
            total += arr.length;
        }
        return total;
    }

    private Int2ObjectHashMap<SubscriberSnapshot[]> copySnapshot() {
        final Int2ObjectHashMap<SubscriberSnapshot[]> copy = new Int2ObjectHashMap<>();
        copy.putAll(snapshot);
        return copy;
    }

    /// T-0117: add `subscription` to the per-session dedup array iff its
    /// session is not already represented. Returns the existing array
    /// unchanged when the session already has another subscription
    /// (the snapshot in the dedup view is the first-seen one — we don't
    /// chase the latest pluginIndex / mdReqId since the venue-wide
    /// dispatch path uses only `session` and `pluginIndex`).
    private static SubscriberSnapshot[] upsertUniqueSession(
            final SubscriberSnapshot[] existing, final SubscriberSnapshot subscription) {
        final int idx = indexOf(existing, subscription.session());
        if (idx >= 0) {
            return existing;
        }
        final SubscriberSnapshot[] next = new SubscriberSnapshot[existing.length + 1];
        System.arraycopy(existing, 0, next, 0, existing.length);
        next[existing.length] = subscription;
        return next;
    }

    /// T-0117: returns `true` if the given session still has at least one
    /// subscription anywhere in the supplied snapshot. Used by
    /// `unsubscribe` to decide whether to drop the session from the
    /// unique-session view.
    private static boolean sessionHasAnySubscription(
            final Int2ObjectHashMap<SubscriberSnapshot[]> snap, final Session session) {
        final String target = session.targetCompId();
        for (final SubscriberSnapshot[] arr : snap.values()) {
            for (final SubscriberSnapshot sub : arr) {
                if (target.equals(sub.session().targetCompId())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static SubscriberSnapshot[] upsertSubscription(
            final SubscriberSnapshot @Nullable [] existing,
            final SubscriberSnapshot subscription) {
        if (existing == null || existing.length == 0) {
            return new SubscriberSnapshot[] { subscription };
        }
        final int idx = indexOf(existing, subscription.session());
        if (idx >= 0) {
            final SubscriberSnapshot[] next = existing.clone();
            next[idx] = subscription;
            return next;
        }
        final SubscriberSnapshot[] next = new SubscriberSnapshot[existing.length + 1];
        System.arraycopy(existing, 0, next, 0, existing.length);
        next[existing.length] = subscription;
        return next;
    }

    private static SubscriberSnapshot[] removeBySession(
            final SubscriberSnapshot[] existing, final Session session) {
        final int idx = indexOf(existing, session);
        if (idx < 0) {
            return existing;
        }
        if (existing.length == 1) {
            return EMPTY;
        }
        final SubscriberSnapshot[] next = new SubscriberSnapshot[existing.length - 1];
        System.arraycopy(existing, 0, next, 0, idx);
        System.arraycopy(existing, idx + 1, next, idx, existing.length - idx - 1);
        return next;
    }

    private static int indexOf(final SubscriberSnapshot[] arr, final Session session) {
        final String target = session.targetCompId();
        for (int i = 0; i < arr.length; i++) {
            if (target.equals(arr[i].session().targetCompId())) {
                return i;
            }
        }
        return -1;
    }
}
