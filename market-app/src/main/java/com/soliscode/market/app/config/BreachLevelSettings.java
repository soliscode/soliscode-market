/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.session.BreachLevel;
import com.soliscode.market.session.BreachLevelList;
import com.soliscode.market.session.BreachLevelLists;

/// T-0587 (ADR 059, section 1) — the start checks of `market.risk.breach-levels.*`
/// ([BreachLevelsProperties]), and the lists they resolve to. A venue with a fault in them refuses to
/// start ([com.soliscode.market.app.MarketConfigValidator]).
///
/// For each list: at most 8 levels; each `at` set, from 1 to 1,000, ascending and distinct; each
/// `action` one of alert, throttle, reject-new, cancel-all, halt; `gap` set on throttle only, from 1 ms
/// to 60 s; `release` auto (alert and throttle only) or operator; `release-below` set with auto only,
/// from 0 to below `at`; a firm's id positive.
public final class BreachLevelSettings {

    /// The settings' prefix.
    public static final String PREFIX = "market.risk.breach-levels";

    private static final int MAX_AT = 1_000;
    private static final Duration LEAST_GAP = Duration.ofMillis(1);
    private static final Duration MOST_GAP = Duration.ofSeconds(60);

    private BreachLevelSettings() {
    }

    /// The settings as bound.
    ///
    /// @param environment the venue's configuration
    /// @return the settings; empty when none is set
    public static BreachLevelsProperties bind(final Environment environment) {
        return Binder.get(environment).bind(PREFIX, BreachLevelsProperties.class)
                .orElseGet(() -> new BreachLevelsProperties(null, null, null));
    }

    /// Adds a message to `errors` for each fault in the settings.
    ///
    /// @param environment the venue's configuration
    /// @param errors where the messages go
    public static void validate(final Environment environment, final List<String> errors) {
        BreachLevelsProperties settings;
        try {
            settings = bind(environment);
        } catch (final RuntimeException e) { // a value Spring cannot convert (a gap that is not a duration)
            errors.add(PREFIX + " cannot be read: " + e.getMessage());
            return;
        }
        check(settings, errors);
    }

    /// Adds a message to `errors` for each fault in the settings.
    ///
    /// @param settings the settings
    /// @param errors where the messages go
    static void check(final BreachLevelsProperties settings, final List<String> errors) {
        checkList(settings.firmOpenExposure(), PREFIX + ".firm-open-exposure", errors);
        checkList(settings.firmRestingOrders(), PREFIX + ".firm-resting-orders", errors);
        Map<Integer, BreachLevelsProperties.FirmLevels> firms = settings.firms();
        if (firms == null) {
            return;
        }
        for (final Map.Entry<Integer, BreachLevelsProperties.FirmLevels> firm : firms.entrySet()) {
            String where = PREFIX + ".firms." + firm.getKey();
            if (firm.getKey() <= 0) {
                errors.add(where + ": a firm id is a positive integer");
            }
            BreachLevelsProperties.FirmLevels lists = firm.getValue();
            if (lists != null) {
                checkList(lists.firmOpenExposure(), where + ".firm-open-exposure", errors);
                checkList(lists.firmRestingOrders(), where + ".firm-resting-orders", errors);
            }
        }
    }

    /// The lists the settings resolve to.
    ///
    /// @param settings the settings, checked
    /// @return the lists
    /// @throws IllegalStateException if the settings have a fault
    public static BreachLevelLists resolve(final BreachLevelsProperties settings) {
        List<String> errors = new ArrayList<>();
        check(settings, errors);
        if (!errors.isEmpty()) {
            throw new IllegalStateException("Breach levels: " + String.join("; ", errors));
        }
        Map<BreachLimit, BreachLevelList> venue = new EnumMap<>(BreachLimit.class);
        put(venue, BreachLimit.FIRM_OPEN_EXPOSURE, settings.firmOpenExposure());
        put(venue, BreachLimit.FIRM_RESTING_ORDERS, settings.firmRestingOrders());
        Map<Integer, Map<BreachLimit, BreachLevelList>> firms = new HashMap<>();
        Map<Integer, BreachLevelsProperties.FirmLevels> own = settings.firms();
        if (own != null) {
            for (final Map.Entry<Integer, BreachLevelsProperties.FirmLevels> firm : own.entrySet()) {
                Map<BreachLimit, BreachLevelList> lists = new EnumMap<>(BreachLimit.class);
                BreachLevelsProperties.FirmLevels levels = firm.getValue();
                if (levels != null) {
                    put(lists, BreachLimit.FIRM_OPEN_EXPOSURE, levels.firmOpenExposure());
                    put(lists, BreachLimit.FIRM_RESTING_ORDERS, levels.firmRestingOrders());
                }
                if (!lists.isEmpty()) {
                    firms.put(firm.getKey(), lists);
                }
            }
        }
        return new BreachLevelLists(venue, firms);
    }

    /// The lists in a venue's configuration.
    ///
    /// @param environment the venue's configuration
    /// @return the lists
    /// @throws IllegalStateException if the settings have a fault
    public static BreachLevelLists resolve(final Environment environment) {
        return resolve(bind(environment));
    }

    private static void put(final Map<BreachLimit, BreachLevelList> into, final BreachLimit limit,
            final @Nullable List<BreachLevelsProperties.Level> levels) {
        if (levels == null) {
            return; // not set: the venue's list (or none) applies
        }
        List<BreachLevel> resolved = new ArrayList<>(levels.size());
        for (final BreachLevelsProperties.Level level : levels) {
            resolved.add(level(level));
        }
        into.put(limit, new BreachLevelList(resolved));
    }

    private static BreachLevel level(final BreachLevelsProperties.Level level) {
        BreachAction action = action(level.action());
        BreachLevel.Release release = release(level.release());
        Duration gap = level.gap();
        Integer at = level.at();
        Integer below = level.releaseBelow();
        if (action == null || release == null || at == null) {
            throw new IllegalStateException("a breach level that the start checks passed is incomplete: " + level);
        }
        return new BreachLevel(at, action, gap == null ? 0L : gap.toNanos(), release, below == null ? 0 : below);
    }

    private static void checkList(final @Nullable List<BreachLevelsProperties.Level> levels, final String where,
            final List<String> errors) {
        if (levels == null) {
            return;
        }
        if (levels.size() > BreachLevelList.MAX_LEVELS) {
            errors.add(where + " has " + levels.size() + " levels; at most " + BreachLevelList.MAX_LEVELS);
        }
        int previous = 0;
        for (int i = 0; i < levels.size(); i++) {
            BreachLevelsProperties.Level level = levels.get(i);
            String at = where + "[" + i + "]";
            if (level == null) {
                errors.add(at + " is empty");
                continue;
            }
            Integer threshold = level.at();
            if (threshold == null || threshold < 1 || threshold > MAX_AT) {
                errors.add(at + ".at is " + threshold + "; it must be from 1 to " + MAX_AT);
            } else {
                if (threshold <= previous) {
                    errors.add(at + ".at is " + threshold + "; the levels are in ascending at, each distinct (the "
                            + "one before is " + previous + ")");
                }
                previous = threshold;
            }
            checkLevel(level, at, threshold, errors);
        }
    }

    private static void checkLevel(final BreachLevelsProperties.Level level, final String at,
            final @Nullable Integer threshold, final List<String> errors) {
        BreachAction action = action(level.action());
        if (action == null) {
            errors.add(at + ".action is '" + level.action() + "'; it must be alert, throttle, reject-new, cancel-all "
                    + "or halt");
        }
        Duration gap = level.gap();
        if (action == BreachAction.THROTTLE) {
            if (gap == null || gap.compareTo(LEAST_GAP) < 0 || gap.compareTo(MOST_GAP) > 0) {
                errors.add(at + ".gap is " + gap + "; a throttle's gap must be from 1 ms to 60 s");
            }
        } else if (gap != null) {
            errors.add(at + ".gap is set on " + level.action() + "; it is set on throttle only");
        }
        checkRelease(level, at, threshold, action, errors);
    }

    private static void checkRelease(final BreachLevelsProperties.Level level, final String at,
            final @Nullable Integer threshold, final @Nullable BreachAction action, final List<String> errors) {
        BreachLevel.Release release = release(level.release());
        Integer below = level.releaseBelow();
        if (release == null) {
            errors.add(at + ".release is '" + level.release() + "'; it must be auto or operator");
        } else if (release == BreachLevel.Release.AUTO) {
            if (action != null && action != BreachAction.ALERT && action != BreachAction.THROTTLE) {
                errors.add(at + ".release is auto on " + level.action() + "; auto is allowed on alert and throttle "
                        + "only");
            }
            if (below == null || below < 0 || (threshold != null && below >= threshold)) {
                errors.add(at + ".release-below is " + below + "; with release auto it must be set, from 0 to below "
                        + "at (" + threshold + ")");
            }
        } else if (below != null) {
            errors.add(at + ".release-below is set with release operator; it is set with auto only");
        }
    }

    /// An action as the settings name it.
    ///
    /// @param name the name, or `null`
    /// @return the action, or `null` if it names none (or `none`)
    static @Nullable BreachAction action(final @Nullable String name) {
        if (name == null) {
            return null;
        }
        String normalised = name.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        for (final BreachAction action : BreachAction.values()) {
            if (action != BreachAction.NONE && action.name().equals(normalised)) {
                return action;
            }
        }
        return null;
    }

    private static BreachLevel.@Nullable Release release(final @Nullable String name) {
        if (name == null) {
            return null;
        }
        String normalised = name.trim().toUpperCase(Locale.ROOT);
        for (final BreachLevel.Release release : BreachLevel.Release.values()) {
            if (release.name().equals(normalised)) {
                return release;
            }
        }
        return null;
    }
}
