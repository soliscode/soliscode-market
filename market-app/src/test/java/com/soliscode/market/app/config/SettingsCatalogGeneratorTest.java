/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.origin.OriginTrackedValue;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;

import com.soliscode.market.session.RateLimitAction;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0277: the settings catalog the build writes ([SettingsCatalogGenerator], run at
/// `process-classes`) is the one the generator makes from the class path, and its parts: the types,
/// defaults and scopes it gives, and the checks of the list settings' fields file.
@Tag("unit")
class SettingsCatalogGeneratorTest {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    /// A list item's record, for the fields-file checks.
    ///
    /// @param name a string key
    /// @param action an enum key
    /// @param band a nested record
    record Item(String name, RateLimitAction action, Band band) {
    }

    /// A nested record of [Item].
    ///
    /// @param enabled a boolean key
    record Band(boolean enabled) {
    }

    @Test
    @DisplayName("the catalog the build wrote is the one the generator makes from the class path")
    void theBuiltCatalogIsTheGeneratedOne() throws IOException {
        JsonNode built;
        try (InputStream in = Objects.requireNonNull(SettingsCatalogGenerator.class.getClassLoader()
                .getResourceAsStream(SettingsCatalogGenerator.RESOURCE))) {
            built = JSON.readTree(in);
        }
        JsonNode generated = SettingsCatalogGenerator.catalog(built.path("version").asString());
        assertThat(generated).isEqualTo(built);
        assertThat(generated.path("settings").size()).isGreaterThan(100);
    }

    @Test
    @DisplayName("a default is written as a settings file would give it")
    void render() {
        assertThat(SettingsCatalogGenerator.render(Duration.ZERO)).isEqualTo("0s");
        assertThat(SettingsCatalogGenerator.render(Duration.ofHours(2))).isEqualTo("2h");
        assertThat(SettingsCatalogGenerator.render(Duration.ofMinutes(90))).isEqualTo("90m");
        assertThat(SettingsCatalogGenerator.render(Duration.ofSeconds(30))).isEqualTo("30s");
        assertThat(SettingsCatalogGenerator.render(Duration.ofMillis(1500))).isEqualTo("1500ms");
        assertThat(SettingsCatalogGenerator.render(RateLimitAction.QUEUE)).isEqualTo("QUEUE");
        assertThat(SettingsCatalogGenerator.render(List.of(1, Duration.ofSeconds(5), new Band(true))))
                .isEqualTo("[1, 5s, {…}]");
        Map<String, @Nullable Object> fields = new LinkedHashMap<>();
        fields.put("a", 1);
        fields.put("b", null);
        assertThat(SettingsCatalogGenerator.render(fields)).isEqualTo("{a: 1, b: }");
        assertThat(SettingsCatalogGenerator.render(new String[] {"x", "y"})).isEqualTo("[x, y]");
        assertThat(SettingsCatalogGenerator.render(true)).isEqualTo("true");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "java.lang.String|string", "int|integer", "java.lang.Integer|integer", "long|long", "java.lang.Long|long",
        "double|decimal", "java.math.BigDecimal|decimal", "boolean|boolean", "java.lang.Boolean|boolean",
        "java.time.Duration|duration (e.g. 500ms, 30s, 10m, or ISO-8601 PT30S)",
        "java.time.LocalTime|time (HH:mm or HH:mm:ss)", "java.time.LocalDate|date (yyyy-MM-dd)",
        "java.lang.String[]|list of strings", "java.util.List<java.lang.String>|list of string",
        "java.util.Set<java.lang.Integer>|list of integer",
        "java.util.List<com.soliscode.market.app.config.FirmsProperties$Firm>|list of FirmsProperties$Firm",
        "java.util.Map<java.lang.String,java.lang.String>|map",
        "com.soliscode.market.session.RateLimitAction|enum", "java.net.URI|java.net.URI"})
    void typeName(final String type, final String name) {
        assertThat(SettingsCatalogGenerator.typeName(type)).isEqualTo(name);
    }

    @Test
    @DisplayName("a JSON default is read as its value")
    void scalar() {
        assertThat(SettingsCatalogGenerator.scalar(JSON.readTree("true"))).isEqualTo(true);
        assertThat(SettingsCatalogGenerator.scalar(JSON.readTree("12"))).isEqualTo(12L);
        assertThat(SettingsCatalogGenerator.scalar(JSON.readTree("1.5"))).isEqualTo(1.5);
        assertThat(SettingsCatalogGenerator.scalar(JSON.readTree("[\"a\", \"b\"]"))).isEqualTo(List.of("a", "b"));
        assertThat(SettingsCatalogGenerator.scalar(JSON.readTree("null"))).isNull();
        assertThat(SettingsCatalogGenerator.scalar(JSON.readTree("\"x\""))).isEqualTo("x");
    }

    @Test
    @DisplayName("a setting applies where its longest matching prefix says, and nowhere without one")
    void appliesTo() {
        List<String[]> scopes = List.of(new String[] {"market.rfq", "venue"},
                new String[] {"market.rfq.quote-window", "session"});
        assertThat(SettingsCatalogGenerator.appliesTo("market.rfq.quote-window.min-dealers", scopes))
                .isEqualTo("session");
        assertThat(SettingsCatalogGenerator.appliesTo("market.rfq.quote-window", scopes)).isEqualTo("session");
        assertThat(SettingsCatalogGenerator.appliesTo("market.rfq.enabled", scopes)).isEqualTo("venue");
        assertThat(SettingsCatalogGenerator.appliesTo("market.rfqx", scopes)).isEmpty();
    }

    @Test
    @DisplayName("the scope table reads each prefix entry, and nothing from an empty or malformed file")
    void scopes() {
        assertThat(SettingsCatalogGenerator.scopes(null)).isEmpty();
        assertThat(SettingsCatalogGenerator.scopes(Map.of("scopes", "none"))).isEmpty();
        List<Object> entries = new ArrayList<>();
        entries.add("not a map");
        entries.add(Map.of("prefix", "market.rfq", "applies", "venue"));
        List<String[]> scopes = SettingsCatalogGenerator.scopes(Map.of("scopes", entries));
        assertThat(scopes).hasSize(1);
        assertThat(scopes.get(0)).containsExactly("market.rfq", "venue");
    }

    @Test
    @DisplayName("a list setting's fields are typed from its record, with their values, defaults and markings")
    void itemFields() {
        Map<String, ArrayNode> lists = SettingsCatalogGenerator.itemFields(fieldsFile(List.of(
                Map.of("key", "name", "required", true, "description", "the  item's\n name"),
                Map.of("key", "action", "default", "REJECT", "retired", "market.other"),
                Map.of("key", "band.enabled", "values", List.of("true", "false")))));
        ArrayNode fields = lists.get("market.items");
        assertThat(fields).hasSize(3);
        assertThat(fields.get(0).toString()).isEqualTo("{\"key\":\"name\",\"type\":\"string\",\"default\":null,"
                + "\"required\":true,\"description\":\"the item's name\"}");
        assertThat(fields.get(1).toString()).isEqualTo("{\"key\":\"action\",\"type\":\"enum\",\"allowedValues\":"
                + "[\"REJECT\",\"DROP\",\"QUEUE\"],\"default\":\"REJECT\",\"required\":false,\"description\":\"\","
                + "\"deprecated\":\"use market.other\"}");
        assertThat(fields.get(2).toString()).isEqualTo("{\"key\":\"band.enabled\",\"type\":\"enum\",\"allowedValues\":"
                + "[\"true\",\"false\"],\"default\":null,\"required\":false,\"description\":\"\"}");
        assertThat(SettingsCatalogGenerator.itemFields(null)).isEmpty();
        assertThat(SettingsCatalogGenerator.itemFields(Map.of("lists", "none"))).isEmpty();
    }

    @Test
    @DisplayName("the fields file is refused when its record is not one, or when it and the record disagree")
    void itemFieldsRefused() {
        Map<String, Object> notARecord = Map.of("lists", List.of(Map.of("setting", "market.items",
                "record", "java.lang.String", "fields", List.of())));
        assertThatThrownBy(() -> SettingsCatalogGenerator.itemFields(notARecord))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.items's record java.lang.String is not a record on the class path");
        Map<String, Object> unknown = Map.of("lists", List.of(Map.of("setting", "market.items",
                "record", "no.such.Type", "fields", List.of())));
        assertThatThrownBy(() -> SettingsCatalogGenerator.itemFields(unknown))
                .hasMessageContaining("no.such.Type is not a record");
        assertThatThrownBy(() -> SettingsCatalogGenerator.itemFields(fieldsFile(List.of(Map.of("key", "name"),
                Map.of("key", "name")))))
                .hasMessageContaining("market.items lists name twice");
        assertThatThrownBy(() -> SettingsCatalogGenerator.itemFields(fieldsFile(List.of(Map.of("key", "name"),
                Map.of("key", "colour")))))
                .hasMessageContaining("the keys of market.items are not those Item binds. Not listed: "
                        + "[action, band.enabled]; not bound: [colour]");
        Map<String, Object> noFields = Map.of("lists", List.of(Map.of("setting", "market.items",
                "record", Item.class.getName())));
        assertThatThrownBy(() -> SettingsCatalogGenerator.itemFields(noFields))
                .hasMessageContaining("Not listed: [name, action, band.enabled]; not bound: []");
    }

    @Test
    @DisplayName("the records' defaults are those of each record group, skipping the others")
    void recordDefaults() {
        JsonNode metadata = JSON.readTree("{\"groups\": ["
                + "{\"name\": \"market.rate-limit\", \"type\": \"" + RateLimitProperties.class.getName()
                + "\", \"sourceType\": \"" + RateLimitProperties.class.getName() + "\"},"
                + "{\"name\": \"other.block\", \"type\": \"" + RateLimitProperties.class.getName()
                + "\", \"sourceType\": \"x\"},"
                + "{\"name\": \"market.method\", \"type\": \"" + RateLimitProperties.class.getName()
                + "\", \"sourceType\": \"x\", \"sourceMethod\": \"m()\"},"
                + "{\"name\": \"market.nested\", \"type\": \"" + RateLimitProperties.class.getName() + "\"},"
                + "{\"name\": \"market.class\", \"type\": \"java.lang.Object\", \"sourceType\": \"x\"},"
                + "{\"name\": \"market.missing\", \"type\": \"no.such.Type\", \"sourceType\": \"x\"},"
                + "{\"name\": \"market.unbindable\", \"type\": \"" + Unbindable.class.getName()
                + "\", \"sourceType\": \"x\"}]}");
        Map<String, Object> defaults = SettingsCatalogGenerator.defaults(metadata);
        // application.yml sets no market.rate-limit key: the record's only non-null component.
        assertThat(defaults).containsExactly(Map.entry("market.rate-limit.enabled", false));
    }

    /// A record that can't be bound without a setting that has no default.
    ///
    /// @param count a primitive the binder can't make from nothing
    record Unbindable(int count) {
        /// Refuses every value.
        Unbindable {
            throw new IllegalArgumentException("no default");
        }
    }

    @Test
    @DisplayName("application.yml's values are gathered by key, a list's items into the list")
    void yamlValues() {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("other.key", "x");
        source.put("market.a", OriginTrackedValue.of("tracked"));
        source.put("market.b", 3);
        source.put("market.list[1]", "second");
        source.put("market.list[0]", "first");
        source.put("market.items[0].name", "one");
        source.put("market.items[0].size", 1);
        source.put("market.items[1].name", "two");
        List<PropertySource<?>> sources = List.of(new MapPropertySource("yml", source),
                new PropertySource<>("not a map", new Object()) {
                    @Override
                    public @Nullable Object getProperty(final String name) {
                        return null;
                    }
                });
        Map<String, Object> values = SettingsCatalogGenerator.yamlValues(sources);
        Map<String, Object> first = new HashMap<>();
        first.put("name", "one");
        first.put("size", 1);
        assertThat(values).containsOnlyKeys("market.a", "market.b", "market.list", "market.items")
                .containsEntry("market.a", "tracked")
                .containsEntry("market.b", 3)
                .containsEntry("market.list", List.of("first", "second"))
                .containsEntry("market.items", List.of(first, Map.of("name", "two")));
    }

    private static Map<String, Object> fieldsFile(final List<Map<String, Object>> fields) {
        return Map.of("lists", List.of(Map.of("setting", "market.items", "record", Item.class.getName(),
                "fields", fields)));
    }
}
