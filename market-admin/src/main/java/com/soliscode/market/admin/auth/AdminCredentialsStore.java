/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.auth;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.Yaml;

/// Feature 031 Phase 3 — admin credentials registry.
///
/// Loaded from `market.admin.rest.credentials-path` at startup, or
/// synthesized from the single `market.admin.rest.api-key` +
/// `principalName` + `roles` fields when the file is absent (Phase 2
/// back-compat).
///
/// File format (YAML):
/// ```yaml
/// users:
///   - name: alice
///     apiKey: secret-alice
///     roles: [VENUE_OPERATOR]
///   - name: risk-bot
///     apiKey: secret-risk-bot
///     roles: [RISK_ADMIN]
///   - name: firm42-admin
///     apiKey: secret-firm42
///     roles: [FIRM_ADMIN:42]
/// ```
///
/// Duplicate API keys across users throw at load — lookup is keyed on
/// the API key so duplicates create authentication ambiguity.
///
/// Thread safety: immutable after construction.
public final class AdminCredentialsStore {

    private final Map<String, AdminCredential> byApiKey;

    /// Creates a store from the given credential list.
    ///
    /// @param credentials the credentials (non-null)
    public AdminCredentialsStore(final List<AdminCredential> credentials) {
        Map<String, AdminCredential> m = new HashMap<>();
        if (credentials != null) {
            for (final AdminCredential c : credentials) {
                AdminCredential prior = m.put(c.apiKey(), c);
                if (prior != null) {
                    throw new IllegalStateException("duplicate API key across credentials: '"
                                    + prior.name() + "' and '" + c.name() + "'");
                }
            }
        }
        this.byApiKey = Collections.unmodifiableMap(m);
    }

    /// Builds a single-user store from the legacy Phase 2 fields.
    /// Returns an empty store if `apiKey` is null or blank.
    ///
    /// @param principalName audit name (default `rest-admin` when null)
    /// @param apiKey        the single API key
    /// @param roles         role list for that key
    /// @return a store containing the single credential, or empty
    public static AdminCredentialsStore singleUser(final String principalName,
                                                   final String apiKey,
                                                   final List<String> roles) {
        if (apiKey == null || apiKey.isBlank()) {
            return new AdminCredentialsStore(List.of());
        }
        String name = (principalName != null && !principalName.isBlank()) ? principalName : "rest-admin";
        List<String> effectiveRoles = roles != null ? roles : List.of();
        return new AdminCredentialsStore(List.of(new AdminCredential(name, apiKey, effectiveRoles)));
    }

    /// Loads a store from a YAML file at the given path.
    ///
    /// Expected structure:
    /// ```yaml
    /// users:
    ///   - name: <name>
    ///     apiKey: <key>
    ///     roles: [<role>, ...]
    /// ```
    /// The `apiKey` key accepts either camelCase `apiKey` or kebab-case
    /// `api-key` for consistency with Spring Boot relaxed binding.
    ///
    /// @param path the file path
    /// @return the store
    /// @throws IOException if the file cannot be read or parsed
    public static AdminCredentialsStore loadFromFile(final Path path) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            final Yaml yaml = new Yaml();
            final Object root = yaml.load(in);
            if (root == null) {
                return new AdminCredentialsStore(List.of());
            }
            if (!(root instanceof Map<?, ?> rootMap)) {
                throw new IOException(
                        "credentials file root must be a mapping: " + path);
            }
            final Object usersNode = rootMap.get("users");
            if (usersNode == null) {
                return new AdminCredentialsStore(List.of());
            }
            if (!(usersNode instanceof List<?> usersList)) {
                throw new IOException(
                        "credentials file 'users' must be a list: " + path);
            }
            final List<AdminCredential> credentials = new ArrayList<>(usersList.size());
            int index = 0;
            for (final Object entry : usersList) {
                if (!(entry instanceof Map<?, ?> userMap)) {
                    throw new IOException("credentials file user #" + index + " must be a mapping: " + path);
                }
                final String name = stringOrNull(userMap.get("name"));
                String apiKey = stringOrNull(userMap.get("apiKey"));
                if (apiKey == null) {
                    apiKey = stringOrNull(userMap.get("api-key"));
                }
                final List<String> roles = rolesFromNode(userMap.get("roles"), index, path);
                credentials.add(new AdminCredential(
                        Objects.requireNonNull(name,
                                "credentials file user #" + index + " missing name"),
                        Objects.requireNonNull(apiKey,
                                "credentials file user #" + index + " missing apiKey"),
                        roles));
                index++;
            }
            return new AdminCredentialsStore(credentials);
        }
    }

    /// Returns the credential matching the given API key, or empty.
    ///
    /// @param apiKey the `X-Admin-Key` header value
    /// @return the matching credential
    public Optional<AdminCredential> findByApiKey(final String apiKey) {
        if (apiKey == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(byApiKey.get(apiKey));
    }

    /// Returns the number of credentials registered.
    ///
    /// @return the store size
    public int size() {
        return byApiKey.size();
    }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

    private static @Nullable String stringOrNull(final @Nullable Object v) {
        return v == null ? null : v.toString();
    }

    private static List<String> rolesFromNode(final @Nullable Object node, final int userIndex,
                                              final Path path) throws IOException {
        if (node == null) {
            return List.of();
        }
        if (!(node instanceof List<?> list)) {
            throw new IOException("credentials file user #" + userIndex + " roles must be a list: " + path);
        }
        final List<String> out = new ArrayList<>(list.size());
        for (final Object r : list) {
            if (r != null) {
                out.add(r.toString());
            }
        }
        return out;
    }
}
