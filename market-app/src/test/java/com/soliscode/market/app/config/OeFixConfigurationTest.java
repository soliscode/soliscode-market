package com.soliscode.market.app.config;

import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.session.fixoe.OeFixPluginRegistry;
import com.soliscode.market.session.fixoe.OeOutboundSender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The `market.oe-fix` settings and the boot-time wiring of the order-entry dialect registry
/// (F-040 Rules OEP-2, DEP-3): defaults, per-plugin enablement in both spellings, and the
/// configuration errors that stop the application.
@Tag("unit")
class OeFixConfigurationTest {

    private final OeFixConfiguration configuration = new OeFixConfiguration();

    // ---------------------------------------------------------------- properties

    @Test
    void properties_defaultToTheInTreeFix44Dialect() {
        OeFixProperties properties = bind(Map.of());

        assertThat(properties.enabled()).isTrue();
        assertThat(properties.defaultDialect()).isEqualTo("fix.4.4.oe.standard");
        assertThat(properties.dialects()).isEmpty();
        assertThat(properties.plugins()).isEmpty();
        assertThat(properties.isPluginEnabled("fix.4.4.oe.standard")).isTrue();
        assertThat(properties.pluginConfig("fix.4.4.oe.standard")).isEmpty();
    }

    @Test
    void properties_bindDialectsPluginsAndTheirConfiguration() {
        OeFixProperties properties = bind(Map.of(
                "market.oe-fix.default-dialect", "fix.4.4.acme",
                "market.oe-fix.dialects.ACMECLIENT", "fix.4.4.acme",
                "market.oe-fix.plugins.[fix.4.4.acme].config.tick", "0.01",
                "market.oe-fix.plugins.[fix.4.4.oe.standard].enabled", "false"));

        assertThat(properties.defaultDialect()).isEqualTo("fix.4.4.acme");
        assertThat(properties.dialects()).containsExactly(Map.entry("ACMECLIENT", "fix.4.4.acme"));
        assertThat(properties.pluginConfig("fix.4.4.acme")).containsExactly(Map.entry("tick", "0.01"));
        assertThat(properties.isPluginEnabled("fix.4.4.acme")).isTrue();
        assertThat(properties.isPluginEnabled("fix.4.4.oe.standard")).isFalse();
    }

    @Test
    void properties_acceptTheMarketDataSpellingOfPluginEnablement() {
        OeFixProperties properties = bind(Map.of(
                "market.oe-fix.plugins.[fix.4.4.acme].config.enabled", "false"));

        assertThat(properties.isPluginEnabled("fix.4.4.acme")).isFalse();
    }

    @Test
    void properties_explicitEnabledWinsOverTheConfigEntry() {
        OeFixProperties properties = bind(Map.of(
                "market.oe-fix.plugins.[fix.4.4.acme].enabled", "true",
                "market.oe-fix.plugins.[fix.4.4.acme].config.enabled", "false"));

        assertThat(properties.isPluginEnabled("fix.4.4.acme")).isTrue();
    }

    // ---------------------------------------------------------------- wiring

    @Test
    void registry_withNoSettings_loadsTheFix44DialectAsTheDefault() {
        OeFixProperties properties = bind(Map.of());
        OeFixPluginRegistry registry = configuration.oeFixPluginRegistry(properties);

        assertThat(registry.knownFormatIds()).contains("fix.4.4.oe.standard");
        OeFixFormatPlugin defaultPlugin = configuration.defaultOeFixPlugin(registry, properties);
        assertThat(defaultPlugin.manifest().formatId()).isEqualTo("fix.4.4.oe.standard");
        OeOutboundSender sender = configuration.oeOutboundSender(defaultPlugin);
        assertThat(sender).isNotNull();
    }

    @Test
    void configuration_isOnUnlessTheSubsystemIsDisabled() {
        ConditionalOnProperty condition = OeFixConfiguration.class.getAnnotation(ConditionalOnProperty.class);

        assertThat(condition.name()).containsExactly("market.oe-fix.enabled");
        assertThat(condition.havingValue()).isEqualTo("true");
        assertThat(condition.matchIfMissing()).isTrue();
    }

    @Test
    void boot_fails_whenTheDefaultDialectIsNotLoaded() {
        OeFixProperties properties = bind(Map.of("market.oe-fix.default-dialect", "fix.9.9.missing"));

        assertThatThrownBy(() -> configuration.oeFixPluginRegistry(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.oe-fix.default-dialect")
                .hasMessageContaining("fix.9.9.missing");
    }

    @Test
    void boot_fails_whenTheDefaultDialectPluginIsDisabled() {
        OeFixProperties properties = bind(Map.of(
                "market.oe-fix.plugins.[fix.4.4.oe.standard].enabled", "false"));

        assertThatThrownBy(() -> configuration.oeFixPluginRegistry(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fix.4.4.oe.standard")
                .hasMessageContaining("names no loaded");
    }

    @Test
    void boot_fails_whenASessionIsBoundToAnUnknownDialect() {
        OeFixProperties properties = bind(Map.of("market.oe-fix.dialects.ACMECLIENT", "fix.4.4.acme"));

        assertThatThrownBy(() -> configuration.oeFixPluginRegistry(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.oe-fix.dialects.ACMECLIENT")
                .hasMessageContaining("fix.4.4.acme");
    }

    @Test
    void boot_accepts_aSessionBoundToALoadedDialect() {
        OeFixProperties properties = bind(Map.of("market.oe-fix.dialects.ACMECLIENT", "fix.4.4.oe.standard"));

        assertThat(configuration.oeFixPluginRegistry(properties).knownFormatIds())
                .contains("fix.4.4.oe.standard");
    }

    private static OeFixProperties bind(final Map<String, String> source) {
        return new Binder(new MapConfigurationPropertySource(source))
                .bindOrCreate("market.oe-fix", OeFixProperties.class);
    }
}
