/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.dialect;

import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.session.dialect.SessionDialectResolver.ResolutionResult;

import static org.assertj.core.api.Assertions.assertThat;

final class SessionDialectResolverTest {

    private static final PluginManifest FIX44 = new PluginManifest(
            "fix.4.4.standard", 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0);
    private static final PluginManifest FIXT_FIX50SP2 = new PluginManifest(
            "fix.5.0.sp2.cme", 1, "FIXT.1.1", Optional.empty(), Optional.of("9"), 0);

    @Test
    void boundToReturnsResolvedManifestWhenMappingAndBeginStringAlign() {
        final SessionDialectResolver resolver = newResolver(
                Map.of("CLIENT-A", "fix.4.4.standard"),
                Map.of("fix.4.4.standard", FIX44),
                null);

        final ResolutionResult result = resolver.resolveAtLogon("CLIENT-A", "FIX.4.4", null);

        assertThat(result).isInstanceOf(ResolutionResult.BoundTo.class);
        final ResolutionResult.BoundTo bound = (ResolutionResult.BoundTo) result;
        assertThat(bound.formatId()).isEqualTo("fix.4.4.standard");
        assertThat(bound.manifest()).isEqualTo(DialectIdentity.of(FIX44));
    }

    @Test
    void invalidDialectConfigWhenSenderUnmappedAndNoDefault() {
        final SessionDialectResolver resolver = newResolver(
                Map.of(),
                Map.of("fix.4.4.standard", FIX44),
                null);

        final ResolutionResult result = resolver.resolveAtLogon("UNKNOWN-CLIENT", "FIX.4.4", null);

        assertThat(result).isInstanceOf(ResolutionResult.RejectLogout.class);
        assertThat(((ResolutionResult.RejectLogout) result).reasonText())
                .isEqualTo("INVALID_DIALECT_CONFIG: UNKNOWN-CLIENT");
    }

    @Test
    void defaultDialectBindsUnmappedSession() {
        final SessionDialectResolver resolver = newResolver(
                Map.of(),
                Map.of("fix.4.4.standard", FIX44),
                "fix.4.4.standard");

        final ResolutionResult result = resolver.resolveAtLogon("UNKNOWN-CLIENT", "FIX.4.4", null);

        assertThat(result).isInstanceOf(ResolutionResult.BoundTo.class);
        assertThat(((ResolutionResult.BoundTo) result).formatId()).isEqualTo("fix.4.4.standard");
    }

    @Test
    void defaultDialectStillRunsBeginStringCheck() {
        final SessionDialectResolver resolver = newResolver(
                Map.of(),
                Map.of("fix.4.4.standard", FIX44),
                "fix.4.4.standard");

        final ResolutionResult result = resolver.resolveAtLogon("UNKNOWN-CLIENT", "FIX.4.2", null);

        assertThat(result).isInstanceOf(ResolutionResult.RejectLogout.class);
        assertThat(((ResolutionResult.RejectLogout) result).reasonText())
                .startsWith("BEGINSTRING_MISMATCH:");
    }

    @Test
    void blankDefaultDialectTreatedAsAbsent() {
        final SessionDialectResolver resolver = newResolver(
                Map.of(),
                Map.of("fix.4.4.standard", FIX44),
                "   ");

        assertThat(resolver.defaultDialect()).isEmpty();
        assertThat(resolver.resolveAtLogon("UNKNOWN-CLIENT", "FIX.4.4", null))
                .isInstanceOf(ResolutionResult.RejectLogout.class);
    }

    @Test
    void setDefaultDialectAtRuntimeRebindsFutureLogons() {
        final SessionDialectResolver resolver = newResolver(
                Map.of(),
                Map.of("fix.4.4.standard", FIX44),
                null);

        assertThat(resolver.resolveAtLogon("CLIENT-A", "FIX.4.4", null))
                .isInstanceOf(ResolutionResult.RejectLogout.class);

        resolver.setDefaultDialect("fix.4.4.standard");

        assertThat(resolver.resolveAtLogon("CLIENT-A", "FIX.4.4", null))
                .isInstanceOf(ResolutionResult.BoundTo.class);
        assertThat(resolver.defaultDialect()).contains("fix.4.4.standard");
    }

    @Test
    void clearDefaultDialectRestoresStrictMode() {
        final SessionDialectResolver resolver = newResolver(
                Map.of(),
                Map.of("fix.4.4.standard", FIX44),
                "fix.4.4.standard");

        final String prev = resolver.setDefaultDialect(null);

        assertThat(prev).isEqualTo("fix.4.4.standard");
        assertThat(resolver.defaultDialect()).isEmpty();
        assertThat(resolver.resolveAtLogon("CLIENT-A", "FIX.4.4", null))
                .isInstanceOf(ResolutionResult.RejectLogout.class);
    }

    @Test
    void dialectNotLoadedWhenManifestLookupReturnsEmpty() {
        final SessionDialectResolver resolver = newResolver(
                Map.of("CLIENT-B", "fix.4.2.standard"),
                Map.of("fix.4.4.standard", FIX44),
                null);

        final ResolutionResult result = resolver.resolveAtLogon("CLIENT-B", "FIX.4.2", null);

        assertThat(result).isInstanceOf(ResolutionResult.RejectLogout.class);
        assertThat(((ResolutionResult.RejectLogout) result).reasonText())
                .isEqualTo("DIALECT_NOT_LOADED: fix.4.2.standard");
    }

    @Test
    void beginStringMismatchRejected() {
        final SessionDialectResolver resolver = newResolver(
                Map.of("CLIENT-A", "fix.4.4.standard"),
                Map.of("fix.4.4.standard", FIX44),
                null);

        final ResolutionResult result = resolver.resolveAtLogon("CLIENT-A", "FIX.4.2", null);

        assertThat(result).isInstanceOf(ResolutionResult.RejectLogout.class);
        assertThat(((ResolutionResult.RejectLogout) result).reasonText())
                .isEqualTo("BEGINSTRING_MISMATCH: expected=FIX.4.4 received=FIX.4.2");
    }

    @Test
    void fixt11RequiresMatchingApplVerId() {
        final SessionDialectResolver resolver = newResolver(
                Map.of("CLIENT-C", "fix.5.0.sp2.cme"),
                Map.of("fix.5.0.sp2.cme", FIXT_FIX50SP2),
                null);

        final ResolutionResult result = resolver.resolveAtLogon("CLIENT-C", "FIXT.1.1", "9");

        assertThat(result).isInstanceOf(ResolutionResult.BoundTo.class);
    }

    @Test
    void applVerIdMismatchRejected() {
        final SessionDialectResolver resolver = newResolver(
                Map.of("CLIENT-C", "fix.5.0.sp2.cme"),
                Map.of("fix.5.0.sp2.cme", FIXT_FIX50SP2),
                null);

        final ResolutionResult result = resolver.resolveAtLogon("CLIENT-C", "FIXT.1.1", "7");

        assertThat(result).isInstanceOf(ResolutionResult.RejectLogout.class);
        assertThat(((ResolutionResult.RejectLogout) result).reasonText())
                .isEqualTo("APPLVERID_MISMATCH: expected=9 received=7");
    }

    @Test
    void applVerIdAbsentForFixt11Rejected() {
        final SessionDialectResolver resolver = newResolver(
                Map.of("CLIENT-C", "fix.5.0.sp2.cme"),
                Map.of("fix.5.0.sp2.cme", FIXT_FIX50SP2),
                null);

        final ResolutionResult result = resolver.resolveAtLogon("CLIENT-C", "FIXT.1.1", null);

        assertThat(result).isInstanceOf(ResolutionResult.RejectLogout.class);
        assertThat(((ResolutionResult.RejectLogout) result).reasonText())
                .isEqualTo("APPLVERID_MISMATCH: expected=9 received=<absent>");
    }

    @Test
    void fixt11PluginMissingApplVerIdConfigRejected() {
        final PluginManifest brokenFixt = new PluginManifest(
                "fix.5.0.sp2.broken", 1, "FIXT.1.1", Optional.empty(), Optional.empty(), 0);
        final SessionDialectResolver resolver = newResolver(
                Map.of("CLIENT-D", "fix.5.0.sp2.broken"),
                Map.of("fix.5.0.sp2.broken", brokenFixt),
                null);

        final ResolutionResult result = resolver.resolveAtLogon("CLIENT-D", "FIXT.1.1", "9");

        assertThat(result).isInstanceOf(ResolutionResult.RejectLogout.class);
        assertThat(((ResolutionResult.RejectLogout) result).reasonText())
                .startsWith("INVALID_DIALECT_CONFIG: missing ApplVerID");
    }

    @Test
    void constructorIsolatesSeedMapFromExternalMutation() {
        final java.util.HashMap<String, String> mutable = new java.util.HashMap<>();
        mutable.put("CLIENT-A", "fix.4.4.standard");
        final SessionDialectResolver resolver = newResolver(
                mutable,
                Map.of("fix.4.4.standard", FIX44),
                null);

        mutable.put("CLIENT-B", "fix.4.2.standard");

        assertThat(resolver.mappingTable()).containsOnlyKeys("CLIENT-A");
    }

    @Test
    void addMappingMakesNewSenderResolveOnNextLogon() {
        final SessionDialectResolver resolver = newResolver(
                Map.of(),
                Map.of("fix.4.4.standard", FIX44),
                null);

        assertThat(resolver.resolveAtLogon("NEW-CLIENT", "FIX.4.4", null))
                .isInstanceOf(ResolutionResult.RejectLogout.class);

        final String prev = resolver.addMapping("NEW-CLIENT", "fix.4.4.standard");
        assertThat(prev).isNull();

        assertThat(resolver.resolveAtLogon("NEW-CLIENT", "FIX.4.4", null))
                .isInstanceOf(ResolutionResult.BoundTo.class);
        assertThat(resolver.mappingTable()).containsEntry("NEW-CLIENT", "fix.4.4.standard");
    }

    @Test
    void updateMappingReturnsPreviousValueAndRebindsFutureLogons() {
        final SessionDialectResolver resolver = newResolver(
                Map.of("CLIENT-X", "fix.4.4.standard"),
                Map.of("fix.4.4.standard", FIX44, "fix.5.0.sp2.cme", FIXT_FIX50SP2),
                null);

        final String prev = resolver.updateMapping("CLIENT-X", "fix.5.0.sp2.cme");
        assertThat(prev).isEqualTo("fix.4.4.standard");

        final ResolutionResult result = resolver.resolveAtLogon("CLIENT-X", "FIXT.1.1", "9");
        assertThat(result).isInstanceOf(ResolutionResult.BoundTo.class);
        assertThat(((ResolutionResult.BoundTo) result).formatId()).isEqualTo("fix.5.0.sp2.cme");
    }

    @Test
    void removeMappingCausesFutureLogonsToFailInvalidDialectConfig() {
        final SessionDialectResolver resolver = newResolver(
                Map.of("CLIENT-Y", "fix.4.4.standard"),
                Map.of("fix.4.4.standard", FIX44),
                null);

        final String prev = resolver.removeMapping("CLIENT-Y");
        assertThat(prev).isEqualTo("fix.4.4.standard");

        final ResolutionResult result = resolver.resolveAtLogon("CLIENT-Y", "FIX.4.4", null);
        assertThat(result).isInstanceOf(ResolutionResult.RejectLogout.class);
        assertThat(((ResolutionResult.RejectLogout) result).reasonText())
                .isEqualTo("INVALID_DIALECT_CONFIG: CLIENT-Y");
    }

    @Test
    void removeMappingNoOpReturnsNull() {
        final SessionDialectResolver resolver = newResolver(
                Map.of(),
                Map.of("fix.4.4.standard", FIX44),
                null);

        assertThat(resolver.removeMapping("NEVER-MAPPED")).isNull();
    }

    @Test
    void mappingTableViewReflectsRuntimeMutations() {
        final SessionDialectResolver resolver = newResolver(
                Map.of("CLIENT-A", "fix.4.4.standard"),
                Map.of("fix.4.4.standard", FIX44),
                null);

        final Map<String, String> view = resolver.mappingTable();
        assertThat(view).containsOnlyKeys("CLIENT-A");

        resolver.addMapping("CLIENT-B", "fix.4.4.standard");
        assertThat(view).containsKeys("CLIENT-A", "CLIENT-B");

        resolver.removeMapping("CLIENT-A");
        assertThat(view).containsOnlyKeys("CLIENT-B");
    }

    @Test
    void mappingTableViewIsUnmodifiable() {
        final SessionDialectResolver resolver = newResolver(
                Map.of("CLIENT-A", "fix.4.4.standard"),
                Map.of("fix.4.4.standard", FIX44),
                null);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> resolver.mappingTable().put("EVIL", "x"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    private static SessionDialectResolver newResolver(
            final Map<String, String> mapping,
            final Map<String, PluginManifest> manifests,
            final String defaultFormatId) {
        final Function<String, Optional<DialectIdentity>> lookup =
                formatId -> Optional.ofNullable(manifests.get(formatId)).map(DialectIdentity::of);
        return new SessionDialectResolver(mapping, lookup, defaultFormatId);
    }
}
