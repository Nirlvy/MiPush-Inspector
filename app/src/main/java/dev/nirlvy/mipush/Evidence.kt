package dev.nirlvy.mipush

import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

enum class Registration(val label: String) {
    HISTORY("曾注册"), ABSENT("未发现"), UNREADABLE("不可读取")
}

enum class Finding(val registration: Registration, val detail: String) {
    VALID(Registration.HISTORY, "存在非空 regId，valid = true"),
    INVALID(Registration.HISTORY, "存在非空 regId，valid = false（本地已标记失效）"),
    UNSPECIFIED(Registration.HISTORY, "存在非空 regId，文件未记载 valid"),
    EMPTY(Registration.ABSENT, "已读取标准文件，未发现非空 regId"),
    MISSING(Registration.ABSENT, "应用目录可访问，未发现标准文件"),
    NO_ROOT(Registration.UNREADABLE, "Root 助手不可用或扫描中断"),
    DIRECTORY_MISSING(Registration.UNREADABLE, "Root 视图内未找到应用数据目录（ENOENT）"),
    DENIED(Registration.UNREADABLE, "系统拒绝了只读访问（EACCES / EPERM）"),
    UNSUPPORTED_PATH(Registration.UNREADABLE, "系统未报告受支持的默认数据目录"),
    OWNER_MISMATCH(Registration.UNREADABLE, "目录或文件的属主与应用 UID 不一致"),
    UNSAFE_TYPE(Registration.UNREADABLE, "路径含符号链接、非预期文件类型或多重硬链接"),
    ACCESS(Registration.UNREADABLE, "应用目录或标准文件无法安全读取"),
    EMPTY_FILE(Registration.UNREADABLE, "标准文件为空（0 字节）"),
    TOO_LARGE(Registration.UNREADABLE, "标准文件超过 256 KiB 读取上限"),
    FORMAT(Registration.UNREADABLE, "无法按标准 MiPush 偏好文件解析"),
    BACKUP(Registration.UNREADABLE, "存在偏好备份，当前快照不确定")
}

data class Observation(val finding: Finding, val prefsModifiedAtMillis: Long? = null)

/** Accept only direct, typed SharedPreferences entries. Consume the entire document before deciding. */
fun inspectPreferences(input: InputStream, parser: XmlPullParser): Finding {
    var idPresent: Boolean? = null
    var valid: Boolean? = null
    var sawMap = false
    var closedMap = false
    return try {
        if (parser.getFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL)) {
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        }
        val xml = decodeStrictUtf8Xml(input) ?: return Finding.FORMAT
        if (!hasOnlyValidXmlCharsAndRefs(xml)) return Finding.FORMAT
        parser.setInput(StringReader(xml))
        while (true) {
            when (parser.nextToken()) {
                XmlPullParser.DOCDECL -> return Finding.FORMAT
                XmlPullParser.ENTITY_REF ->
                    if (parser.depth < 2 || !isValidXmlEntityRef(parser.name)) return Finding.FORMAT
                XmlPullParser.END_TAG -> if (parser.depth == 1 && parser.name == "map") closedMap = true
                XmlPullParser.TEXT, XmlPullParser.CDSECT ->
                    if (parser.depth <= 1 && !parser.isWhitespace) return Finding.FORMAT
                XmlPullParser.START_TAG -> {
                    if (parser.depth == 1) {
                        if (sawMap || parser.name != "map") return Finding.FORMAT
                        sawMap = true
                    }
                    if (parser.depth == 2) {
                        when (parser.getAttributeValue(null, "name")) {
                            "regId" -> {
                                if (idPresent != null || parser.name != "string") return Finding.FORMAT
                                idPresent = readNonBlankEntry(parser) ?: return Finding.FORMAT
                            }
                            "valid" -> {
                                if (valid != null || parser.name != "boolean") return Finding.FORMAT
                                valid = parser.getAttributeValue(null, "value")?.toBooleanStrictOrNull()
                                    ?: return Finding.FORMAT
                                if (readNonBlankEntry(parser) != false) return Finding.FORMAT
                            }
                        }
                    }
                }
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        when {
            !closedMap -> Finding.FORMAT
            idPresent != true -> Finding.EMPTY
            valid == true -> Finding.VALID
            valid == false -> Finding.INVALID
            else -> Finding.UNSPECIFIED
        }
    } catch (_: Exception) {
        Finding.FORMAT
    }
}

private fun decodeStrictUtf8Xml(input: InputStream): String? {
    val bytes = input.readBytes()
    var offset = 0
    if (bytes.hasUtf8BomAt(0)) {
        offset = 3
        if (bytes.hasUtf8BomAt(offset)) return null
    }
    if (offset >= bytes.size) return null
    val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
}

private fun ByteArray.hasUtf8BomAt(offset: Int): Boolean =
    size - offset >= 3 &&
        this[offset] == 0xEF.toByte() &&
        this[offset + 1] == 0xBB.toByte() &&
        this[offset + 2] == 0xBF.toByte()

private fun isLegalXmlChar(codePoint: Int): Boolean =
    codePoint == 0x9 || codePoint == 0xA || codePoint == 0xD ||
        codePoint in 0x20..0xD7FF || codePoint in 0xE000..0xFFFD || codePoint in 0x10000..0x10FFFF

/** Reject illegal XML 1.0 characters and disallowed entity references, including inside attributes. */
private fun hasOnlyValidXmlCharsAndRefs(xml: String): Boolean {
    var i = 0
    var inTag = false
    var quote = '\u0000'
    while (i < xml.length) {
        val cp = xml.codePointAt(i)
        if (!isLegalXmlChar(cp)) return false
        if (!inTag) {
            when {
                xml.startsWith("<![CDATA[", i) -> {
                    val end = xml.indexOf("]]>", i + 9)
                    if (end < 0 || !allLegalXmlChars(xml, i + 9, end)) return false
                    i = end + 3
                    continue
                }
                xml.startsWith("<!--", i) -> {
                    val end = xml.indexOf("-->", i + 4)
                    if (end < 0 || !allLegalXmlChars(xml, i + 4, end)) return false
                    i = end + 3
                    continue
                }
                xml.startsWith("<?", i) -> {
                    val end = xml.indexOf("?>", i + 2)
                    if (end < 0 || !allLegalXmlChars(xml, i + 2, end)) return false
                    i = end + 2
                    continue
                }
                xml[i] == '<' -> {
                    inTag = true
                    i++
                    continue
                }
                xml[i] == '&' -> {
                    val next = consumeValidEntityRef(xml, i) ?: return false
                    i = next
                    continue
                }
            }
        } else {
            val ch = xml[i]
            if (quote == '\u0000') {
                if (ch == '"' || ch == '\'') quote = ch
                else if (ch == '>') inTag = false
            } else {
                if (ch == quote) quote = '\u0000'
                else if (ch == '&') {
                    val next = consumeValidEntityRef(xml, i) ?: return false
                    i = next
                    continue
                }
            }
        }
        i += Character.charCount(cp)
    }
    return true
}

private fun allLegalXmlChars(xml: String, start: Int, end: Int): Boolean {
    var i = start
    while (i < end) {
        val cp = xml.codePointAt(i)
        if (!isLegalXmlChar(cp)) return false
        i += Character.charCount(cp)
    }
    return true
}

private fun consumeValidEntityRef(xml: String, ampIndex: Int): Int? {
    val semi = xml.indexOf(';', ampIndex + 1)
    if (semi <= ampIndex + 1) return null
    val name = xml.substring(ampIndex + 1, semi)
    return if (isValidXmlEntityRef(name)) semi + 1 else null
}

/** Return null for malformed entries. Only keep whether any content was nonblank. */
private fun readNonBlankEntry(parser: XmlPullParser): Boolean? {
    var nonBlank = false
    while (true) {
        when (parser.nextToken()) {
            XmlPullParser.END_TAG -> if (parser.depth == 2) return nonBlank
            XmlPullParser.START_TAG, XmlPullParser.DOCDECL, XmlPullParser.END_DOCUMENT -> return null
            XmlPullParser.TEXT, XmlPullParser.CDSECT -> if (parser.text.isNotBlank()) nonBlank = true
            XmlPullParser.ENTITY_REF -> {
                val name = parser.name ?: return null
                if (!isValidXmlEntityRef(name)) return null
                if (isNonWhitespaceEntityRef(name)) nonBlank = true
            }
        }
    }
}

private fun isValidXmlEntityRef(name: String?): Boolean = when (name) {
    "amp", "lt", "gt", "quot", "apos" -> true
    null -> false
    else -> xmlEntityCodePoint(name) != null
}

private fun isNonWhitespaceEntityRef(name: String): Boolean {
    val codePoint = xmlEntityCodePoint(name) ?: return true // A validated predefined entity.
    return codePoint > Char.MAX_VALUE.code || !codePoint.toChar().isWhitespace()
}

private fun xmlEntityCodePoint(name: String): Int? {
    if (!name.startsWith('#')) return null
    val hex = name.startsWith("#x")
    val first = if (hex) 2 else 1
    val radix = if (hex) 16 else 10
    if (name.length <= first) return null
    var codePoint = 0
    for (index in first until name.length) {
        val char = name[index]
        val digit = when {
            char in '0'..'9' -> char - '0'
            hex && char in 'a'..'f' -> char - 'a' + 10
            hex && char in 'A'..'F' -> char - 'A' + 10
            else -> return null
        }
        if (codePoint > (0x10FFFF - digit) / radix) return null
        codePoint = codePoint * radix + digit
    }
    return codePoint.takeIf(::isLegalXmlChar)
}

val sdkComponents = setOf(
    "com.xiaomi.mipush.sdk.PushMessageHandler",
    "com.xiaomi.mipush.sdk.MessageHandleService",
    "com.xiaomi.push.service.XMPushService",
    "com.xiaomi.push.service.XMJobService",
    "com.xiaomi.push.service.receivers.PingReceiver",
    "com.xiaomi.mipush.sdk.NotificationClickedActivity"
)
const val XMSF = "com.xiaomi.xmsf"
val frameworkServices = setOf(
    "com.xiaomi.push.service.XMPushService",
    "com.xiaomi.xmsf.push.service.XMPushService"
)
