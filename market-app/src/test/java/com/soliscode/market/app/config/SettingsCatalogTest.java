package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0277 — the published catalog of venue settings (`META-INF/market-settings.json`, made by
/// [SettingsCatalogGenerator] at build time) lists every `market.*` key the venue's code reads,
/// each with a description and where it applies; and its Markdown page in the docs is current.
///
/// The keys read are found in the venue modules' sources:
///
/// - `${market.…}` placeholders (`@Value`, and placeholders in other annotations);
/// - `getProperty("market.…")` calls;
/// - a `static final String` prefix constant (`"market.….")` joined to a literal
///   (`PREFIX + "directory"`; a literal that cannot be a key, as in an error message, is not one),
///   or passed a literal through a helper of the same file that joins
///   it (`required(environment, "commands-channel")`); an index in between
///   (`"shard-" + i + ".output-channel"`) is written `{n}` in the catalog;
/// - `@ConditionalOnProperty` switches.
///
/// A key read in another way is not found here: give it a constant name, or extend this scan.
@Tag("unit")
class SettingsCatalogTest {

    /// Modules that are not the venue process (separate apps, tests, build helpers).
    private static final Set<String> NOT_THE_VENUE = Set.of("market-orchestrator", "market-event-feed",
            "market-soak-tests", "market-perf-tests", "market-system-tests", "market-container-tests",
            "market-test-support", "market-coverage");

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{(market\\.[A-Za-z0-9_.\\-]+)");
    private static final Pattern GET_PROPERTY = Pattern.compile("getProperty\\(\\s*\"(market\\.[^\"]+)\"");
    private static final Pattern PREFIX_CONSTANT =
            Pattern.compile("static\\s+final\\s+String\\s+(\\w+)\\s*=\\s*\"(market\\.[^\"]*\\.)\"\\s*;");
    private static final Pattern CONDITIONAL = Pattern.compile("@ConditionalOnProperty\\(([^)]*)\\)", Pattern.DOTALL);

    private final Path root = Path.of("..").toAbsolutePath().normalize();

    @Test
    void everyKeyTheVenueReads_isInTheCatalog_described_andScoped() throws IOException {
        JsonNode catalog = catalog();
        List<Pattern> keys = new ArrayList<>();
        Map<String, JsonNode> byKey = new TreeMap<>();
        for (JsonNode setting : catalog.path("settings")) {
            String key = setting.path("key").asString();
            byKey.put(key, setting);
            keys.add(Pattern.compile(Pattern.quote(key).replace("{n}", "\\E[0-9]+\\Q")));
        }

        Map<String, String> read = keysRead();
        assertThat(read).as("keys read (sanity)").hasSizeGreaterThan(50);
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, String> entry : read.entrySet()) {
            String key = entry.getKey().replace("{n}", "0");
            if (keys.stream().noneMatch(p -> p.matcher(key).matches())
                    && byKey.keySet().stream().noneMatch(k -> k.startsWith(entry.getKey() + "."))) {
                missing.add(entry.getKey() + " (" + entry.getValue() + ")");
            }
        }
        assertThat(missing).as("keys the venue reads that the catalog does not list: add them to "
                + "META-INF/additional-spring-configuration-metadata.json").isEmpty();

        List<String> undescribed = new ArrayList<>();
        List<String> unscoped = new ArrayList<>();
        for (JsonNode setting : byKey.values()) {
            if (setting.path("description").asString().isBlank()) {
                undescribed.add(setting.path("key").asString());
            }
            if (setting.path("appliesTo").asString().isBlank()) {
                unscoped.add(setting.path("key").asString());
            }
        }
        assertThat(undescribed).as("settings without a description (their record's @param, or the additional "
                + "metadata)").isEmpty();
        assertThat(unscoped).as("settings without a scope: add a prefix to META-INF/market-settings-scope.yml")
                .isEmpty();
    }

    @Test
    void theRuntimeChangeableSettings_areSettings_andEveryRegistrarIsKnown() throws IOException {
        Set<String> settings = new TreeSet<>();
        catalog().path("settings").forEach(s -> settings.add(s.path("key").asString()));
        assertThat(SettingsCatalogGenerator.runtimeKeys()).isNotEmpty().allSatisfy(key ->
                assertThat(settings).as("runtime key %s is a setting", key).contains(key));

        // The generator knows the keys of these registrars (RiskKeys, RateLimitKeys, CollarKeys,
        // the feature catalog); a new one needs teaching it.
        Pattern registrar = Pattern.compile("public\\s+ConfigKeyRegistrar\\s+(\\w+)\\(");
        Set<String> beans = new TreeSet<>();
        try (Stream<Path> files = Files.walk(root.resolve("market-app/src/main/java"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                Matcher m = registrar.matcher(Files.readString(file));
                while (m.find()) {
                    beans.add(m.group(1));
                }
            }
        }
        assertThat(beans).containsExactlyInAnyOrder("rateLimitKeysRegistrar", "relayRiskKeysRegistrar",
                "collarKeysRegistrar", "riskKeysRegistrar", "featureCatalogKeysRegistrar");
    }

    @Test
    void theDocsPage_isTheGeneratedOne() throws IOException {
        String generated = SettingsCatalogGenerator.markdown(catalog());
        Path docs = root.resolve("docs/tech-design/reference/settings.md");
        assertThat(Files.exists(docs) ? Files.readString(docs) : "")
                .as("docs/tech-design/reference/settings.md is out of date: copy market-app/target/market-settings.md "
                        + "over it")
                .isEqualTo(generated);
    }

    private JsonNode catalog() throws IOException {
        Path file = root.resolve("market-app/target/classes/" + SettingsCatalogGenerator.RESOURCE);
        return JsonMapper.builder().build().readTree(Files.readString(file));
    }

    /// Every `market.*` key the venue modules' sources read, with where it was found.
    private Map<String, String> keysRead() throws IOException {
        Map<String, String> read = new TreeMap<>();
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(m -> m.getFileName().toString().startsWith("market-")
                    && !NOT_THE_VENUE.contains(m.getFileName().toString())).toList()) {
                Path main = module.resolve("src/main/java");
                if (Files.isDirectory(main)) {
                    try (Stream<Path> files = Files.walk(main)) {
                        files.filter(f -> f.toString().endsWith(".java")).forEach(sources::add);
                    }
                }
            }
        }
        for (Path file : sources) {
            String text = Files.readString(file);
            String where = file.getFileName().toString();
            find(PLACEHOLDER, text, where, read);
            find(GET_PROPERTY, text, where, read);
            Matcher constant = PREFIX_CONSTANT.matcher(text);
            while (constant.find()) {
                joined(text, constant.group(1), constant.group(2), where, read);
            }
            Matcher conditional = CONDITIONAL.matcher(text);
            while (conditional.find()) {
                conditionalKeys(conditional.group(1), where, read);
            }
        }
        return read;
    }

    private static void find(final Pattern pattern, final String text, final String where,
            final Map<String, String> read) {
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            read.putIfAbsent(m.group(1), where);
        }
    }

    /// Keys made by joining the prefix constant `name` (`prefix`) to a literal, directly or through
    /// a helper method of the same file whose `String key` parameter it joins.
    private static void joined(final String text, final String name, final String prefix, final String where,
            final Map<String, String> read) {
        Matcher direct = Pattern.compile("\\b" + name + "\\s*\\+\\s*\"([A-Za-z0-9_.\\-]+)\"").matcher(text);
        while (direct.find()) {
            read.putIfAbsent(prefix + direct.group(1), where);
        }
        Matcher helper = Pattern.compile("(\\w+)\\([^)]*\\bString\\s+(\\w+)\\)\\s*\\{[^}]*\\b" + name
                + "\\s*\\+\\s*(\\w+)").matcher(text);
        while (helper.find()) {
            if (!helper.group(2).equals(helper.group(3))) {
                continue;
            }
            Matcher call = Pattern.compile("\\b" + helper.group(1) + "\\(\\s*\\w+\\s*,\\s*\"([^\"]*)\""
                    + "(?:\\s*\\+\\s*\\w+\\s*\\+\\s*\"([^\"]*)\")?\\s*\\)").matcher(text);
            while (call.find()) {
                String key = call.group(2) == null ? call.group(1) : call.group(1) + "{n}" + call.group(2);
                read.putIfAbsent(prefix + key, where);
            }
        }
    }

    private static void conditionalKeys(final String body, final String where, final Map<String, String> read) {
        Matcher prefix = Pattern.compile("prefix\\s*=\\s*\"([^\"]+)\"").matcher(body);
        String pre = prefix.find() ? prefix.group(1) + "." : "";
        String names = body.replaceAll("(prefix|havingValue)\\s*=\\s*\"[^\"]*\"", "");
        Matcher name = Pattern.compile("\"([^\"]+)\"").matcher(names);
        while (name.find()) {
            String key = pre + name.group(1);
            if (key.startsWith("market.")) {
                read.putIfAbsent(key, where);
            }
        }
    }
}
