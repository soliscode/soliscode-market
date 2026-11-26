/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import org.jspecify.annotations.Nullable;

/// The fair send lock of each outbound publication ([SessionOutboundWriter]), keyed by the
/// publication's identity and held weakly.
///
/// T-0378: a strong key kept every publication the process ever had, and through it its library,
/// its Aeron client and everything they reach: a venue closed in a process that starts another one
/// (the system tests start hundreds in one JVM) stayed in memory whole. A weak key lets a closed
/// library's publication go; its entry is removed when a new one is added.
///
/// A lookup of an existing entry does not allocate: it probes the map with the calling thread's
/// reusable key.
///
/// T-0469: each lock also carries what the publication's sends wait for ([PublicationLock#gate]) and
/// the id of the thread that last polled its library ([PublicationLock#polledBy]), which never waits.
/// Neither keeps the publication: the gate is held weakly, and the thread by its id (a thread keeps
/// its task, which reaches the library, after it ends).
final class PublicationLocks {

    private final ConcurrentHashMap<Key, PublicationLock> locks = new ConcurrentHashMap<>();
    private final ReferenceQueue<Object> cleared = new ReferenceQueue<>();
    private final ThreadLocal<Probe> probes = ThreadLocal.withInitial(Probe::new);

    /// Returns `publication`'s lock, made on its first use.
    ///
    /// @param publication the publication (or the object standing for it)
    /// @return its lock
    PublicationLock lockFor(final Object publication) {
        Probe probe = probes.get();
        probe.set(publication);
        PublicationLock lock;
        try {
            lock = locks.get(probe);
        } finally {
            probe.set(null);
        }
        if (lock != null) {
            return lock;
        }
        expunge();
        return locks.computeIfAbsent(new WeakKey(publication, cleared), key -> new PublicationLock());
    }

    /// Returns the number of locks held, after removing those of publications since collected.
    ///
    /// @return the count
    int size() {
        expunge();
        return locks.size();
    }

    private void expunge() {
        for (Reference<?> ref = cleared.poll(); ref != null; ref = cleared.poll()) {
            locks.remove((WeakKey) ref);
        }
    }

    /// A publication's fair send lock, with what its sends wait for (T-0469).
    static final class PublicationLock extends ReentrantLock {
        private static final long serialVersionUID = 1L;

        /// What a send on the publication waits for before it is made; `null` while the library's
        /// sessions are not gated. Held weakly (its owner keeps it): a gate reaches its library, and
        /// so the publication, which a strong value would keep from being collected with it.
        private transient volatile @Nullable WeakReference<SessionOutboundWriter.SendGate> gate;
        /// The id of the thread that last polled the publication's library (`-1` for none): its sends
        /// never wait, since the gate opens only through its polls. Thread ids are not reused.
        private transient volatile long poller = -1L;

        PublicationLock() {
            super(true);
        }

        SessionOutboundWriter.@Nullable SendGate gate() {
            WeakReference<SessionOutboundWriter.SendGate> ref = gate;
            return ref == null ? null : ref.get();
        }

        void gate(final SessionOutboundWriter.@Nullable SendGate gateArg) {
            this.gate = gateArg == null ? null : new WeakReference<>(gateArg);
        }

        /// Whether the calling thread is the one that last polled the publication's library.
        boolean polledBy(final Thread thread) {
            return poller == thread.threadId();
        }

        void poller(final Thread thread) {
            long id = thread.threadId();
            if (poller != id) {
                poller = id;
            }
        }
    }

    /// A map key: the referent's identity and its identity hash.
    interface Key {
        @Nullable Object referent();
    }

    // ReferenceEquality: identity is intended; a publication is its own key, whatever equals it has.
    /// Whether `other` is `self`, or a key for the same (live) referent.
    @SuppressWarnings("ReferenceEquality")
    private static boolean sameReferent(final Key self, final @Nullable Object other) {
        if (self == other) {
            return true;
        }
        if (!(other instanceof Key key)) {
            return false;
        }
        Object referent = self.referent();
        return referent != null && referent == key.referent();
    }

    /// The key of an entry; once its publication is collected it equals only itself.
    static final class WeakKey extends WeakReference<Object> implements Key {
        private final int hash;

        WeakKey(final Object publication, final ReferenceQueue<Object> queue) {
            super(publication, queue);
            this.hash = System.identityHashCode(publication);
        }

        @Override
        public @Nullable Object referent() {
            return get();
        }

        @Override
        public boolean equals(final @Nullable Object other) {
            return sameReferent(this, other);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    /// The calling thread's lookup key, holding the publication only for the lookup.
    static final class Probe implements Key {
        private @Nullable Object target;
        private int hash;

        void set(final @Nullable Object publication) {
            this.target = publication;
            this.hash = publication == null ? 0 : System.identityHashCode(publication);
        }

        @Override
        public @Nullable Object referent() {
            return target;
        }

        @Override
        public boolean equals(final @Nullable Object other) {
            return sameReferent(this, other);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }
}
