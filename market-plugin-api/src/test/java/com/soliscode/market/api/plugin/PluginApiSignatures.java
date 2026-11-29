/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.plugin;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/// The public signatures of the plugin API (T-0413, ADR 051 §2): one line per public or protected
/// element of each public type, sorted, so that two versions' lists can be compared line by line.
///
/// A line names the element and everything a plugin compiled against it depends on: a type's kind,
/// modifiers, type parameters and generic supertypes; a constructor's or method's generic
/// parameter and return types, type parameters, modifiers (`default` for an interface's default
/// method) and declared exceptions; a field's generic type, modifiers and, for a static final primitive or string, its
/// value, which a plugin's class file holds a copy of; each enum constant with its ordinal, and
/// each record component with its position. A sealed type's line names what it permits. Synthetic
/// and bridge members are left out, and so is the value of [PluginApiVersion#CURRENT], which
/// changes with every version by design.
final class PluginApiSignatures {

    /// The line kinds that, added to a type within a major version, break a plugin built before.
    static final String ENUM_CONSTANT = "enum-constant ";
    static final String RECORD_COMPONENT = "record-component ";

    private PluginApiSignatures() {
    }

    /// Lists the class names under a class-path directory, `a/b/C.class` as `a.b.C`.
    ///
    /// @param root the directory
    /// @return the names, `package-info` and `module-info` left out
    static List<String> classNames(final Path root) {
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(p -> p.toString().endsWith(".class"))
                    .map(p -> root.relativize(p).toString())
                    .map(n -> n.substring(0, n.length() - ".class".length()).replace('/', '.'))
                    .filter(n -> !n.endsWith("package-info") && !n.endsWith("module-info"))
                    .sorted()
                    .toList();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Reads the signatures of the public types among the named classes.
    ///
    /// @param loader the class loader to load them with
    /// @param names the binary class names
    /// @return the sorted lines
    static List<String> of(final ClassLoader loader, final List<String> names) {
        TreeSet<String> lines = new TreeSet<>();
        for (final String name : names) {
            Class<?> type;
            try {
                type = Class.forName(name, false, loader);
            } catch (final ClassNotFoundException e) {
                throw new IllegalStateException("cannot load " + name, e);
            }
            if (isPublished(type)) {
                addType(type, lines);
            }
        }
        return new ArrayList<>(lines);
    }

    /// Whether a type is visible to a plugin: public, or a protected member type (a plugin's
    /// subclass of its enclosing type can use it), and every type enclosing it too.
    static boolean isPublished(final Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getEnclosingClass()) {
            int m = c.getModifiers();
            boolean visible = Modifier.isPublic(m) || (Modifier.isProtected(m) && c.isMemberClass());
            if (!visible || c.isSynthetic() || c.isAnonymousClass() || c.isLocalClass()) {
                return false;
            }
        }
        return true;
    }

    private static void addType(final Class<?> type, final TreeSet<String> lines) {
        lines.add(typeLine(type));
        addConstructors(type, lines);
        addMethods(type, lines);
        addFields(type, lines);
        RecordComponent[] components = type.getRecordComponents();
        if (components != null) {
            for (int i = 0; i < components.length; i++) {
                lines.add(RECORD_COMPONENT + type.getName() + "#" + i + " " + components[i].getName() + ":"
                        + components[i].getGenericType().getTypeName());
            }
        }
    }

    private static String typeLine(final Class<?> type) {
        // The kind is written once, after the modifiers: the interface bit is left out of them.
        StringBuilder line = new StringBuilder("type ")
                .append(Modifier.toString(type.getModifiers() & ~Modifier.INTERFACE))
                .append(' ').append(kind(type)).append(' ').append(type.getName())
                .append(typeParameters(type.getTypeParameters()));
        Type superclass = type.getGenericSuperclass();
        if (superclass != null && superclass != Object.class) {
            line.append(" extends ").append(superclass.getTypeName());
        }
        if (type.getGenericInterfaces().length > 0) {
            line.append(" implements ").append(typeNames(type.getGenericInterfaces()));
        }
        // Modifier.toString shows neither: sealing a type a plugin implements or extends breaks it.
        if (type.isSealed()) {
            line.append(" sealed permits ").append(Arrays.stream(type.getPermittedSubclasses())
                    .map(Class::getName).sorted().collect(Collectors.joining(",")));
        }
        return line.toString();
    }

    private static void addConstructors(final Class<?> type, final TreeSet<String> lines) {
        for (final Constructor<?> c : type.getDeclaredConstructors()) {
            if (visible(c.getModifiers()) && !c.isSynthetic()) {
                lines.add("constructor " + type.getName() + typeParameters(c.getTypeParameters()) + "("
                        + typeNames(c.getGenericParameterTypes()) + ") " + Modifier.toString(c.getModifiers())
                        + throwsClause(c.getGenericExceptionTypes()));
            }
        }
    }

    private static void addMethods(final Class<?> type, final TreeSet<String> lines) {
        for (final Method m : type.getDeclaredMethods()) {
            if (visible(m.getModifiers()) && !m.isSynthetic() && !m.isBridge()) {
                lines.add("method " + type.getName() + "#" + m.getName() + typeParameters(m.getTypeParameters())
                        + "(" + typeNames(m.getGenericParameterTypes()) + "):"
                        + m.getGenericReturnType().getTypeName() + " " + Modifier.toString(m.getModifiers())
                        + (m.isDefault() ? " default" : "") + throwsClause(m.getGenericExceptionTypes()));
            }
        }
    }

    private static void addFields(final Class<?> type, final TreeSet<String> lines) {
        for (final Field f : type.getDeclaredFields()) {
            if (f.isEnumConstant()) {
                // With its ordinal: a reorder changes ordinal() and values() for a plugin that uses them.
                lines.add(ENUM_CONSTANT + type.getName() + "." + f.getName() + " #" + ordinal(f));
            } else if (visible(f.getModifiers()) && !f.isSynthetic()) {
                lines.add("field " + type.getName() + "." + f.getName() + ":" + f.getGenericType().getTypeName()
                        + " " + Modifier.toString(f.getModifiers()) + constantValue(f));
            }
        }
    }

    /// The constant's ordinal, from the enum's constants: read that way, a protected enum nested in
    /// another package is readable from here.
    private static int ordinal(final Field constant) {
        for (final Object value : constant.getDeclaringClass().getEnumConstants()) {
            Enum<?> e = (Enum<?>) value;
            if (e.name().equals(constant.getName())) {
                return e.ordinal();
            }
        }
        throw new IllegalStateException("no enum constant " + constant);
    }

    private static String kind(final Class<?> type) {
        if (type.isAnnotation()) {
            return "annotation";
        }
        if (type.isInterface()) {
            return "interface";
        }
        if (type.isEnum()) {
            return "enum";
        }
        return type.isRecord() ? "record" : "class";
    }

    private static boolean visible(final int modifiers) {
        return Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers);
    }

    private static String constantValue(final Field f) {
        int m = f.getModifiers();
        boolean constantType = f.getType().isPrimitive() || f.getType() == String.class;
        if (!Modifier.isStatic(m) || !Modifier.isFinal(m) || !constantType
                || (f.getDeclaringClass() == PluginApiVersion.class && "CURRENT".equals(f.getName()))) {
            return "";
        }
        try {
            // A protected constant of an API class is not accessible from here.
            f.setAccessible(true);
            return " =" + f.get(null);
        } catch (final IllegalAccessException e) {
            throw new IllegalStateException("cannot read " + f, e);
        }
    }

    private static String typeParameters(final TypeVariable<?>[] parameters) {
        if (parameters.length == 0) {
            return "";
        }
        return Arrays.stream(parameters)
                .map(p -> p.getName() + " extends " + typeNames(p.getBounds()))
                .collect(Collectors.joining(", ", "<", ">"));
    }

    /// The declared exceptions, sorted: a plugin that overrides the method, or catches what it
    /// throws, is compiled against them.
    private static String throwsClause(final Type[] exceptions) {
        if (exceptions.length == 0) {
            return "";
        }
        return Arrays.stream(exceptions).map(Type::getTypeName).sorted()
                .collect(Collectors.joining(",", " throws ", ""));
    }

    private static String typeNames(final Type[] types) {
        return Arrays.stream(types).map(Type::getTypeName).collect(Collectors.joining(","));
    }
}
