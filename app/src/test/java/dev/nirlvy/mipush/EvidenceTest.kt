package dev.nirlvy.mipush

import org.junit.Assert.assertEquals
import org.junit.Test
import org.kxml2.io.KXmlParser

class EvidenceTest {
    private fun read(xml: String) = inspectPreferences(xml.byteInputStream(), KXmlParser())
    private val id = """<string name="regId">synthetic-id</string>"""
    private fun flag(value: String) = """<boolean name="valid" value="$value" />"""

    @Test fun storedIdAndFlagAreIndependent() {
        assertEquals(Finding.VALID, read("<map>$id${flag("true")}</map>"))
        assertEquals(Finding.INVALID, read("<map>${flag("false")}$id</map>"))
        assertEquals(Finding.UNSPECIFIED, read("<map>$id</map>"))
    }

    @Test fun metadataAndEmptyIdsDoNotQualify() {
        assertEquals(Finding.EMPTY, read("<map/>"))
        assertEquals(Finding.EMPTY, read("""<map><string name="regId">  </string>${flag("true")}</map>"""))
        assertEquals(Finding.EMPTY, read("""<map><string name="appToken">synthetic</string></map>"""))
        assertEquals(Finding.EMPTY, read("""<map><map name="other">$id</map></map>"""))
    }

    @Test fun standardEntitiesInHybridMetadataDoNotAffectRegistration() {
        val hybrid = """<string name="hybrid_app_info">{&quot;k&quot;:&quot;v&quot;}&#10;</string>"""
        assertEquals(Finding.VALID, read("<map>$id${flag("true")}$hybrid</map>"))
        assertEquals(Finding.EMPTY, read("<map>$hybrid</map>"))
        val supplementary = """<string name="hybrid_app_info">&#x1F600;</string>"""
        assertEquals(Finding.VALID, read("<map>$id${flag("true")}$supplementary</map>"))
    }

    @Test fun regIdUsesDecodedEntityWhitespace() {
        fun readId(text: String) = read("""<map><string name="regId">$text</string></map>""")
        assertEquals(Finding.EMPTY, readId("&#10;"))
        assertEquals(Finding.EMPTY, readId("&#9;&#13;&#32;<![CDATA[ ]]>"))
        assertEquals(Finding.UNSPECIFIED, readId("&amp;"))
        assertEquals(Finding.UNSPECIFIED, readId(" &#x1F600; "))
        assertEquals(Finding.UNSPECIFIED, readId("<![CDATA[synthetic-id]]>"))
    }

    @Test fun booleanContentAllowsOnlyWhitespace() {
        fun readFlag(text: String) = read("""<map>$id<boolean name="valid" value="true">$text</boolean></map>""")
        assertEquals(Finding.VALID, readFlag(" &#xA;<![CDATA[ ]]>"))
        for (content in listOf("&amp;", "&xxe;", "&#0;", "<string/>")) {
            assertEquals(content, Finding.FORMAT, readFlag(content))
        }
    }

    @Test fun rejectsInvalidEntitiesAndEntitiesOutsideEntries() {
        for (entity in listOf("&xxe;", "&AMP;", "&#X41;", "&#0;", "&#x08;", "&#xFFFF;", "&#xD800;",
            "&#x110000;", "&#9999999999999;", "&#;", "&#x;", "&#١;")) {
            for (name in listOf("hybrid_app_info", "regId")) {
                assertEquals(entity, Finding.FORMAT, read("""<map><string name="$name">$entity</string></map>"""))
            }
        }
        for (xml in listOf("<map>&#10;$id</map>", "&amp;<map/>", "<map/>&#32;")) {
            assertEquals(xml, Finding.FORMAT, read(xml))
        }
        assertEquals(Finding.VALID, read("""<map>$id${flag("true")}<string name="a&amp;b">ok</string></map>"""))
        for (badAttr in listOf("""<string name="&#0;"/>""", """<string name="&custom;"/>""", """<string name='&#0;'/>""")) {
            assertEquals(badAttr, Finding.FORMAT, read("<map>$id$badAttr</map>"))
        }
    }

    @Test fun rejectsIllegalXmlCharactersAndMalformedUtf8() {
        for (badChar in listOf("\u0000", "\uFFFF", "\u0008")) {
            assertEquals(Finding.FORMAT, read("""<map><string name="regId">$badChar</string></map>"""))
            assertEquals(Finding.FORMAT, read("""<map>$id<string name="other">$badChar</string></map>"""))
        }
        val badUtf8 = """<map><string name="regId">""".toByteArray() + byteArrayOf(0xFF.toByte()) + "</string></map>".toByteArray()
        assertEquals(Finding.FORMAT, inspectPreferences(badUtf8.inputStream(), KXmlParser()))
    }

    @Test fun stripsOnlyOneLeadingUtf8Bom() {
        val bom = "\uFEFF"
        val xml = "<map>$id${flag("true")}</map>"
        val declaration = """<?xml version="1.0" encoding="UTF-8"?>"""
        assertEquals(Finding.VALID, read("$bom$xml"))
        assertEquals(Finding.VALID, read("$bom$declaration$xml"))
        assertEquals(Finding.FORMAT, read("$bom$bom$xml"))
        assertEquals(Finding.FORMAT, read("$bom$bom$declaration$xml"))
        assertEquals(Finding.FORMAT, read(bom))
    }

    @Test fun ambiguousOrDamagedPreferencesAreUnreadable() {
        for (xml in listOf("<map>$id", "<string/>", "<map>$id$id</map>",
            "<map>$id${flag("maybe")}</map>", "<map>$id${flag("true")}${flag("false")}</map>",
            """<map><boolean name="regId" value="true"/></map>""",
            "<!DOCTYPE map><map>$id</map>", "<map>$id</map><map/>")) {
            assertEquals(xml, Finding.FORMAT, read(xml))
        }
    }

    @Test fun missingEvidenceAndFailedInspectionStayDistinct() {
        assertEquals(Registration.ABSENT, Finding.MISSING.registration)
        for (finding in listOf(Finding.NO_ROOT, Finding.ACCESS, Finding.BACKUP, Finding.FORMAT,
            Finding.EMPTY_FILE, Finding.TOO_LARGE))
            assertEquals(Registration.UNREADABLE, finding.registration)
    }
}
