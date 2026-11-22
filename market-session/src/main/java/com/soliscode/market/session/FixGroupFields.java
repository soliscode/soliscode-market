/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import uk.co.real_logic.artio.dictionary.LongDictionary;

/// T-0355 (RQ-21): the repeating groups of a message of the venue's FIX 4.4 dictionary
/// (`artio/FIX44.xml`), for Artio's `OtfParser`: each group's NumInGroup tag mapped to every field
/// directly in the group, its components expanded and the NumInGroup tags of the groups nested in it
/// included, so that the parser keeps each entry together and no field of the dictionary ends a group
/// early. A tag that names groups in several places maps to the union of their fields.
///
/// Built once a message, at first use, from the dictionary on the class path.
///
/// Thread safety: the dictionaries returned are read-only once built; [#of] may be called from any
/// thread.
final class FixGroupFields {

    /// The venue's FIX 4.4 dictionary, as packaged with this module.
    static final String DICTIONARY = "/artio/FIX44.xml";

    private static final Map<String, Map<Integer, Set<Integer>>> BY_MESSAGE = new HashMap<>();

    private FixGroupFields() { }

    /// The groups of a message, as an Artio dictionary.
    ///
    /// @param messageName the message's name in the dictionary, e.g. `QuoteRequest`
    /// @return a new dictionary mapping each group's NumInGroup tag to its fields
    /// @throws IllegalStateException if the dictionary cannot be read or has no such message
    static LongDictionary of(final String messageName) {
        LongDictionary dictionary = new LongDictionary();
        for (final Map.Entry<Integer, Set<Integer>> group : groups(messageName).entrySet()) {
            for (final int field : group.getValue()) {
                dictionary.put(group.getKey(), field);
            }
        }
        return dictionary;
    }

    /// The groups of a message: each NumInGroup tag and its fields.
    ///
    /// @param messageName the message's name in the dictionary
    /// @return the groups, read-only
    /// @throws IllegalStateException if the dictionary cannot be read or has no such message
    static synchronized Map<Integer, Set<Integer>> groups(final String messageName) {
        Map<Integer, Set<Integer>> groups = BY_MESSAGE.get(messageName);
        if (groups == null) {
            groups = Map.copyOf(read(messageName));
            BY_MESSAGE.put(messageName, groups);
        }
        return groups;
    }

    private static Map<Integer, Set<Integer>> read(final String messageName) {
        Document doc = parse();
        Map<String, Integer> numbers = new HashMap<>();
        Map<String, Element> components = new HashMap<>();
        Element message = null;
        NodeList all = doc.getDocumentElement().getChildNodes();
        for (int i = 0; i < all.getLength(); i++) {
            if (!(all.item(i) instanceof Element section)) {
                continue;
            }
            for (final Element e : children(section)) {
                String name = e.getAttribute("name");
                switch (section.getTagName()) {
                    case "fields" -> numbers.put(name, Integer.parseInt(e.getAttribute("number")));
                    case "components" -> components.put(name, e);
                    case "messages" -> {
                        if (name.equals(messageName)) {
                            message = e;
                        }
                    }
                    default -> {
                        // header and trailer: not groups of the message
                    }
                }
            }
        }
        if (message == null) {
            throw new IllegalStateException("No message " + messageName + " in " + DICTIONARY);
        }
        Map<Integer, Set<Integer>> groups = new HashMap<>();
        members(message, numbers, components, groups, new HashSet<>());
        return groups;
    }

    /// The tags directly in `element` (its fields, its components' members and the NumInGroup tags of
    /// its groups), recording each group met in `groups` as it goes.
    private static Set<Integer> members(final Element element, final Map<String, Integer> numbers,
                                        final Map<String, Element> components,
                                        final Map<Integer, Set<Integer>> groups, final Set<String> expanding) {
        Set<Integer> tags = new HashSet<>();
        for (final Element child : children(element)) {
            String name = child.getAttribute("name");
            switch (child.getTagName()) {
                case "field" -> tags.add(number(numbers, name));
                case "group" -> {
                    int tag = number(numbers, name);
                    tags.add(tag);
                    Set<Integer> fields = members(child, numbers, components, groups, expanding);
                    groups.computeIfAbsent(tag, k -> new HashSet<>()).addAll(fields);
                }
                case "component" -> {
                    Element component = components.get(name);
                    if (component == null) {
                        throw new IllegalStateException("No component " + name + " in " + DICTIONARY);
                    }
                    if (expanding.add(name)) {
                        tags.addAll(members(component, numbers, components, groups, expanding));
                        expanding.remove(name);
                    }
                }
                default -> {
                    // not a member
                }
            }
        }
        return tags;
    }

    private static int number(final Map<String, Integer> numbers, final String name) {
        Integer number = numbers.get(name);
        if (number == null) {
            throw new IllegalStateException("No field " + name + " in " + DICTIONARY);
        }
        return number;
    }

    private static Iterable<Element> children(final Element parent) {
        List<Element> elements = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element e) {
                elements.add(e);
            }
        }
        return elements;
    }

    private static Document parse() {
        try (InputStream in = FixGroupFields.class.getResourceAsStream(DICTIONARY)) {
            if (in == null) {
                throw new IllegalStateException("No FIX dictionary " + DICTIONARY + " on the class path");
            }
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            DocumentBuilder builder = factory.newDocumentBuilder();
            return builder.parse(in);
        } catch (final IOException | SAXException | ParserConfigurationException e) {
            throw new IllegalStateException("Cannot read the FIX dictionary " + DICTIONARY, e);
        }
    }
}
