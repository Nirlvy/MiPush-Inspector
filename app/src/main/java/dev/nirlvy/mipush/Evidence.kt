package dev.nirlvy.mipush

import org.xmlpull.v1.XmlPullParser
import java.io.InputStream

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
    FORMAT(Registration.UNREADABLE, "文件不完整、格式异常或超过读取上限"),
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
        parser.setInput(input, "UTF-8")
        while (true) {
            when (parser.nextToken()) {
                XmlPullParser.DOCDECL, XmlPullParser.ENTITY_REF -> return Finding.FORMAT
                XmlPullParser.END_TAG -> if (parser.depth == 1 && parser.name == "map") closedMap = true
                XmlPullParser.TEXT -> if (parser.depth <= 1 && !parser.isWhitespace) return Finding.FORMAT
                XmlPullParser.START_TAG -> {
                    if (parser.depth == 1) {
                        if (sawMap || parser.name != "map") return Finding.FORMAT
                        sawMap = true
                    }
                    if (parser.depth == 2) {
                        when (parser.getAttributeValue(null, "name")) {
                            "regId" -> {
                                if (idPresent != null || parser.name != "string") return Finding.FORMAT
                                idPresent = parser.nextText().isNotBlank()
                            }
                            "valid" -> {
                                if (valid != null || parser.name != "boolean") return Finding.FORMAT
                                valid = parser.getAttributeValue(null, "value")?.toBooleanStrictOrNull()
                                    ?: return Finding.FORMAT
                                if (parser.nextText().isNotBlank()) return Finding.FORMAT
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
