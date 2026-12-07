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
import android.os.Process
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
private const val MAX_DUMP_BYTES = 512 * 1024
internal const val DIAGNOSTIC_NOTE =
    "本机测试仅验证小米服务框架状态、清单接收器与本机通知通道；真实云端推送需由应用服务端使用 AppSecret 发起。"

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

fun queryXmsfService(userId: Int): ServiceState {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
    val process = try {
        ProcessBuilder("su", "-c", "dumpsys activity services com.xiaomi.xmsf")
            .redirectError(File("/dev/null")).start()
    } catch (_: IOException) {
        return ServiceState.UNAVAILABLE
    }
    val reader = FutureTask {
        process.inputStream.use { input ->
            val bytes = ByteArray(MAX_DUMP_BYTES)
            var size = 0
            while (size < bytes.size) {
                val count = input.read(bytes, size, bytes.size - size)
                if (count < 0) break
                size += count
            }
            if (size == bytes.size && input.read() != -1) null else String(bytes, 0, size, Charsets.UTF_8)
        }
    }
    thread(isDaemon = true, name = "mipush-service-dump") { reader.run() }
    return try {
        if (!process.waitFor((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS) ||
            process.exitValue() != 0
        ) return ServiceState.UNAVAILABLE
        val output = reader.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        if (output == null) ServiceState.UNAVAILABLE else parseXmsfServiceDump(output, userId)
    } catch (_: ExecutionException) {
        ServiceState.UNAVAILABLE
    } catch (_: TimeoutException) {
        ServiceState.UNAVAILABLE
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

fun postLocalTestNotification(context: Context, title: String, body: String): DiagnosticStep {
    val manager = context.getSystemService(NotificationManager::class.java)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
        return DiagnosticStep("通知权限未授予", "未开启通知权限，其余诊断项已照常完成。", StepStatus.WARN)
    }
    if (!manager.areNotificationsEnabled()) {
        return DiagnosticStep("应用通知总开关已关闭", "请在系统设置中开启 MiPush 检测的通知权限。", StepStatus.WARN)
    }
    manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "推送测试通知", NotificationManager.IMPORTANCE_HIGH))
    if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) {
        return DiagnosticStep("测试通知频道已关闭", "请在系统通知设置中重新开启「推送测试通知」频道。", StepStatus.WARN)
    }
    val notification = Notification.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(title)
        .setContentText(body)
        .setStyle(Notification.BigTextStyle().bigText(body))
        .setAutoCancel(true)
        .build()
    manager.notify(1, notification)
    return DiagnosticStep("已发送本机测试通知", "请留意状态栏或通知栏（是否弹出悬浮横幅受系统免打扰与通知策略影响）。", StepStatus.PASS)
}

suspend fun runGlobalPushTest(context: Context, framework: FrameworkInfo): DiagnosticReport =
    withContext(Dispatchers.IO) {
        val steps = frameworkSteps(framework) +
            postLocalTestNotification(context, "MiPush 检测 · 本机测试", "这条通知由 MiPush 检测在本机发出。")
        DiagnosticReport("推送诊断", "当前 Android 用户", steps, DIAGNOSTIC_NOTE)
    }

suspend fun runAppPushTest(context: Context, app: AppRecord, framework: FrameworkInfo): DiagnosticReport =
    withContext(Dispatchers.IO) {
        val steps = frameworkSteps(framework).toMutableList()
        val receivers = inspectAppReceivers(context, app.pkg)
        steps += if (receivers.isEmpty()) {
            DiagnosticStep("接收器声明", "未发现 RECEIVE_MESSAGE 接收器声明。", StepStatus.WARN)
        } else {
            DiagnosticStep("接收器声明", receivers.joinToString("\n") { "${it.className}\n${it.summary()}" },
                if (receivers.any { it.enabled }) StepStatus.PASS else StepStatus.WARN)
        }
        steps += postLocalTestNotification(context, "MiPush 检测 · ${app.label}", "这条测试通知由 MiPush 检测在本机发出。")
        DiagnosticReport("应用推送诊断", app.label, steps, DIAGNOSTIC_NOTE)
    }

internal fun ReceiverComponent.summary(): String = listOf(
    if (enabled) "已启用" else "已停用",
    if (exported) "已导出" else "未导出",
    permission?.let { "权限 $it" } ?: "无权限要求"
).joinToString(" · ")

private fun frameworkSteps(framework: FrameworkInfo): List<DiagnosticStep> {
    val status = when {
        !framework.installed -> StepStatus.FAIL
        !framework.enabled || framework.services.isEmpty() -> StepStatus.WARN
        else -> StepStatus.PASS
    }
    val service = when (queryXmsfService(Process.myUid() / 100000)) {
        ServiceState.OBSERVED -> DiagnosticStep("XMPushService", "当前用户的活跃服务列表中发现推送服务。", StepStatus.PASS)
        ServiceState.NOT_OBSERVED -> DiagnosticStep("XMPushService", "当前用户的活跃服务列表中未发现推送服务。", StepStatus.WARN)
        ServiceState.UNAVAILABLE -> DiagnosticStep("XMPushService", "无法取得可解析的服务状态，可能需要 Root 授权。", StepStatus.INFO)
    }
    return listOf(DiagnosticStep("小米服务框架", framework.summary, status), service)
}
