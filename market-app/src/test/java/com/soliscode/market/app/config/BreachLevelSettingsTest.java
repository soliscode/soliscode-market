/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.session.BreachLevel;
import com.soliscode.market.session.BreachLevelList;
import com.soliscode.market.session.BreachLevelLists;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0587 (ADR 059, section 1): the breach levels' settings, their start checks, and the lists they
/// resolve to.
@Tag("unit")
class BreachLevelSettingsTest {

    private static final String P = BreachLevelSettings.PREFIX + ".";
    private static final String VENUE = P + "firm-open-exposure";

    @Test
    @DisplayName("off by default: no list, no level")
    void offByDefault() {
        StandardEnvironment environment = env(Map.of());
        assertThat(errors(environment)).isEmpty();
        assertThat(BreachLevelSettings.resolve(environment).isOff()).isTrue();
    }

    @Test
    @DisplayName("the ADR's example profile, after Eurex, binds and resolves")
    void theExampleProfile() {
        StandardEnvironment environment = env(eurex(VENUE));
        assertThat(errors(environment)).isEmpty();
        BreachLevelLists lists = BreachLevelSettings.resolve(environment);
        BreachLevelList list = lists.listFor(1, BreachLimit.FIRM_OPEN_EXPOSURE);
        assertThat(list.levels()).containsExactly(
                new BreachLevel(80, BreachAction.ALERT, 0L, BreachLevel.Release.AUTO, 75),
                new BreachLevel(90, BreachAction.THROTTLE, TimeUnit.MILLISECONDS.toNanos(500), BreachLevel.Release.AUTO,
                        85),
                new BreachLevel(100, BreachAction.REJECT_NEW, 0L, BreachLevel.Release.OPERATOR, 0),
                new BreachLevel(110, BreachAction.CANCEL_ALL, 0L, BreachLevel.Release.OPERATOR, 0));
        assertThat(lists.listFor(1, BreachLimit.FIRM_RESTING_ORDERS).isEmpty()).isTrue();
        assertThat(BreachLevelSettings.resolve(env(eurex(VENUE))).listFor(1, BreachLimit.FIRM_OPEN_EXPOSURE).digest())
                .as("the same settings, the same digest").isEqualTo(list.digest());
    }

    @Test
    @DisplayName("a firm's list replaces the venue's whole, and an empty one turns that limit's levels off")
    void aFirmsListReplacesTheVenuesAndAnEmptyOneTurnsItOff() {
        Map<String, Object> keys = new HashMap<>(eurex(VENUE));
        keys.put(P + "firms.7.firm-open-exposure[0].at", "120");
        keys.put(P + "firms.7.firm-open-exposure[0].action", "halt");
        keys.put(P + "firms.7.firm-open-exposure[0].release", "operator");
        keys.put(P + "firms.8.firm-open-exposure", "");
        keys.putAll(eurex(P + "firms.9.firm-resting-orders"));
        StandardEnvironment environment = env(keys);
        assertThat(errors(environment)).isEmpty();

        BreachLevelLists lists = BreachLevelSettings.resolve(environment);
        assertThat(lists.listFor(7, BreachLimit.FIRM_OPEN_EXPOSURE).levels())
                .containsExactly(new BreachLevel(120, BreachAction.HALT, 0L, BreachLevel.Release.OPERATOR, 0));
        assertThat(lists.listFor(8, BreachLimit.FIRM_OPEN_EXPOSURE).isEmpty()).as("empty: off for firm 8").isTrue();
        assertThat(lists.listFor(9, BreachLimit.FIRM_OPEN_EXPOSURE).size()).as("the venue's").isEqualTo(4);
        assertThat(lists.listFor(9, BreachLimit.FIRM_RESTING_ORDERS).size()).isEqualTo(4);
        assertThat(lists.listFor(10, BreachLimit.FIRM_OPEN_EXPOSURE).size()).isEqualTo(4);
        assertThat(lists.listFor(7, BreachLimit.FIRM_OPEN_EXPOSURE).digest())
                .isNotEqualTo(lists.listFor(10, BreachLimit.FIRM_OPEN_EXPOSURE).digest());
        assertThat(lists.firmsWithOwnLists()).containsExactlyInAnyOrder(7, 8, 9);
    }

    @ParameterizedTest(name = "{0}={1}: {2}")
    @CsvSource(delimiter = '|', value = {
        "[0].at|0|[0].at is 0",
        "[0].at|1001|[0].at is 1001",
        "[1].at|80|ascending at, each distinct",
        "[1].at|70|ascending at, each distinct",
        "[0].action|panic|[0].action is 'panic'",
        "[0].action|none|[0].action is 'none'",
        "[1].gap|0ms|a throttle's gap must be from 1 ms to 60 s",
        "[1].gap|61s|a throttle's gap must be from 1 ms to 60 s",
        "[0].gap|5ms|[0].gap is set on alert",
        "[0].release|later|[0].release is 'later'",
        "[2].release|auto|auto is allowed on alert and throttle only",
        "[0].release-below|80|with release auto it must be set, from 0 to below at",
        "[0].release-below|-1|with release auto it must be set, from 0 to below at",
        "[2].release-below|90|set with auto only"
    })
    @DisplayName("each fault refuses the start")
    void eachFaultRefusesTheStart(final String key, final String value, final String message) {
        Map<String, Object> keys = new HashMap<>(eurex(VENUE));
        keys.put(VENUE + key, value);
        List<String> errors = errors(env(keys));
        assertThat(errors).anySatisfy(e -> assertThat(e).contains(VENUE).contains(message));
        assertThatThrownBy(() -> BreachLevelSettings.resolve(env(keys))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a missing at, action, gap, release or release-below refuses the start")
    void aMissingValueRefusesTheStart() {
        Map<String, Object> keys = new HashMap<>();
        keys.put(VENUE + "[0].action", "alert");
        keys.put(VENUE + "[1].at", "90");
        keys.put(VENUE + "[1].action", "throttle");
        keys.put(VENUE + "[1].release", "auto");
        List<String> errors = errors(env(keys));
        assertThat(errors).anySatisfy(e -> assertThat(e).contains("[0].at is null"));
        assertThat(errors).anySatisfy(e -> assertThat(e).contains("[0].release is 'null'"));
        assertThat(errors).anySatisfy(e -> assertThat(e).contains("[1].gap is null"));
        assertThat(errors).anySatisfy(e -> assertThat(e).contains("[1].release-below is null"));
        Map<String, Object> noAction = new HashMap<>(eurex(VENUE));
        noAction.remove(VENUE + "[2].action");
        assertThat(errors(env(noAction))).anySatisfy(e -> assertThat(e).contains("[2].action is 'null'"));
    }

    @Test
    @DisplayName("at most eight levels, a firm id positive, and a gap that is not a duration refuses")
    void atMostEightLevelsAndAPositiveFirm() {
        Map<String, Object> keys = new HashMap<>();
        for (int i = 0; i < 9; i++) {
            keys.put(VENUE + "[" + i + "].at", String.valueOf(10 + i * 10));
            keys.put(VENUE + "[" + i + "].action", "alert");
            keys.put(VENUE + "[" + i + "].release", "auto");
            keys.put(VENUE + "[" + i + "].release-below", String.valueOf(5 + i * 10));
        }
        assertThat(errors(env(keys))).anySatisfy(e -> assertThat(e).contains("has 9 levels; at most 8"));

        Map<String, Object> firm = new HashMap<>(eurex(P + "firms.0.firm-resting-orders"));
        assertThat(errors(env(firm))).anySatisfy(e -> assertThat(e).contains("firms.0: a firm id is a positive"));

        Map<String, Object> notDuration = new HashMap<>(eurex(VENUE));
        notDuration.put(VENUE + "[1].gap", "soon");
        assertThat(errors(env(notDuration))).anySatisfy(e -> assertThat(e).contains("cannot be read"));
    }

    @Test
    @DisplayName("a firm list's fault names the firm")
    void aFirmListsFaultNamesTheFirm() {
        Map<String, Object> keys = new HashMap<>(eurex(P + "firms.7.firm-open-exposure"));
        keys.put(P + "firms.7.firm-open-exposure[3].at", "95");
        keys.put(P + "firms.7.firm-resting-orders[0].at", "50");
        keys.put(P + "firms.7.firm-resting-orders[0].action", "halt");
        keys.put(P + "firms.7.firm-resting-orders[0].release", "auto");
        keys.put(P + "firms.7.firm-resting-orders[0].release-below", "40");
        List<String> errors = errors(env(keys));
        assertThat(errors).anySatisfy(e -> assertThat(e).contains("firms.7.firm-open-exposure[3].at is 95"));
        assertThat(errors).anySatisfy(e -> assertThat(e).contains("firms.7.firm-resting-orders[0].release is auto"));
    }

    @Test
    @DisplayName("an action is named in the settings' words")
    void anActionIsNamed() {
        assertThat(BreachLevelSettings.action("reject-new")).isEqualTo(BreachAction.REJECT_NEW);
        assertThat(BreachLevelSettings.action(" Cancel-All ")).isEqualTo(BreachAction.CANCEL_ALL);
        assertThat(BreachLevelSettings.action("none")).isNull();
        assertThat(BreachLevelSettings.action(null)).isNull();
    }

    private static Map<String, Object> eurex(final String list) {
        Map<String, Object> keys = new HashMap<>();
        keys.put(list + "[0].at", "80");
        keys.put(list + "[0].action", "alert");
        keys.put(list + "[0].release", "auto");
        keys.put(list + "[0].release-below", "75");
        keys.put(list + "[1].at", "90");
        keys.put(list + "[1].action", "throttle");
        keys.put(list + "[1].gap", "500ms");
        keys.put(list + "[1].release", "auto");
        keys.put(list + "[1].release-below", "85");
        keys.put(list + "[2].at", "100");
        keys.put(list + "[2].action", "reject-new");
        keys.put(list + "[2].release", "operator");
        keys.put(list + "[3].at", "110");
        keys.put(list + "[3].action", "cancel-all");
        keys.put(list + "[3].release", "operator");
        return keys;
    }

    private static StandardEnvironment env(final Map<String, Object> keys) {
        StandardEnvironment env = new StandardEnvironment();
        env.setConversionService(new ApplicationConversionService());
        env.getPropertySources().addFirst(new MapPropertySource("test", keys));
        return env;
    }

    private static List<String> errors(final StandardEnvironment environment) {
        List<String> errors = new ArrayList<>();
        BreachLevelSettings.validate(environment, errors);
        return errors;
    }
}
