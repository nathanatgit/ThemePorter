package com.nathanhanapps.nebulaThemePorter.core

import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Document
import org.xml.sax.InputSource

/** DOM parsing with DTDs and external entities disabled; theme and icon pack XML is untrusted input. */
internal object SafeXml {
    fun parse(xml: String): Document {
        val text = xml.trimStart('﻿', ' ', '\n', '\r', '\t')
        require(!text.contains("<!DOCTYPE", ignoreCase = true) && !text.contains("<!ENTITY", ignoreCase = true)) {
            "XML with a document type declaration is not supported."
        }
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
        runCatching { factory.isXIncludeAware = false }
        runCatching { factory.setExpandEntityReferences(false) }
        setFeature(factory, XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeature(factory, "http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature(factory, "http://xml.org/sax/features/external-general-entities", false)
        setFeature(factory, "http://xml.org/sax/features/external-parameter-entities", false)
        return factory.newDocumentBuilder().parse(InputSource(StringReader(text)))
    }

    private fun setFeature(factory: DocumentBuilderFactory, name: String, value: Boolean) {
        try {
            factory.setFeature(name, value)
        } catch (_: Exception) {
            // Android's XML providers support different feature sets; the DOCTYPE check above still applies.
        }
    }
}
