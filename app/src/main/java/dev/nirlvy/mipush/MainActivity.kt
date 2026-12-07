package dev.nirlvy.mipush

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val ALL = "全部"
private const val SDK = "有 SDK 迹象"
private val scanTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val factory = viewModelFactory { initializer { InspectorModel(application) } }
        val model = ViewModelProvider(this, factory)[InspectorModel::class.java]
        setContent {
            HyperTheme {
                Surface(Modifier.fillMaxSize(), color = hyperColors.canvas) {
                    Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                        Box(Modifier.widthIn(max = 720.dp).fillMaxSize()) { Inspector(model) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Inspector(model: InspectorModel) {
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var search by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(ALL) }
    var pendingTest by rememberSaveable { mutableStateOf<String?>(null) }

    fun runTest(pkg: String) {
        if (pkg.isEmpty()) model.runGlobalTest()
        else model.snapshot?.apps?.find { it.pkg == pkg }?.let(model::runAppTest)
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        val pkg = pendingTest
        pendingTest = null
        if (pkg != null) runTest(pkg)
    }
    val actionsEnabled = !model.busy && !model.actionBusy && pendingTest == null

    fun testPush(pkg: String) {
        if (!actionsEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingTest = pkg
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else runTest(pkg)
    }

    val app = model.snapshot?.apps?.find { it.pkg == selected }
    if (app != null) {
        BackHandler { selected = null }
        key(app.pkg) {
            DetailScreen(app, model, actionsEnabled, { selected = null }, { testPush(app.pkg) })
        }
    } else {
        HomeScreen(model, listState, search, { search = it }, filter,
            { filter = if (filter == it) ALL else it }, { selected = it }, actionsEnabled, { testPush("") })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(
    model: InspectorModel,
    listState: LazyListState,
    search: String,
    onSearch: (String) -> Unit,
    filter: String,
    onFilter: (String) -> Unit,
    onSelect: (String) -> Unit,
    actionsEnabled: Boolean,
    onTest: () -> Unit
) {
    val scan = model.snapshot
    val apps = scan?.apps.orEmpty()
    val visible = remember(apps, filter, search) {
        val term = search.trim()
        apps.filter { app ->
            val matchesFilter = when (filter) {
                ALL -> true
                SDK -> app.components.isNotEmpty()
                else -> !app.pending && filter == app.finding.registration.label
            }
            matchesFilter && (app.label.contains(term, true) || app.pkg.contains(term, true))
        }
    }
    val subtitle = when {
        model.busy -> "扫描中…"
        scan != null -> {
            val time = Instant.ofEpochMilli(scan.scannedAtMillis).atZone(ZoneId.systemDefault()).format(scanTimeFormatter)
            "已扫描 ${apps.size} 个应用 · $time"
        }
        else -> "等待扫描"
    }
    PullToRefreshBox(isRefreshing = model.busy, onRefresh = model::refresh, modifier = Modifier.fillMaxSize()) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item(key = "header") {
                Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("MiPush 检测", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                        Text(subtitle, color = hyperColors.muted, style = MaterialTheme.typography.bodyMedium)
                    }
                    RoundAction(Glyph.REFRESH, "重新扫描", model::refresh, enabled = !model.busy && !model.actionBusy)
                }
            }
            model.error?.let { error ->
                item(key = "scanError") { HyperCard { Text(error, color = hyperColors.red.text) } }
            }
            if (scan != null) {
                item(key = "overview") {
                    OverviewCard(scan, model.phase, filter, onFilter, actionsEnabled, onTest, model.globalReport)
                }
                item(key = "search") { SearchBar(search, onSearch) }
                item(key = "filters") { Filters(filter, onFilter) }
                if (visible.isEmpty()) {
                    item(key = "empty") {
                        Text(if (model.busy) "正在检查应用…" else "没有匹配的应用",
                            Modifier.padding(12.dp), color = hyperColors.muted)
                    }
                }
                items(visible, key = { it.pkg }) { app -> AppRow(app) { onSelect(app.pkg) } }
            }
        }
    }
}

@Composable
private fun OverviewCard(
    scan: Scan, phase: ScanPhase, filter: String, onFilter: (String) -> Unit,
    actionsEnabled: Boolean, onTest: () -> Unit, report: DiagnosticReport?
) {
    val framework = scan.framework
    val counts = remember(scan.apps) {
        scan.apps.filterNot { it.pending }.groupingBy { it.finding.registration }.eachCount()
    }
    val failures = remember(scan.apps) {
        scan.apps.filter { !it.pending && it.finding.registration == Registration.UNREADABLE }
            .groupingBy { it.finding }.eachCount().entries.sortedByDescending { it.value }
    }
    val frameworkColors = when {
        !framework.installed -> hyperColors.slate
        framework.enabled -> hyperColors.green
        else -> hyperColors.amber
    }
    HyperCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(frameworkColors.text, CircleShape))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("小米服务框架", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(if (framework.installed) "${framework.versionName ?: "版本未知"} · ${framework.services.size} 项服务声明"
                    else framework.summary, color = hyperColors.muted, style = MaterialTheme.typography.bodySmall)
            }
            if (framework.installed) {
                val type = if (framework.isSystemApp) "系统包" else "非系统包"
                val status = if (framework.enabled) "已启用" else "已停用"
                Pill("$type · $status", frameworkColors)
            } else Pill("未发现", frameworkColors)
        }
        HorizontalDivider(color = hyperColors.hairline)
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(scan.root, style = MaterialTheme.typography.titleSmall)
            Text(if (phase == ScanPhase.PROBING) "正在读取注册凭据…"
                else "注册记录可判定 ${scan.apps.size - (counts[Registration.UNREADABLE] ?: 0)}/${scan.apps.size}",
                color = hyperColors.muted, style = MaterialTheme.typography.bodySmall)
        }
        if (phase != ScanPhase.PROBING && failures.isNotEmpty()) {
            var expanded by rememberSaveable { mutableStateOf(false) }
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "收起读取失败原因" else "查看读取失败原因")
            }
            if (expanded) failures.forEach { (reason, count) ->
                Text("$count 个 · ${reason.detail}", color = hyperColors.muted, style = MaterialTheme.typography.bodySmall)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Registration.entries.forEach { registration ->
                val active = filter == registration.label
                val colors = when (registration) {
                    Registration.HISTORY -> hyperColors.green
                    Registration.ABSENT -> hyperColors.slate
                    Registration.UNREADABLE -> hyperColors.red
                }
                Surface(onClick = { onFilter(registration.label) }, modifier = Modifier.weight(1f).semantics { selected = active },
                    color = if (active) colors.background else hyperColors.surfaceVariant,
                    shape = RoundedKpiShape) {
                    Column(Modifier.padding(horizontal = 6.dp, vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text((counts[registration] ?: 0).toString(), color = colors.text,
                            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                        Text(registration.label, color = hyperColors.muted, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        ActionButton("测试推送", onTest, Modifier.fillMaxWidth(), enabled = actionsEnabled)
        if (report != null) ReportToggle(report)
    }
}

private val RoundedKpiShape = RoundedCornerShape(14.dp)

@Composable
private fun SearchBar(search: String, onSearch: (String) -> Unit) {
    val colors = hyperColors
    OutlinedTextField(value = search, onValueChange = onSearch, modifier = Modifier.fillMaxWidth(),
        singleLine = true, shape = capsuleShape, placeholder = { Text("搜索应用名或包名") },
        leadingIcon = { GlyphIcon(Glyph.SEARCH, colors.muted) },
        trailingIcon = if (search.isEmpty()) null else {
            { IconButton(onClick = { onSearch("") }) { GlyphIcon(Glyph.CLOSE, colors.muted, "清除搜索") } }
        },
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = colors.surface, unfocusedContainerColor = colors.surface,
            focusedBorderColor = colors.accent, unfocusedBorderColor = colors.hairline
        ))
}

@Composable
private fun Filters(filter: String, onFilter: (String) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val choices = listOf(ALL) + Registration.entries.map { it.label } + SDK
        choices.forEach { label ->
            FilterChip(selected = filter == label, onClick = { onFilter(label) }, label = { Text(label) },
                shape = capsuleShape, border = null,
                colors = FilterChipDefaults.filterChipColors(containerColor = hyperColors.surface,
                    selectedContainerColor = hyperColors.primaryContainer, selectedLabelColor = hyperColors.blue.text))
        }
    }
}

@Composable
private fun DetailScreen(
    app: AppRecord, model: InspectorModel, actionsEnabled: Boolean, onBack: () -> Unit, onTest: () -> Unit
) {
    val context = LocalContext.current
    val receivers by produceState<Result<List<ReceiverComponent>>?>(null, app.pkg, app.lastUpdateTime) {
        value = withContext(Dispatchers.IO) { runCatching { inspectAppReceivers(context, app.pkg) } }
    }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val canClear = actionsEnabled && app.pkg != XMSF && app.pkg != context.packageName && app.storage != null
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RoundAction(Glyph.BACK, "返回列表", onBack)
            Text("应用详情", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            HyperCard { AppIdentity(app, 56.dp) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton("测试推送", onTest, Modifier.weight(1f), enabled = actionsEnabled)
                ActionButton("清除注册状态", { confirmClear = true }, Modifier.weight(1f), enabled = canClear, destructive = true)
            }
            model.clearFeedback[app.pkg]?.let { result ->
                HyperCard("清除结果") {
                    Text(result.message)
                    result.updatedObservation?.let {
                        Text("复查 · ${it.finding.registration.label}", color = hyperColors.muted,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            model.appReports[app.pkg]?.let { report ->
                HyperCard(report.title) { ReportContent(report) }
            }
            RegistrationCard(app)
            SdkCard(app, receivers)
            HyperCard("推送通道说明") {
                Text(DIAGNOSTIC_NOTE, color = hyperColors.muted, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    if (confirmClear) {
        ClearDialog(app, canClear, onDismiss = { confirmClear = false }) { forceStop ->
            confirmClear = false
            model.clearAppRegistration(app, forceStop)
        }
    }
}

@Composable
private fun RegistrationCard(app: AppRecord) {
    val time = remember(app.prefsModifiedAtMillis) { formatPrefsTimestamp(app.prefsModifiedAtMillis) }
    HyperCard("注册凭据与时间") {
        StatusPill(app)
        Text(if (app.pending) "正在读取注册凭据…" else app.finding.detail, color = hyperColors.muted,
            style = MaterialTheme.typography.bodyMedium)
        if (!app.pending) {
            HorizontalDivider(color = hyperColors.hairline)
            Text(time?.full ?: "无记录", style = MaterialTheme.typography.titleSmall)
            if (time != null) {
                if (time.relative.isNotEmpty()) Text(time.relative, color = hyperColors.muted, style = MaterialTheme.typography.bodySmall)
                Text("来源：mipush.xml 最后修改时间", color = hyperColors.muted, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun SdkCard(app: AppRecord, result: Result<List<ReceiverComponent>>?) {
    HyperCard("SDK 集成与接收器声明") {
        Text("已知 MiPush 组件", style = MaterialTheme.typography.titleSmall)
        Text(app.components.joinToString("\n").ifEmpty { "未发现已知组件声明" },
            color = hyperColors.muted, style = MaterialTheme.typography.bodyMedium)
        HorizontalDivider(color = hyperColors.hairline)
        Text("RECEIVE_MESSAGE 接收器", style = MaterialTheme.typography.titleSmall)
        val receivers = result?.getOrNull()
        when {
            result == null -> Text("正在读取接收器…", color = hyperColors.muted)
            receivers == null -> Text("无法读取接收器声明。", color = hyperColors.muted)
            receivers.isEmpty() -> Text("未发现接收器声明", color = hyperColors.muted)
            else -> receivers.forEach { receiver ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(receiver.className, style = MaterialTheme.typography.bodyMedium)
                    Text(receiver.summary(), color = hyperColors.muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun ClearDialog(app: AppRecord, enabled: Boolean, onDismiss: () -> Unit, onConfirm: (Boolean) -> Unit) {
    var forceStop by rememberSaveable { mutableStateOf(true) }
    AlertDialog(onDismissRequest = onDismiss, shape = cardShape, containerColor = hyperColors.surface,
        title = { Text("清除注册状态") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("将删除「${app.label}」的 mipush.xml 和 mipush.xml.bak。应用下次启动时可能会重新注册。")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("同时强行停止该应用（推荐）", Modifier.weight(1f))
                    Switch(checked = forceStop, onCheckedChange = { forceStop = it })
                }
            }
        },
        confirmButton = { ActionButton("确认清除", { onConfirm(forceStop) }, enabled = enabled, destructive = true) },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}
