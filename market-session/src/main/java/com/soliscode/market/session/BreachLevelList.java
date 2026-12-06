/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.List;

import com.soliscode.market.api.BreachAction;

/// T-0587 (ADR 059, sections 1 and 2) — the resolved list of breach levels of one limit for one
/// firm, in ascending `at`, with its digest: the bits of a `BREACH_LEVEL` index this list, and the
/// command carries the digest so that a decider with another list does not read them by its own.
///
/// Immutable.
public final class BreachLevelList {

    /// The most levels in a list.
    public static final int MAX_LEVELS = 8;
    /// The list with no level: the limit has no levels, its digest 0.
    public static final BreachLevelList EMPTY = new BreachLevelList(List.of());

    private static final long FNV_OFFSET = 0xCBF2_9CE4_8422_2325L;
    private static final long FNV_PRIME = 0x0000_0100_0000_01B3L;

    private final List<BreachLevel> levels;
    private final long digest;

    /// Creates a list. The start checks have passed it: at most [#MAX_LEVELS], in ascending `at`.
    ///
    /// @param levelsArg the levels
    /// @throws IllegalArgumentException with more than [#MAX_LEVELS] levels
    public BreachLevelList(final List<BreachLevel> levelsArg) {
        if (levelsArg.size() > MAX_LEVELS) {
            throw new IllegalArgumentException(levelsArg.size() + " breach levels; at most " + MAX_LEVELS);
        }
        this.levels = List.copyOf(levelsArg);
        this.digest = digest(levels);
    }

    /// The levels, in ascending `at`.
    ///
    /// @return the levels
    public List<BreachLevel> levels() {
        return levels;
    }

    /// Whether the list has no level.
    ///
    /// @return `true` when empty
    public boolean isEmpty() {
        return levels.isEmpty();
    }

    /// The level with a bit's index.
    ///
    /// @param index the index, from 0
    /// @return the level
    public BreachLevel level(final int index) {
        return levels.get(index);
    }

    /// The number of levels.
    ///
    /// @return the size
    public int size() {
        return levels.size();
    }

    /// The list's digest: a stable 64-bit hash (FNV-1a) of a canonical text of its levels, the same
    /// on every process and start for the same list; 0 for the empty list.
    ///
    /// @return the digest
    public long digest() {
        return digest;
    }

    /// The strongest action among the levels whose bits are set.
    ///
    /// @param bits the bit set
    /// @return the action; [BreachAction#NONE] with none set
    public BreachAction actionOf(final long bits) {
        BreachAction strongest = BreachAction.NONE;
        for (int i = 0; i < levels.size(); i++) {
            BreachAction action = levels.get(i).action();
            if ((bits & 1L << i) != 0L && action.wireValue() > strongest.wireValue()) {
                strongest = action;
            }
        }
        return strongest;
    }

    /// The largest gap among the `throttle` levels whose bits are set.
    ///
    /// @param bits the bit set
    /// @return the gap in nanoseconds; 0 with none
    public long gapOf(final long bits) {
        long gap = 0L;
        for (int i = 0; i < levels.size(); i++) {
            BreachLevel level = levels.get(i);
            if ((bits & 1L << i) != 0L && level.action() == BreachAction.THROTTLE) {
                gap = Math.max(gap, level.gapNanos());
            }
        }
        return gap;
    }

    /// The bits of the `operator` levels.
    ///
    /// @return the mask
    public long operatorMask() {
        long mask = 0L;
        for (int i = 0; i < levels.size(); i++) {
            if (levels.get(i).release() == BreachLevel.Release.OPERATOR) {
                mask |= 1L << i;
            }
        }
        return mask;
    }

    /// The digest of a list of levels.
    ///
    /// @param levels the levels
    /// @return the digest; 0 for none
    static long digest(final List<BreachLevel> levels) {
        if (levels.isEmpty()) {
            return 0L;
        }
        StringBuilder text = new StringBuilder("breach-levels/1");
        for (final BreachLevel level : levels) {
            text.append(';').append(level.at()).append(',').append(level.action().name()).append(',')
                    .append(level.gapNanos()).append(',').append(level.release().name()).append(',')
                    .append(level.releaseBelow());
        }
        long hash = FNV_OFFSET;
        for (final byte b : text.toString().getBytes(StandardCharsets.UTF_8)) {
            hash ^= b & 0xFFL;
            hash *= FNV_PRIME;
        }
        return hash == 0L ? 1L : hash; // 0 is the empty list's
    }

    @Override
    public boolean equals(final Object other) {
        return other instanceof BreachLevelList list && list.levels.equals(levels);
    }

    @Override
    public int hashCode() {
        return levels.hashCode();
    }

    @Override
    public String toString() {
        return levels.toString();
    }
}
