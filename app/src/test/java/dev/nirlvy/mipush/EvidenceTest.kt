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
        for (finding in listOf(Finding.NO_ROOT, Finding.ACCESS, Finding.BACKUP, Finding.FORMAT))
            assertEquals(Registration.UNREADABLE, finding.registration)
    }
}
