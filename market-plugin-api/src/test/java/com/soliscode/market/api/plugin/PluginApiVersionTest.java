/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.plugin;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.Properties;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeRejectView;
import com.soliscode.market.api.fixoe.spi.OeThrottleExtension;
import com.soliscode.market.api.fixoe.spi.OeUserNotificationView;
import com.soliscode.market.api.fixoe.spi.OeUserRequestView;
import com.soliscode.market.api.fixoe.spi.OeUserResponseView;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0413, T-0585 (ADR 051 §2): the plugin API's version, `0.1.n`, is one version everywhere it is
/// written, and a plugin must declare its own.
@Tag("unit")
class PluginApiVersionTest {

    @Test
    @DisplayName("CURRENT, the module's Maven version and the root POM's property are one version")
    void currentTheModulesMavenVersionAndTheRootPomsPropertyAreOneVersion() throws IOException {
        Properties built = new Properties();
        try (InputStream in = Objects.requireNonNull(
                getClass().getResourceAsStream("/plugin-api-version.properties"), "plugin-api-version.properties")) {
            built.load(in);
        }
        assertThat(built.getProperty("version")).as("market-plugin-api's <version>")
                .isEqualTo(PluginApiVersion.CURRENT);
        assertThat(built.getProperty("root-property")).as("the root POM's market-plugin-api.version")
                .isEqualTo(PluginApiVersion.CURRENT);
        assertThat(PluginApiVersion.CURRENT).as("0.1.n until the API's 1.0 (T-0585)")
                .matches("0\\.1\\.(0|[1-9]\\d*)");
    }

    @Test
    @DisplayName("CURRENT is a compile time constant, so a plugin holds the version it was compiled against")
    void currentIsACompileTimeConstantSoAPluginHoldsTheVersionItWasCompiledAgainst() {
        // A case label must be a compile-time constant: if CURRENT were set at run time (from Maven
        // metadata, say), this would not compile, and a plugin would answer the venue's version.
        String declared = PluginApiVersion.CURRENT;
        boolean constant = switch (declared) {
            case PluginApiVersion.CURRENT -> true;
            default -> false;
        };
        assertThat(constant).isTrue();
    }

    @Test
    @DisplayName("every plugin must declare its version, pluginApiVersion has no default")
    void everyPluginMustDeclareItsVersionPluginApiVersionHasNoDefault() throws NoSuchMethodException {
        for (final Class<?> plugin : new Class<?>[] {OeFixFormatPlugin.class, MdFixFormatPlugin.class}) {
            assertThat(plugin.getMethod("pluginApiVersion").isDefault()).as(plugin.getSimpleName()).isFalse();
        }
    }

    @Test
    @DisplayName("no order entry interface has a default method, which would hide one a plugin lacks")
    void noOrderEntryInterfaceHasADefaultMethodWhichWouldHideOneAPluginLacks() {
        for (final Class<?> type : new Class<?>[] {OeFixFormatPlugin.class, OeThrottleExtension.class,
            OeNewOrderView.class, OeCancelReplaceView.class, OeCancelView.class, OeMassCancelView.class,
            OeExecReportView.class, OeCancelRejectView.class, OeRejectView.class, OeMassCancelReportView.class,
            OeUserRequestView.class, OeUserNotificationView.class, OeUserResponseView.class}) {
            assertThat(type.getMethods()).as(type.getSimpleName()).noneMatch(java.lang.reflect.Method::isDefault);
        }
    }
}
