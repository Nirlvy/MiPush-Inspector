package dev.nirlvy.mipush

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ProbeProtocolTest {
    private val pkg = "dev.test.app"
    private val expected = setOf(pkg)
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = Instant.parse("2026-01-01T03:04:05Z").toEpochMilli()

    @Test fun scanAcceptsLegacyAndTimestampedHistory() {
        assertEquals(pkg to Observation(Finding.VALID), parseScanLine("$pkg\tVALID", expected))
        assertEquals(pkg to Observation(Finding.INVALID, now), parseScanLine("$pkg\tINVALID\t$now", expected))
    }

    @Test fun scanRejectsUnexpectedPackagesAndMalformedFindings() {
        for (line in listOf("", pkg, "unexpected\tVALID", "$pkg\tBAD", "$pkg\tVALID\t$now\textra")) {
            assertNull(parseScanLine(line, expected))
        }
    }

    @Test fun scanRetainsFindingWhenTimestampIsUnusable() {
        for (time in listOf("", "oops", "0", "-1", "9223372036854775808")) {
            assertEquals(pkg to Observation(Finding.UNSPECIFIED), parseScanLine("$pkg\tUNSPECIFIED\t$time", expected))
        }
        for (finding in listOf(Finding.EMPTY, Finding.BACKUP, Finding.ACCESS)) {
            assertEquals(pkg to Observation(finding), parseScanLine("$pkg\t${finding.name}\t$now", expected))
        }
    }

    @Test fun clearParsesCountsAndOptionalDetail() {
        assertEquals(ClearResponse(pkg, ClearStatus.CLEARED, 2), parseClearLine("$pkg\tCLEARED\t2", pkg))
        assertEquals(ClearResponse(pkg, ClearStatus.ALREADY_ABSENT, 0), parseClearLine("$pkg\tALREADY_ABSENT\t0", pkg))
        assertEquals(ClearResponse(pkg, ClearStatus.PARTIAL, 1, "errno=13"), parseClearLine("$pkg\tPARTIAL\t1\terrno=13", pkg))
        for (status in ClearStatus.entries.drop(3)) {
            assertEquals(ClearResponse(pkg, status, 0), parseClearLine("$pkg\t${status.name}\t0", pkg))
        }
    }

    @Test fun clearRejectsMalformedReplies() {
        for (line in listOf("unexpected\tCLEARED\t2", "$pkg\tCLEARED\t-1", "$pkg\tCLEARED",
            "$pkg\tCLEARED\ttwo", "$pkg\tINVALID\t0", "$pkg\tPARTIAL\t1\tdetail\textra")) {
            assertNull(parseClearLine(line, pkg))
        }
    }

    @Test fun timestampsUseTheLocalCalendarYear() {
        val sameYear = Instant.parse("2025-12-31T17:00:00Z").toEpochMilli()
        val previousYear = Instant.parse("2025-12-31T15:00:00Z").toEpochMilli()
        assertEquals(FormattedTime("2026-01-01 01:00:00", "01-01 01:00", "10 小时前"),
            formatPrefsTimestamp(sameYear, zone, now))
        assertEquals(FormattedTime("2025-12-31 23:00:00", "2025-12-31", "12 小时前"),
            formatPrefsTimestamp(previousYear, zone, now))
    }

    @Test fun timestampsUseRelativeThresholdsAndHandleFutureOrMissingTime() {
        val day = 86_400_000L
        for ((elapsed, expected) in listOf(
            -1L to "", 0L to "刚刚", 59_999L to "刚刚", 120_000L to "2 分钟前", 3_600_000L to "1 小时前",
            day to "1 天前", 29 * day to "29 天前", 30 * day to "1 个月前", 365 * day to "1 年前"
        )) {
            assertEquals(expected, formatPrefsTimestamp(now - elapsed, zone, now)?.relative)
        }
        assertNull(formatPrefsTimestamp(null, zone, now))
    }

    private val header = "ACTIVITY MANAGER SERVICES (dumpsys activity services)"

    @Test fun appOpsReadsExplicitPackageModesAndIgnoresTiming() {
        val op = "POST_NOTIFICATION"
        for ((value, mode) in listOf(
            "allow; time=+1m ago" to AppOpsMode.ALLOW,
            "ignore; rejectTime=+2m ago" to AppOpsMode.IGNORE,
            "deny time=+3m ago" to AppOpsMode.DENY,
            "default" to AppOpsMode.DEFAULT
        )) {
            assertEquals(value, mode, parseAppOpsMode("  $op: $value\r\nDefault mode: allow", op))
        }
        assertEquals(AppOpsMode.ALLOW, parseAppOpsMode("$op: allow\nDefault mode: foreground", op))
    }

    @Test fun appOpsGivesUidOverridePrecedenceOverPackageMode() {
        val op = "RUN_ANY_IN_BACKGROUND"
        assertEquals(AppOpsMode.IGNORE, parseAppOpsMode("Uid mode: ignore\n$op: default", op))
        assertEquals(AppOpsMode.IGNORE, parseAppOpsMode("Uid mode: $op: ignore\n$op: allow", op))
        assertEquals(AppOpsMode.ALLOW, parseAppOpsMode("Uid mode: $op: allow; time=+1m ago", op))
        assertEquals(AppOpsMode.ALLOW, parseAppOpsMode("Uid mode: allow time=12:00", op))
        assertEquals(AppOpsMode.ALLOW, parseAppOpsMode("Uid mode: $op: allow\n$op: deny", op))
        assertEquals(AppOpsMode.DENY, parseAppOpsMode("Uid mode: $op: default\n$op: deny", op))
        assertEquals(AppOpsMode.DEFAULT, parseAppOpsMode("Uid mode: default", op))
    }

    @Test fun appOpsDistinguishesNoRecordsFromDefaultAndUnavailable() {
        val op = "POST_NOTIFICATION"
        assertEquals(AppOpsMode.NO_OPS, parseAppOpsMode("  nO oPeRaTiOnS.  ", op))
        assertEquals(AppOpsMode.NO_OPS, parseAppOpsMode("No operations.\nDefault mode: allow", op))
        assertEquals(AppOpsMode.DEFAULT, parseAppOpsMode("Default mode: allow", op))
        for (output in listOf("", "garbage", "RUN_ANY_IN_BACKGROUND: allow",
            "Uid mode: RUN_ANY_IN_BACKGROUND: allow", "${op}_EXTRA: allow", "$op: foreground",
            "Uid mode: foreground", "Permission denied", "$op: allow\nPermission Denial: appops",
            "Error: Unknown operation string: $op")) {
            assertEquals(output, AppOpsMode.UNAVAILABLE, parseAppOpsMode(output, op))
        }
    }

    @Test fun standbyBucketParsesOnlyKnownWholeIntegers() {
        for ((value, bucket) in mapOf(
            5 to StandbyBucket.EXEMPTED, 10 to StandbyBucket.ACTIVE, 20 to StandbyBucket.WORKING_SET,
            30 to StandbyBucket.FREQUENT, 40 to StandbyBucket.RARE, 45 to StandbyBucket.RESTRICTED,
            50 to StandbyBucket.NEVER
        )) {
            assertEquals(bucket, parseStandbyBucket("  $value\r\n"))
        }
        for (output in listOf("", "60", "0", "active", "10 20", "10\n20", "10.0", "bucket: 10")) {
            assertNull(output, parseStandbyBucket(output))
        }
    }

    @Test fun xmsfRecognizesActiveServicesForTheRequestedUser() {
        for (name in frameworkServices + ".push.service.XMPushService") {
            val dump = "$header\n User 0 active services:\n  * ServiceRecord{c9f8 u0 $XMSF/$name}\n    app=ProcessRecord"
            assertEquals(ServiceState.OBSERVED, parseXmsfServiceDump(dump, 0))
            assertEquals(ServiceState.NOT_OBSERVED, parseXmsfServiceDump(dump, 10))
        }
    }

    @Test fun xmsfIgnoresUnrelatedOrNonActiveServices() {
        val dump = """
            $header
             User 0 active services:
              * ServiceRecord{e142 u0 $XMSF/.AnotherService}
             Restarting services:
              * Restarting ServiceRecord{c9f8 u0 $XMSF/.push.service.XMPushService}
             Historical services:
              * ServiceRecord{8666 u0 $XMSF/.push.service.XMPushService}
        """.trimIndent()
        assertEquals(ServiceState.NOT_OBSERVED, parseXmsfServiceDump(dump, 0))
        assertEquals(ServiceState.NOT_OBSERVED, parseXmsfServiceDump("$header\n (nothing)", 0))
    }

    @Test fun xmsfRejectsUnrecognizedOrDeniedOutput() {
        for (output in listOf("", "Permission Denial: can't dump ActivityManager", "$header\n User 0 active services:",
            "User 0 active services:\n * ServiceRecord{c9f8 u0 $XMSF/.push.service.XMPushService}")) {
            assertEquals(ServiceState.UNAVAILABLE, parseXmsfServiceDump(output, 0))
        }
    }
}
