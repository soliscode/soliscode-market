/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.origin.OriginTrackedValue;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.yaml.snakeyaml.Yaml;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.features.FeatureCategory;
import com.soliscode.market.matching.CollarKeys;
import com.soliscode.market.session.RateLimitKeys;
import com.soliscode.market.session.RiskKeys;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/// T-0277 — Writes the catalog of every setting the venue reads, `market-settings.json`, with
/// each setting's type and allowed values, default, description, where it applies and whether it
/// can be changed at runtime; and the same as a Markdown page.
///
/// Run at build time ([SettingsCatalogMain], in the `process-classes` phase of `market-app`), from
/// what the build has made:
///
/// - Spring's configuration processor output, `META-INF/spring-configuration-metadata.json`:
///   the settings of the `@ConfigurationProperties` records, described from their Javadoc, and
///   the keys read directly in code, from `META-INF/additional-spring-configuration-metadata.json`;
/// - the defaults: a default stated in the additional metadata (one the code that reads the setting
///   applies) first; else the records bound against the venue's own `application.yml` alone, which
///   is what a venue gets for a setting its settings file leaves out (the processor cannot see a
///   default a record's constructor fills in);
/// - `META-INF/market-settings-scope.yml`: where each group of settings applies;
/// - the keys that can be changed at runtime (Feature 031's `ConfigKey`s);
/// - `META-INF/market-settings-fields.yml`: the keys each item of a list setting may set
///   (`market.instruments`), given in that setting's `fields` (T-0354). Their types come from the
///   record each item binds to, and the build fails when the file and the record disagree.
///
/// `SettingsCatalogTest` checks that every key the venue reads is in the catalog.
public final class SettingsCatalogGenerator {

    /// The catalog's resource name, in the venue's jar.
    public static final String RESOURCE = "META-INF/market-settings.json";

    private static final String METADATA = "META-INF/spring-configuration-metadata.json";
    private static final String ADDITIONAL = "META-INF/additional-spring-configuration-metadata.json";
    private static final String SCOPE = "META-INF/market-settings-scope.yml";
    private static final String FIELDS = "META-INF/market-settings-fields.yml";
    private static final String DEFAULTS = "application.yml";
    private static final String PREFIX = "market.";
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    /// The catalog's names of the plain types.
    private static final Map<String, String> TYPE_NAMES = Map.ofEntries(
            Map.entry("java.lang.String", "string"),
            Map.entry("java.lang.Integer", "integer"), Map.entry("int", "integer"),
            Map.entry("java.lang.Long", "long"), Map.entry("long", "long"),
            Map.entry("java.lang.Double", "decimal"), Map.entry("double", "decimal"),
            Map.entry("java.math.BigDecimal", "decimal"),
            Map.entry("java.lang.Boolean", "boolean"), Map.entry("boolean", "boolean"),
            Map.entry("java.time.Duration", "duration (e.g. 500ms, 30s, 10m, or ISO-8601 PT30S)"),
            // T-0439: the binary order-entry acceptor's sizes.
            Map.entry("org.springframework.util.unit.DataSize", "data size (e.g. 512KB, 4MB, 1GB)"),
            Map.entry("java.time.LocalTime", "time (HH:mm or HH:mm:ss)"),
            Map.entry("java.time.LocalDate", "date (yyyy-MM-dd)"),
            Map.entry("java.lang.String[]", "list of strings"));

    private SettingsCatalogGenerator() {
    }

    /// Writes the catalog and its Markdown page.
    ///
    /// @param json the catalog file to write
    /// @param markdown the Markdown file to write
    /// @param version the venue's version
    /// @throws IOException if a file cannot be read or written
    static void write(final Path json, final Path markdown, final String version) throws IOException {
        ObjectNode catalog = catalog(version);
        Files.createDirectories(Objects.requireNonNull(json.toAbsolutePath().getParent()));
        Files.writeString(json, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(catalog) + "\n");
        Files.createDirectories(Objects.requireNonNull(markdown.toAbsolutePath().getParent()));
        Files.writeString(markdown, markdown(catalog));
    }

    /// Builds the catalog from the class path.
    ///
    /// @param version the venue's version
    /// @return the catalog
    static ObjectNode catalog(final String version) {
        JsonNode metadata = JSON.readTree(resource(METADATA));
        Sources sources = new Sources(statedDefaults(), defaults(metadata), yamlValues(yamlSources()), scopes(),
                runtimeKeys(), itemFields());

        Map<String, ObjectNode> settings = new TreeMap<>();
        for (final JsonNode property : merged(metadata)) {
            String key = property.path("name").asString();
            if (key.startsWith(PREFIX)) {
                settings.put(key, setting(key, property, sources));
            }
        }
        for (final String list : sources.itemFields().keySet()) {
            if (!settings.containsKey(list)) {
                throw new IllegalStateException(FIELDS + " lists the keys of " + list + ", which is not a setting");
            }
        }

        ObjectNode catalog = JSON.createObjectNode();
        catalog.put("venue", "market");
        catalog.put("version", version);
        catalog.put("format", 1);
        ArrayNode list = catalog.putArray("settings");
        settings.values().forEach(list::add);
        return catalog;
    }

    /// One setting's entry in the catalog.
    private static ObjectNode setting(final String key, final JsonNode property, final Sources sources) {
        ObjectNode setting = JSON.createObjectNode();
        setting.put("key", key);
        String type = property.path("type").asString("java.lang.String");
        setting.put("type", typeName(type));
        ArrayNode allowed = allowedValues(type);
        if (allowed != null) {
            setting.set("allowedValues", allowed);
        }
        Object value = defaultOf(key, property, sources);
        if (value != null) {
            setting.put("default", render(value));
        } else {
            setting.putNull("default");
        }
        setting.put("description", oneLine(property.path("description").asString("")));
        setting.put("appliesTo", appliesTo(key, sources.scopes()));
        setting.put("runtimeChangeable", sources.runtime().contains(key));
        JsonNode deprecation = property.path("deprecation");
        if (!deprecation.isMissingNode()) {
            String replacement = deprecation.path("replacement").asString("");
            setting.put("deprecated", replacement.isEmpty() ? oneLine(deprecation.path("reason").asString("yes"))
                    : "use " + replacement);
        }
        ArrayNode fields = sources.itemFields().get(key);
        if (fields != null) {
            setting.set("fields", fields);
        }
        return setting;
    }

    /// A setting's default: one stated in the additional metadata (one the reading code applies) comes
    /// first; then the record's value bound against application.yml; then application.yml itself; then
    /// the processor's default of a setting that is not a record's.
    private static @Nullable Object defaultOf(final String key, final JsonNode property, final Sources sources) {
        Object value = sources.stated().containsKey(key) ? sources.stated().get(key)
                : sources.defaults().containsKey(key) ? sources.defaults().get(key) : sources.yamlValues().get(key);
        if (value == null && property.has("defaultValue") && !isRecordSetting(property)) {
            value = scalar(property.get("defaultValue"));
        }
        return value;
    }

    /// The keys of the settings that can be changed at runtime, with the venue's `market.` prefix.
    ///
    /// @return the keys
    static Set<String> runtimeKeys() {
        Set<String> names = new TreeSet<>();
        for (final Field field : RiskKeys.class.getFields()) {
            if (Modifier.isStatic(field.getModifiers()) && ConfigKey.class.isAssignableFrom(field.getType())) {
                try {
                    names.add(((ConfigKey<?>) Objects.requireNonNull(field.get(null))).name());
                } catch (final IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        for (final Class<?> keys : List.of(RateLimitKeys.class, CollarKeys.class)) {
            for (final Field field : keys.getFields()) {
                if (Modifier.isStatic(field.getModifiers()) && field.getType() == String.class
                        && field.getName().endsWith("_NAME")) {
                    try {
                        names.add((String) Objects.requireNonNull(field.get(null)));
                    } catch (final IllegalAccessException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        }
        for (final FeatureCategory category : FeatureCategory.values()) {
            names.add("features." + FeatureCatalogKeys.yamlKey(category));
        }
        Set<String> keys = new TreeSet<>();
        for (final String name : names) {
            keys.add(PREFIX + name);
        }
        return keys;
    }

    /// The processor's properties with the additional metadata laid over them. The processor merges
    /// the additional file itself, but only when it runs, which an incremental build skips when no
    /// source changed; merging here keeps the catalog current with the file whatever the build did.
    private static List<JsonNode> merged(final JsonNode metadata) {
        Map<String, ObjectNode> byName = new LinkedHashMap<>();
        for (final JsonNode property : metadata.path("properties")) {
            byName.put(property.path("name").asString(), (ObjectNode) property.deepCopy());
        }
        for (final JsonNode extra : JSON.readTree(resource(ADDITIONAL)).path("properties")) {
            String name = extra.path("name").asString();
            ObjectNode property = byName.computeIfAbsent(name, n -> JSON.createObjectNode().put("name", n));
            for (final String field : List.of("type", "description", "defaultValue", "deprecation")) {
                if (extra.has(field)) {
                    property.set(field, extra.get(field));
                }
            }
        }
        return new ArrayList<>(byName.values());
    }

    /// The defaults stated in the additional metadata: for the keys read directly, and for record
    /// settings whose reading code applies a default the record does not hold.
    private static Map<String, Object> statedDefaults() {
        Map<String, Object> stated = new TreeMap<>();
        for (final JsonNode property : JSON.readTree(resource(ADDITIONAL)).path("properties")) {
            if (property.has("defaultValue")) {
                Object value = scalar(property.get("defaultValue"));
                if (value != null) {
                    stated.put(property.path("name").asString(), value);
                }
            }
        }
        return stated;
    }

    /// The defaults of the records' settings: each record bound against `application.yml`.
    ///
    /// @param metadata the configuration processor's metadata
    /// @return the defaults by key
    static Map<String, Object> defaults(final JsonNode metadata) {
        Binder binder = new Binder(ConfigurationPropertySources.from(yamlSources()));
        Map<String, Object> defaults = new TreeMap<>();
        for (final JsonNode group : metadata.path("groups")) {
            String name = group.path("name").asString();
            if (!name.startsWith(PREFIX) || group.has("sourceMethod") || !group.has("sourceType")) {
                continue;
            }
            Class<?> type = load(group.path("type").asString());
            if (type == null || !type.isRecord()) {
                continue;
            }
            Object bound;
            try {
                bound = binder.bindOrCreate(name, Bindable.of(type));
            } catch (final RuntimeException e) {
                continue; // it cannot be made without settings that have no default
            }
            flatten(name, bound, defaults);
        }
        return defaults;
    }

    private static void flatten(final String prefix, final Object value, final Map<String, Object> into) {
        for (final RecordComponent component : value.getClass().getRecordComponents()) {
            Object child;
            try {
                child = component.getAccessor().invoke(value);
            } catch (final IllegalAccessException | InvocationTargetException e) {
                continue;
            }
            if (child == null) {
                continue;
            }
            String key = prefix + "." + kebab(component.getName());
            if (child.getClass().isRecord()) {
                flatten(key, child, into);
            } else {
                into.put(key, child);
            }
        }
    }

    /// The `market.` values of the property sources, a list's items gathered into the list's value.
    ///
    /// @param sources `application.yml`, as Spring loads it
    /// @return the values by key
    static Map<String, Object> yamlValues(final List<PropertySource<?>> sources) {
        Map<String, Object> values = new TreeMap<>();
        for (final PropertySource<?> source : sources) {
            if (source.getSource() instanceof Map<?, ?> map) {
                for (final Map.Entry<?, ?> entry : map.entrySet()) {
                    yamlValue(values, String.valueOf(entry.getKey()), entry.getValue());
                }
            }
        }
        return values;
    }

    private static void yamlValue(final Map<String, Object> values, final String key, final @Nullable Object v) {
        if (!key.startsWith(PREFIX)) {
            return;
        }
        Object value = v instanceof OriginTrackedValue o ? o.getValue() : v;
        int bracket = key.indexOf('[');
        if (bracket < 0) {
            values.put(key, value);
        } else {
            // A list (of values or of objects), as `application.yml` gives it.
            listItem(values, key, bracket, value);
        }
    }

    /// Adds `key` (`list[i]` or `list[i].field`) of a list in `application.yml` to the list's value:
    /// a list of values, or of maps from field to value.
    @SuppressWarnings("unchecked")
    private static void listItem(final Map<String, Object> values, final String key, final int bracket,
            final @Nullable Object value) {
        String list = key.substring(0, bracket);
        int close = key.indexOf(']', bracket);
        int index = Integer.parseInt(key.substring(bracket + 1, close));
        Object existing = values.get(list);
        List<Object> items = existing instanceof List<?> l ? (List<Object>) l : new ArrayList<>();
        values.put(list, items);
        while (items.size() <= index) {
            items.add(null);
        }
        String field = close + 2 <= key.length() ? key.substring(close + 2) : "";
        if (field.isEmpty()) {
            items.set(index, value);
            return;
        }
        Object item = items.get(index);
        Map<String, Object> fields = item instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
        fields.put(field, value);
        items.set(index, fields);
    }

    private static List<PropertySource<?>> yamlSources() {
        try {
            return new YamlPropertySourceLoader().load(DEFAULTS, new ClassPathResource(DEFAULTS));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// The scope table: `[prefix, appliesTo]` pairs.
    private static List<String[]> scopes() {
        return scopes(new Yaml().load(new String(resource(SCOPE), StandardCharsets.UTF_8)));
    }

    /// The scope table, from the scope file as YAML loads it.
    ///
    /// @param root the file's content, or null when it is empty
    /// @return `[prefix, appliesTo]` pairs
    static List<String[]> scopes(final @Nullable Map<String, Object> root) {
        List<String[]> scopes = new ArrayList<>();
        Object entries = root == null ? null : root.get("scopes");
        if (entries instanceof List<?> list) {
            for (final Object entry : list) {
                if (entry instanceof Map<?, ?> map) {
                    scopes.add(new String[] {String.valueOf(map.get("prefix")), String.valueOf(map.get("applies"))});
                }
            }
        }
        return scopes;
    }

    /// T-0354 — the keys each item of a list setting may set, by the list's key: each with its type
    /// (and allowed values), its default, whether it is required, and its description.
    ///
    /// @return the fields of each list setting
    /// @throws IllegalStateException if the fields file and the record an item binds to do not name
    ///         the same keys
    static Map<String, ArrayNode> itemFields() {
        return itemFields(new Yaml().load(new String(resource(FIELDS), StandardCharsets.UTF_8)));
    }

    /// The fields of each list setting, from the fields file as YAML loads it.
    ///
    /// @param root the file's content, or null when it is empty
    /// @return the fields of each list setting
    /// @throws IllegalStateException if the file and the record an item binds to do not name the same keys
    static Map<String, ArrayNode> itemFields(final @Nullable Map<String, Object> root) {
        Map<String, ArrayNode> lists = new TreeMap<>();
        Object entries = root == null ? null : root.get("lists");
        if (entries instanceof List<?> list) {
            for (final Object entry : list) {
                Map<?, ?> map = (Map<?, ?>) entry;
                String setting = String.valueOf(map.get("setting"));
                lists.put(setting, listFields(setting, map));
            }
        }
        return lists;
    }

    /// The fields of one list setting, checked against the keys its record binds.
    private static ArrayNode listFields(final String setting, final Map<?, ?> map) {
        String recordName = String.valueOf(map.get("record"));
        Class<?> record = load(recordName);
        if (record == null || !record.isRecord()) {
            throw new IllegalStateException(FIELDS + ": " + setting + "'s record " + recordName
                    + " is not a record on the class path");
        }
        Map<String, String> bound = new LinkedHashMap<>();
        itemKeys(record, "", bound);
        ArrayNode fields = JSON.createArrayNode();
        List<String> unknown = new ArrayList<>();
        Set<String> listed = new TreeSet<>();
        Object declared = map.get("fields");
        for (final Object f : declared instanceof List<?> l ? l : List.of()) {
            Map<?, ?> field = (Map<?, ?>) f;
            String key = String.valueOf(field.get("key"));
            String type = bound.get(key);
            if (type == null) {
                unknown.add(key);
                continue;
            }
            if (!listed.add(key)) {
                throw new IllegalStateException(FIELDS + ": " + setting + " lists " + key + " twice");
            }
            fields.add(field(key, type, field));
        }
        List<String> missing = new ArrayList<>(bound.keySet());
        missing.removeAll(listed);
        if (!missing.isEmpty() || !unknown.isEmpty()) {
            throw new IllegalStateException(FIELDS + ": the keys of " + setting + " are not those "
                    + record.getSimpleName() + " binds. Not listed: " + missing + "; not bound: " + unknown);
        }
        return fields;
    }

    private static ObjectNode field(final String key, final String type, final Map<?, ?> declared) {
        ObjectNode field = JSON.createObjectNode();
        field.put("key", key);
        ArrayNode allowed = allowedValues(type);
        if (declared.get("values") instanceof List<?> values) {
            allowed = JSON.createArrayNode();
            for (final Object value : values) {
                allowed.add(String.valueOf(value));
            }
        }
        field.put("type", allowed != null ? "enum" : typeName(type));
        if (allowed != null) {
            field.set("allowedValues", allowed);
        }
        Object def = declared.get("default");
        if (def != null) {
            field.put("default", String.valueOf(def));
        } else {
            field.putNull("default");
        }
        field.put("required", Boolean.TRUE.equals(declared.get("required")));
        field.put("description", oneLine(String.valueOf(Objects.requireNonNullElse(declared.get("description"), ""))));
        Object retired = declared.get("retired");
        if (retired != null) {
            field.put("deprecated", "use " + retired);
        }
        return field;
    }

    /// The keys a record binds, a nested record's under its own key (`price-band.enabled`), with
    /// each key's Java type.
    private static void itemKeys(final Class<?> record, final String prefix, final Map<String, String> into) {
        for (final RecordComponent component : record.getRecordComponents()) {
            String key = prefix + kebab(component.getName());
            if (component.getType().isRecord()) {
                itemKeys(component.getType(), key + ".", into);
            } else {
                into.put(key, component.getGenericType().getTypeName());
            }
        }
    }

    /// Where a setting applies: the scope of its longest matching prefix, or `""` if none.
    ///
    /// @param key the setting
    /// @param scopes the scope table
    /// @return the scope
    static String appliesTo(final String key, final List<String[]> scopes) {
        String best = "";
        int bestLength = -1;
        for (final String[] scope : scopes) {
            String prefix = scope[0];
            boolean matches = key.equals(prefix) || key.startsWith(prefix + ".");
            if (matches && prefix.length() > bestLength) {
                best = scope[1];
                bestLength = prefix.length();
            }
        }
        return best;
    }

    private static boolean isRecordSetting(final JsonNode property) {
        Class<?> source = load(property.path("sourceType").asString(""));
        return source != null && source.isRecord();
    }

    private static @Nullable ArrayNode allowedValues(final String type) {
        Class<?> cls = load(type);
        if (cls == null || !cls.isEnum()) {
            return null;
        }
        ArrayNode values = JSON.createArrayNode();
        for (final Object constant : Objects.requireNonNull(cls.getEnumConstants())) {
            values.add(((Enum<?>) constant).name());
        }
        return values;
    }

    /// A setting's type as the catalog names it.
    ///
    /// @param type the Java type
    /// @return the name
    static String typeName(final String type) {
        Class<?> cls = load(type);
        if (cls != null && cls.isEnum()) {
            return "enum";
        }
        String named = TYPE_NAMES.get(type);
        if (named != null) {
            return named;
        }
        return type.startsWith("java.util.List<") || type.startsWith("java.util.Set<")
                ? "list of " + elementName(type)
                : type.startsWith("java.util.Map<") ? "map" : type;
    }

    private static String elementName(final String type) {
        String element = type.substring(type.indexOf('<') + 1, type.lastIndexOf('>'));
        String name = typeName(element);
        return name.equals(element) ? element.substring(element.lastIndexOf('.') + 1) : name;
    }

    /// A JSON default as a value.
    ///
    /// @param node the default
    /// @return the value, null for a JSON null
    static @Nullable Object scalar(final JsonNode node) {
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        if (node.isNumber()) {
            return node.asDouble();
        }
        if (node.isArray()) {
            List<String> values = new ArrayList<>();
            node.forEach(v -> values.add(v.asString()));
            return values;
        }
        return node.isNull() ? null : node.asString();
    }

    /// A default as it would be written in a settings file.
    ///
    /// @param value the default
    /// @return its text
    static String render(final Object value) {
        if (value instanceof Duration d) {
            return duration(d);
        }
        if (value instanceof Enum<?> e) {
            return e.name();
        }
        if (value instanceof Collection<?> c) {
            List<String> items = new ArrayList<>();
            for (final Object item : c) {
                items.add(item != null && item.getClass().isRecord() ? "{…}" : render(Objects.requireNonNull(item)));
            }
            return "[" + String.join(", ", items) + "]";
        }
        if (value instanceof Map<?, ?> m) {
            List<String> fields = new ArrayList<>();
            for (final Map.Entry<?, ?> e : m.entrySet()) {
                fields.add(e.getKey() + ": " + (e.getValue() == null ? "" : render(e.getValue())));
            }
            return "{" + String.join(", ", fields) + "}";
        }
        if (value instanceof Object[] array) {
            return render(List.of(array));
        }
        return String.valueOf(value);
    }

    private static String duration(final Duration d) {
        if (d.isZero()) {
            return "0s";
        }
        long millis = d.toMillis();
        if (millis % 3_600_000L == 0) {
            return millis / 3_600_000L + "h";
        }
        if (millis % 60_000L == 0) {
            return millis / 60_000L + "m";
        }
        if (millis % 1_000L == 0) {
            return millis / 1_000L + "s";
        }
        return millis + "ms";
    }

    /// The catalog as a Markdown page, grouped by the settings' second key segment.
    ///
    /// @param catalog the catalog
    /// @return the page
    static String markdown(final JsonNode catalog) {
        StringBuilder out = new StringBuilder();
        out.append("# Venue settings\n\n")
                .append("<!-- Generated by SettingsCatalogGenerator (T-0277) from the code: do not edit by hand. ")
                .append("Regenerate with `mvn -pl market-app process-classes` and copy ")
                .append("market-app/target/market-settings.md here; SettingsCatalogTest checks it. -->\n\n")
                .append("Every setting the venue reads, with its type, default, and where it applies. ")
                .append("The same list is in each release as `market-settings.json`: in the venue's jar (`")
                .append(RESOURCE).append("`) and as the Maven artifact ")
                .append("`com.soliscode:market-app:<version>:json:settings`. ")
                .append("A default of \"—\" means the setting has none: it must be given wherever it applies. ")
                .append("\"Runtime\" settings can be changed while the venue runs, through the admin API ")
                .append("(Feature 031).\n");
        Map<String, List<JsonNode>> sections = new LinkedHashMap<>();
        for (final JsonNode setting : catalog.path("settings")) {
            String key = setting.path("key").asString();
            String rest = key.substring(PREFIX.length());
            int dot = rest.indexOf('.');
            String section = dot < 0 ? rest : rest.substring(0, dot);
            sections.computeIfAbsent(section, s -> new ArrayList<>()).add(setting);
        }
        for (final Map.Entry<String, List<JsonNode>> section : sections.entrySet()) {
            out.append("\n## `market.").append(section.getKey()).append("`\n\n")
                    .append("| Setting | Type | Default | Runtime | Applies to | Description |\n")
                    .append("|---|---|---|---|---|---|\n");
            for (final JsonNode setting : section.getValue()) {
                String type = setting.path("type").asString();
                if (setting.has("allowedValues")) {
                    List<String> values = new ArrayList<>();
                    setting.path("allowedValues").forEach(v -> values.add(v.asString()));
                    type = type + ": " + String.join(", ", values);
                }
                JsonNode def = setting.path("default");
                String description = setting.path("description").asString();
                if (setting.has("deprecated")) {
                    description = "Deprecated (" + setting.path("deprecated").asString() + "). " + description;
                }
                out.append("| `").append(setting.path("key").asString()).append("` | ")
                        .append(cell(type)).append(" | ")
                        .append(def.isNull() ? "—" : "`" + cell(def.asString()) + "`").append(" | ")
                        .append(setting.path("runtimeChangeable").asBoolean() ? "yes" : "").append(" | ")
                        .append(cell(setting.path("appliesTo").asString())).append(" | ")
                        .append(cell(description)).append(" |\n");
            }
            for (final JsonNode setting : section.getValue()) {
                if (setting.has("fields")) {
                    itemTable(out, setting);
                }
            }
        }
        return out.toString();
    }

    /// T-0354 — the keys each item of a list setting may set, as a table of their own.
    private static void itemTable(final StringBuilder out, final JsonNode setting) {
        String key = setting.path("key").asString();
        out.append("\n### Each item of `").append(key).append("`\n\n")
                .append("The keys each item of `").append(key).append("` may set (`").append(key)
                .append("[*].<key>`). A required key must be set on every item; on any other key, a default of ")
                .append("\"—\" means leaving it out has the effect its description gives.\n\n")
                .append("| Key | Type | Default | Required | Description |\n")
                .append("|---|---|---|---|---|\n");
        for (final JsonNode field : setting.path("fields")) {
            String type = field.path("type").asString();
            if (field.has("allowedValues")) {
                List<String> values = new ArrayList<>();
                field.path("allowedValues").forEach(v -> values.add(v.asString()));
                type = type + ": " + String.join(", ", values);
            }
            JsonNode def = field.path("default");
            String description = field.path("description").asString();
            if (field.has("deprecated")) {
                description = "Retired (" + field.path("deprecated").asString() + "). " + description;
            }
            out.append("| `").append(field.path("key").asString()).append("` | ")
                    .append(cell(type)).append(" | ")
                    .append(def.isNull() ? "—" : "`" + cell(def.asString()) + "`").append(" | ")
                    .append(field.path("required").asBoolean() ? "yes" : "").append(" | ")
                    .append(cell(description)).append(" |\n");
        }
    }

    private static String cell(final String text) {
        return text.replace("|", "\\|").replace("\n", " ");
    }

    private static String oneLine(final String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    private static String kebab(final String camel) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < camel.length(); i++) {
            char c = camel.charAt(i);
            if (Character.isUpperCase(c)) {
                out.append('-').append(Character.toLowerCase(c));
            } else {
                out.append(c);
            }
        }
        return out.toString().toLowerCase(Locale.ROOT);
    }

    private static @Nullable Class<?> load(final String name) {
        if (name.isEmpty() || name.contains("<") || name.endsWith("[]")) {
            return null;
        }
        try {
            return Class.forName(name, false, SettingsCatalogGenerator.class.getClassLoader());
        } catch (final ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    private static byte[] resource(final String name) {
        try (InputStream in = SettingsCatalogGenerator.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("not on the class path: " + name);
            }
            return in.readAllBytes();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// What the catalog is made from, besides the processor's metadata.
    ///
    /// @param stated the defaults stated in the additional metadata
    /// @param defaults the records' defaults
    /// @param yamlValues `application.yml`'s values
    /// @param scopes the scope table
    /// @param runtime the keys that can be changed at runtime
    /// @param itemFields the fields of each list setting
    private record Sources(Map<String, Object> stated, Map<String, Object> defaults, Map<String, Object> yamlValues,
                           List<String[]> scopes, Set<String> runtime, Map<String, ArrayNode> itemFields) {
    }
}
