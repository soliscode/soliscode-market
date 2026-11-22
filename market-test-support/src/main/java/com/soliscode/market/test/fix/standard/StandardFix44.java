/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix.standard;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.jspecify.annotations.Nullable;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixView;

/// T-0351: the standard FIX 4.4 dictionary (QuickFIX/J's `FIX44.xml`, unchanged, at
/// `fix/standard/FIX44.xml`), to check that a message is one a client with that dictionary can
/// read: each body tag is defined for its MsgType, and each required field is present.
///
/// A required component's required fields count as required, as do a required group's counter.
/// Fields inside a repeating group are allowed but their order and requiredness are not checked.
/// The venue's own dictionary (market-session `artio/FIX44.xml`) extends this one; this class
/// says where a message leaves the standard.
public final class StandardFix44 {

    private static final String RESOURCE = "/fix/standard/FIX44.xml";
    private static final int MSG_TYPE = 35;
    private static final StandardFix44 INSTANCE = load();

    /// A message's definition: its name, the tags it may carry and those it must.
    private record MessageDef(String name, Set<Integer> allowed, Set<Integer> required) { }

    private final Map<String, MessageDef> messages;
    private final Set<Integer> headerAndTrailer;
    private final Map<Integer, String> names;

    private StandardFix44(final Map<String, MessageDef> messagesArg, final Set<Integer> headerAndTrailerArg,
                          final Map<Integer, String> namesArg) {
        this.messages = messagesArg;
        this.headerAndTrailer = headerAndTrailerArg;
        this.names = namesArg;
    }

    /// The dictionary, loaded once.
    ///
    /// @return the standard FIX 4.4 dictionary
    public static StandardFix44 dictionary() {
        return INSTANCE;
    }

    /// Where a captured message leaves the standard dictionary.
    ///
    /// @param view the captured message
    /// @return one line per problem; empty when the message is standard FIX 4.4
    public List<String> problems(final FixView view) {
        if (!(view instanceof ArtioFixView artio)) {
            throw new IllegalArgumentException("needs the message's bytes: " + view.getClass().getName());
        }
        return problems(artio.bytes());
    }

    /// Where a raw message (tag=value, SOH-separated) leaves the standard dictionary.
    ///
    /// @param raw the message bytes
    /// @return one line per problem; empty when the message is standard FIX 4.4
    public List<String> problems(final byte[] raw) {
        List<Integer> tags = new ArrayList<>();
        @Nullable String msgType = null;
        for (final String field : new String(raw, StandardCharsets.US_ASCII).split("\u0001", -1)) {
            int eq = field.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            int tag = Integer.parseInt(field.substring(0, eq));
            if (tag == MSG_TYPE) {
                msgType = field.substring(eq + 1);
            }
            tags.add(tag);
        }
        List<String> problems = new ArrayList<>();
        MessageDef def = msgType != null ? messages.get(msgType) : null;
        if (def == null) {
            problems.add("MsgType " + msgType + " is not in FIX 4.4");
            return problems;
        }
        Set<Integer> seen = new HashSet<>(tags);
        for (final int tag : new LinkedHashSet<>(tags)) {
            if (!headerAndTrailer.contains(tag) && !def.allowed().contains(tag)) {
                problems.add(describe(tag) + " is not in FIX 4.4's " + def.name() + " (35=" + msgType + ")");
            }
        }
        for (final int tag : def.required()) {
            if (!seen.contains(tag)) {
                problems.add(describe(tag) + ", required in FIX 4.4's " + def.name() + ", is missing");
            }
        }
        return problems;
    }

    /// Throws unless the captured message is standard FIX 4.4.
    ///
    /// @param view the captured message
    public void assertStandard(final FixView view) {
        List<String> found = problems(view);
        if (!found.isEmpty()) {
            String wire = view instanceof ArtioFixView a
                    ? new String(a.bytes(), StandardCharsets.US_ASCII).replace('\u0001', '|') : view.msgType();
            throw new AssertionError("not standard FIX 4.4: " + found + " in " + wire);
        }
    }

    private String describe(final int tag) {
        String name = names.get(tag);
        return name != null ? name + " (" + tag + ")" : "tag " + tag;
    }

    private static StandardFix44 load() {
        try (InputStream in = StandardFix44.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE + " is not on the classpath");
            }
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Document doc = factory.newDocumentBuilder().parse(in);
            Element root = doc.getDocumentElement();
            Map<String, Integer> tagsByName = new HashMap<>();
            Map<Integer, String> names = new HashMap<>();
            for (final Element f : children(single(root, "fields"), "field")) {
                int number = Integer.parseInt(f.getAttribute("number"));
                tagsByName.put(f.getAttribute("name"), number);
                names.put(number, f.getAttribute("name"));
            }
            Map<String, Element> components = new HashMap<>();
            for (final Element c : children(single(root, "components"), "component")) {
                components.put(c.getAttribute("name"), c);
            }
            Resolver resolver = new Resolver(tagsByName, components);
            Set<Integer> headerAndTrailer = new HashSet<>();
            resolver.collect(single(root, "header"), headerAndTrailer, new HashSet<>(), true);
            resolver.collect(single(root, "trailer"), headerAndTrailer, new HashSet<>(), true);
            Map<String, MessageDef> messages = new HashMap<>();
            for (final Element m : children(single(root, "messages"), "message")) {
                Set<Integer> allowed = new HashSet<>();
                Set<Integer> required = new HashSet<>();
                resolver.collect(m, allowed, required, true);
                messages.put(m.getAttribute("msgtype"), new MessageDef(m.getAttribute("name"), allowed, required));
            }
            return new StandardFix44(messages, headerAndTrailer, names);
        } catch (final IOException | ParserConfigurationException | SAXException e) {
            throw new IllegalStateException("cannot read " + RESOURCE, e);
        }
    }

    /// Flattens a message, component or group into the tags it may carry and those it must.
    private record Resolver(Map<String, Integer> tagsByName, Map<String, Element> components) {

        /// @param required whether the element's own required entries are required of the message
        ///     (false inside a group or an optional component)
        void collect(final Element parent, final Set<Integer> allowed, final Set<Integer> requiredOut,
                     final boolean required) {
            for (final Element e : children(parent, null)) {
                boolean req = required && "Y".equals(e.getAttribute("required"));
                String name = e.getAttribute("name");
                switch (e.getTagName()) {
                    case "field" -> {
                        int tag = tag(name);
                        allowed.add(tag);
                        if (req) {
                            requiredOut.add(tag);
                        }
                    }
                    case "group" -> {
                        int tag = tag(name);
                        allowed.add(tag);
                        if (req) {
                            requiredOut.add(tag);
                        }
                        collect(e, allowed, requiredOut, false);
                    }
                    case "component" -> {
                        Element c = components.get(name);
                        if (c == null) {
                            throw new IllegalStateException("no component " + name);
                        }
                        collect(c, allowed, requiredOut, req);
                    }
                    default -> { /* not part of a message's layout */ }
                }
            }
        }

        private int tag(final String name) {
            Integer tag = tagsByName.get(name);
            if (tag == null) {
                throw new IllegalStateException("no field " + name);
            }
            return tag;
        }
    }

    private static Element single(final Element parent, final String name) {
        List<Element> found = children(parent, name);
        if (found.size() != 1) {
            throw new IllegalStateException("expected one <" + name + ">, found " + found.size());
        }
        return found.get(0);
    }

    private static List<Element> children(final Element parent, final @Nullable String name) {
        List<Element> out = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node n = nodes.item(i);
            if (n instanceof Element e && (name == null || name.equals(e.getTagName()))) {
                out.add(e);
            }
        }
        return out;
    }
}
