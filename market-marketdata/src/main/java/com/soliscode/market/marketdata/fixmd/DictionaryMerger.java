/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/// Boot-time-only FIX dictionary merger.
///
/// `identity` wraps a standalone base dictionary; `merge` combines a base + overlay
/// per the F-038 §6.2 merge algorithm — every overlay tag must be additive (EXT-4
/// disallows overrides). Validation:
///
///   - Malformed XML in either source raises `IllegalArgumentException` (mapped to
///     the platform's DIC-2 boot-failure path by the caller).
///   - Any tag in the overlay whose `number` already exists in the base raises
///     `IllegalArgumentException` (EXT-4 tag-conflict).
///
/// This class is not on the matching dispatch hot path; allocation freely allowed.
public final class DictionaryMerger {

    private final DocumentBuilderFactory builderFactory;
    private final TransformerFactory transformerFactory;

    /// Creates a merger with a hardened, XXE-safe XML parser configuration.
    public DictionaryMerger() {
        this.builderFactory = DocumentBuilderFactory.newInstance();
        try {
            this.builderFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            this.builderFactory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            this.builderFactory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        } catch (final ParserConfigurationException ex) {
            throw new IllegalStateException("DocumentBuilderFactory does not support secure-processing features", ex);
        }
        this.builderFactory.setXIncludeAware(false);
        this.builderFactory.setExpandEntityReferences(false);
        this.transformerFactory = TransformerFactory.newInstance();
    }

    /// Wraps a base-only dictionary without modification.
    ///
    /// @param base       the base dictionary XML stream
    /// @param formatId   the plugin's `formatId`
    /// @return a [MergedDictionaryXml] holding the base bytes
    public MergedDictionaryXml identity(final InputStream base, final String formatId) {
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(formatId, "formatId");
        final byte[] bytes = readAll(base);
        final Document doc = parse(bytes);
        final int tagCount = countFields(doc);
        return new MergedDictionaryXml(formatId, bytes, tagCount, 0, List.of());
    }

    /// Merges an overlay dictionary into a base dictionary.
    ///
    /// @param base             the base dictionary XML stream
    /// @param overlay          the overlay dictionary XML stream
    /// @param overlayFormatId  the overlay plugin's `formatId`
    /// @param baseFormatId     the base plugin's `formatId`
    /// @return the merged dictionary
    public MergedDictionaryXml merge(
            final InputStream base,
            final InputStream overlay,
            final String overlayFormatId,
            final String baseFormatId) {
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(overlay, "overlay");
        Objects.requireNonNull(overlayFormatId, "overlayFormatId");
        Objects.requireNonNull(baseFormatId, "baseFormatId");

        final byte[] baseBytes = readAll(base);
        final byte[] overlayBytes = readAll(overlay);
        final Document baseDoc = parse(baseBytes);
        final Document overlayDoc = parse(overlayBytes);

        final int baseTagCount = countFields(baseDoc);
        final MergeResult result = applyOverlay(baseDoc, overlayDoc, overlayFormatId, baseFormatId);

        final byte[] mergedBytes = serialize(baseDoc);
        return new MergedDictionaryXml(overlayFormatId, mergedBytes,
                baseTagCount, result.overlayAddedTagCount(), result.appliedMessageExtensions());
    }

    private static byte[] readAll(final InputStream in) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buf = new byte[8192];
        int n;
        try {
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } catch (final IOException ex) {
            throw new IllegalArgumentException("Failed to read dictionary XML", ex);
        }
        if (out.size() == 0) {
            throw new IllegalArgumentException("Dictionary XML stream is empty");
        }
        return out.toByteArray();
    }

    private Document parse(final byte[] bytes) {
        try {
            final DocumentBuilder builder = builderFactory.newDocumentBuilder();
            return builder.parse(new ByteArrayInputStream(bytes));
        } catch (final ParserConfigurationException | SAXException | IOException ex) {
            throw new IllegalArgumentException("Malformed dictionary XML", ex);
        }
    }

    private byte[] serialize(final Document doc) {
        try {
            final Transformer transformer = transformerFactory.newTransformer();
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no");
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            transformer.transform(new DOMSource(doc), new StreamResult(out));
            return out.toByteArray();
        } catch (final TransformerException ex) {
            throw new IllegalStateException("Failed to serialize merged dictionary", ex);
        }
    }

    private static int countFields(final Document doc) {
        final NodeList fields = doc.getElementsByTagName("field");
        return fields.getLength();
    }

    private static MergeResult applyOverlay(
            final Document baseDoc,
            final Document overlayDoc,
            final String overlayFormatId,
            final String baseFormatId) {
        final NodeList baseFields = baseDoc.getElementsByTagName("field");
        final HashSet<Integer> existingTags = new HashSet<>(baseFields.getLength());
        for (int i = 0; i < baseFields.getLength(); i++) {
            final Element fld = (Element) baseFields.item(i);
            existingTags.add(Integer.parseInt(fld.getAttribute("number")));
        }

        final Element baseFieldsRoot = (Element) baseDoc.getElementsByTagName("fields").item(0);
        if (baseFieldsRoot == null) {
            throw new IllegalArgumentException("Base dictionary missing <fields> root");
        }

        int added = 0;
        final NodeList overlayFields = overlayDoc.getElementsByTagName("field");
        for (int i = 0; i < overlayFields.getLength(); i++) {
            final Element fld = (Element) overlayFields.item(i);
            final int tag = Integer.parseInt(fld.getAttribute("number"));
            if (existingTags.contains(tag)) {
                throw new IllegalArgumentException(
                        "Overlay '" + overlayFormatId + "' redefines tag " + tag
                                + " already present in base '" + baseFormatId + "' (EXT-4)");
            }
            final Element imported = (Element) baseDoc.importNode(fld, true);
            baseFieldsRoot.appendChild(imported);
            existingTags.add(tag);
            added++;
        }

        final List<String> applied = new ArrayList<>();
        final NodeList overlayMsgs = overlayDoc.getElementsByTagName("message");
        for (int i = 0; i < overlayMsgs.getLength(); i++) {
            final Element msg = (Element) overlayMsgs.item(i);
            applied.add(msg.getAttribute("name"));
        }

        return new MergeResult(added, applied);
    }

    private record MergeResult(int overlayAddedTagCount, List<String> appliedMessageExtensions) { }
}
