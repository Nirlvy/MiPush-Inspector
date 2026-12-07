package dev.nirlvy.mipush

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

private const val CHANNEL_ID = "mipush_test"
private const val MAX_QUERY_BYTES = 8 * 1024
private const val MAX_DUMP_BYTES = 512 * 1024
internal const val FRAMEWORK_DIAGNOSTIC_NOTE =
    "本页检查小米服务框架的安装状态、服务声明和当前用户的活跃服务。可单独运行「本机通知栏测试」。"
internal const val APP_DIAGNOSTIC_NOTE =
    "本页检查本机注册记录、通知权限、后台策略和小米服务框架。实际送达需由目标应用服务端发起推送后验证。"

enum class StepStatus { PASS, WARN, FAIL, INFO }
data class DiagnosticStep(val title: String, val detail: String, val status: StepStatus)
data class DiagnosticReport(
    val title: String,
    val subtitle: String,
    val steps: List<DiagnosticStep>,
    val note: String
)
data class ReceiverComponent(
    val className: String,
    val enabled: Boolean,
    val exported: Boolean,
    val permission: String?
)

@Suppress("DEPRECATION")
fun inspectAppReceivers(context: Context, pkg: String): List<ReceiverComponent> {
    val pm = context.packageManager
    val intent = Intent("com.xiaomi.mipush.RECEIVE_MESSAGE").setPackage(pkg)
    return pm.queryBroadcastReceivers(intent, PackageManager.MATCH_DISABLED_COMPONENTS).map { receiver ->
        val ai = receiver.activityInfo
        val enabled = when (pm.getComponentEnabledSetting(ComponentName(pkg, ai.name))) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> ai.enabled
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            else -> false
        }
        ReceiverComponent(ai.name, enabled && ai.applicationInfo.enabled, ai.exported, ai.permission)
    }.distinct().sortedBy { it.className }
}

private class RootQueries {
    private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    private var rootUnavailable = false

    private fun remainingNanos() = (deadline - System.nanoTime()).coerceAtLeast(0L)

    fun run(command: String, maxBytes: Int = MAX_QUERY_BYTES): String? {
        if (rootUnavailable || remainingNanos() == 0L) return null
        // The marker distinguishes a refused su request from a failed Android command.
        val marker = "ROOT\n"
        val shellCommand = """[ "$(id -u)" = 0 ] || exit 1; printf 'ROOT\n'; exec $command"""
        val process = try {
            ProcessBuilder("su", "-c", shellCommand).redirectError(File("/dev/null")).start()
        } catch (_: IOException) {
            rootUnavailable = true
            return null
        } catch (_: SecurityException) {
            rootUnavailable = true
            return null
        }
        val reader = FutureTask {
            process.inputStream.use { input ->
                val bytes = ByteArray(maxBytes + marker.length)
                var size = 0
                while (size < bytes.size) {
                    val count = input.read(bytes, size, bytes.size - size)
                    if (count < 0) break
                    size += count
                }
                if (size == bytes.size && input.read() != -1) null else String(bytes, 0, size, Charsets.UTF_8)
            }
        }
        thread(isDaemon = true, name = "mipush-root-query") { reader.run() }
        return try {
            if (!process.waitFor(remainingNanos(), TimeUnit.NANOSECONDS)) return null
            val output = reader.get(remainingNanos(), TimeUnit.NANOSECONDS) ?: return null
            if (!output.startsWith(marker)) rootUnavailable = true
            if (rootUnavailable || process.exitValue() != 0) null else output.removePrefix(marker)
        } catch (_: ExecutionException) {
            null
        } catch (_: TimeoutException) {
            null
        } finally {
            if (process.isAlive) process.destroyForcibly()
            reader.cancel(true)
        }
    }
}

fun postLocalTestNotification(context: Context): DiagnosticStep {
    val title = "本机通知栏测试"
    val manager = context.getSystemService(NotificationManager::class.java)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
        return DiagnosticStep(title, "通知权限未授予", StepStatus.WARN)
    }
    if (!manager.areNotificationsEnabled()) {
        return DiagnosticStep(title, "应用通知总开关已关闭", StepStatus.WARN)
    }
    manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "推送测试通知", NotificationManager.IMPORTANCE_HIGH))
    if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) {
        return DiagnosticStep(title, "测试通知频道已关闭", StepStatus.WARN)
    }
    val notification = Notification.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("MiPush 检测 · 本机测试")
        .setContentText("这条通知由 MiPush 检测在本机发出。")
        .setAutoCancel(true)
        .build()
    manager.notify(1, notification)
    return DiagnosticStep(title, "已提交通知，请查看通知栏", StepStatus.PASS)
}

suspend fun runFrameworkDiagnostics(context: Context, framework: FrameworkInfo): DiagnosticReport =
    withContext(Dispatchers.IO) {
        val steps = frameworkSteps(framework, RootQueries(), context.applicationInfo.uid / 100000)
        DiagnosticReport("框架诊断", "当前 Android 用户", steps, FRAMEWORK_DIAGNOSTIC_NOTE)
    }

suspend fun runAppChannelDiagnostics(context: Context, app: AppRecord, framework: FrameworkInfo): DiagnosticReport =
    withContext(Dispatchers.IO) {
        val pkg = app.pkg
        val uid = if (packageNamePattern.matches(pkg)) {
            currentPackage(context, pkg)?.applicationInfo?.uid?.takeIf { it >= 0 && it == app.uid }
        } else null
        val userId = uid?.div(100000)
        val root = RootQueries()
        fun appOps(op: String): AppOpsMode = userId
            ?.let { root.run("cmd appops get --user $it $pkg $op") }
            ?.let { parseAppOpsMode(it, op) } ?: AppOpsMode.UNAVAILABLE

        val steps = buildList {
            val registration = buildString {
                append("${app.finding.registration.label} · ${app.finding.detail}")
                formatPrefsTimestamp(app.prefsModifiedAtMillis)?.let {
                    append("\n注册文件最后修改时间：${it.full}")
                }
            }
            add(DiagnosticStep("本地注册记录", registration, StepStatus.INFO))
            add(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                targetNotificationPermission(context, pkg, uid)
            } else {
                appOpsStep("目标应用通知策略", appOps("POST_NOTIFICATION"), "AppOps 允许", "已禁止")
            })
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                add(appOpsStep("后台运行限制", appOps("RUN_ANY_IN_BACKGROUND"), "后台 AppOps 允许", "后台受限"))
                val bucket = userId?.let { root.run("am get-standby-bucket --user $it $pkg") }
                    ?.let(::parseStandbyBucket)
                add(DiagnosticStep("应用待机分组", bucket?.label ?: "无法查询", StepStatus.INFO))
            } else {
                add(DiagnosticStep("后台运行限制", "此版本不支持此项", StepStatus.INFO))
            }
            add(receiverStep(context, pkg, uid))
            addAll(frameworkSteps(framework, root, context.applicationInfo.uid / 100000))
        }
        DiagnosticReport("通道诊断", app.label, steps, APP_DIAGNOSTIC_NOTE)
    }

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun targetNotificationPermission(context: Context, pkg: String, uid: Int?): DiagnosticStep {
    val title = "目标应用通知权限"
    if (uid == null) return DiagnosticStep(title, "无法查询", StepStatus.INFO)
    val permission = context.packageManager.checkPermission(Manifest.permission.POST_NOTIFICATIONS, pkg)
    return when {
        permission == PackageManager.PERMISSION_GRANTED -> DiagnosticStep(title, "已授予", StepStatus.PASS)
        currentPackage(context, pkg)?.applicationInfo?.uid != uid -> DiagnosticStep(title, "无法查询", StepStatus.INFO)
        else -> DiagnosticStep(title, "未授予", StepStatus.WARN)
    }
}

private fun appOpsStep(title: String, mode: AppOpsMode, allowed: String, blocked: String): DiagnosticStep =
    when (mode) {
        AppOpsMode.ALLOW -> DiagnosticStep(title, allowed, StepStatus.PASS)
        AppOpsMode.IGNORE, AppOpsMode.DENY -> DiagnosticStep(title, blocked, StepStatus.WARN)
        AppOpsMode.DEFAULT -> DiagnosticStep(title, "系统默认", StepStatus.INFO)
        AppOpsMode.NO_OPS -> DiagnosticStep(title, "无显式记录", StepStatus.INFO)
        AppOpsMode.UNAVAILABLE -> DiagnosticStep(title, "无法查询", StepStatus.INFO)
    }

private fun receiverStep(context: Context, pkg: String, uid: Int?): DiagnosticStep {
    val title = "推送接收器声明（RECEIVE_MESSAGE）"
    val receivers = try {
        if (uid == null) null else inspectAppReceivers(context, pkg)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: SecurityException) {
        null
    }
    return when {
        receivers == null -> DiagnosticStep(title, "无法查询", StepStatus.INFO)
        receivers.isEmpty() -> DiagnosticStep(title, "未发现接收器声明", StepStatus.WARN)
        else -> DiagnosticStep(title, receivers.joinToString("\n") { "${it.className}\n${it.summary()}" },
            if (receivers.any { it.enabled }) StepStatus.PASS else StepStatus.WARN)
    }
}

internal fun ReceiverComponent.summary(): String = listOf(
    if (enabled) "已启用" else "已停用",
    if (exported) "已导出" else "未导出",
    permission?.let { "权限 $it" } ?: "无权限要求"
).joinToString(" · ")

private fun frameworkSteps(framework: FrameworkInfo, root: RootQueries, userId: Int): List<DiagnosticStep> {
    val status = when {
        !framework.installed -> StepStatus.FAIL
        !framework.enabled || framework.services.isEmpty() -> StepStatus.WARN
        else -> StepStatus.PASS
    }
    val state = root.run("dumpsys activity services $XMSF", MAX_DUMP_BYTES)
        ?.let { parseXmsfServiceDump(it, userId) } ?: ServiceState.UNAVAILABLE
    val service = when (state) {
        ServiceState.OBSERVED -> DiagnosticStep("XMPushService", "本次观察到 XMPushService", StepStatus.PASS)
        ServiceState.NOT_OBSERVED -> DiagnosticStep("XMPushService", "本次未观察到 XMPushService", StepStatus.WARN)
        ServiceState.UNAVAILABLE -> DiagnosticStep("XMPushService", "无法查询", StepStatus.INFO)
    }
    return listOf(DiagnosticStep("小米服务框架", framework.summary, status), service)
}
