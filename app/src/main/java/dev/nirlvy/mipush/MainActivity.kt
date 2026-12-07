package dev.nirlvy.mipush

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class InspectorModel(application: Application) : AndroidViewModel(application) {
    var snapshot by mutableStateOf<Scan?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun refresh() {
        if (busy) return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                snapshot = scan(getApplication())
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                error = "无法完成应用枚举，请重试。"
            } finally {
                busy = false
            }
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val model = ViewModelProvider(this)[InspectorModel::class.java]
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xff83d5c4))
                else lightColorScheme(primary = Color(0xff006b5c))) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.safeDrawingPadding()) { Inspector(model) }
                }
            }
        }
    }
}

@Composable
private fun Inspector(model: InspectorModel) {
    val snapshot = model.snapshot
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var search by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("全部") }
    val app = snapshot?.apps?.find { it.pkg == selected }
    if (app != null) {
        BackHandler { selected = null }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = { selected = null }) { Text("返回列表") }
            Text(app.label, style = MaterialTheme.typography.headlineMedium)
            Text(app.pkg)
            Section("标准注册凭据", app.finding.registration.label + " · " + app.finding.detail)
            Section("SDK 集成迹象", app.components.joinToString("\n").ifEmpty { "未发现已知组件声明" })
            Section("实时通道", "未知。静态检查无法确认当前连接或消息送达。")
        }
        return
    }
    val apps = snapshot?.apps.orEmpty()
    val visible = remember(apps, filter, search) {
        val term = search.trim()
        apps.filter {
            (filter == "全部" || filter == it.finding.registration.label ||
                (filter == "有 SDK 迹象" && it.components.isNotEmpty())) &&
                (it.label.contains(term, true) || it.pkg.contains(term, true))
        }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("MiPush 检测", Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                Button(onClick = model::refresh, enabled = !model.busy) {
                    Text(if (model.busy) "检查中" else if (snapshot == null) "开始检查" else "重新检查")
                }
            }
        }
        if (model.busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        model.error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        if (snapshot == null) {
            item { Section("当前 Android 用户", "开始后会请求 Root，只读检查各应用的标准注册记录。拒绝授权仍可查看 SDK 组件和系统框架信息。") }
        } else {
            item { Section("小米服务框架", snapshot.framework + "\n实时通道 · 未知") }
            item {
                val failures = remember(apps) {
                    apps.map { it.finding }.filter { it.registration == Registration.UNREADABLE }
                        .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
                }
                val unreadable = failures.sumOf { it.value }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(snapshot.root, style = MaterialTheme.typography.titleSmall)
                    Text("注册记录可判定 ${apps.size - unreadable}/${apps.size} · 不可读取 $unreadable")
                    if (failures.isNotEmpty()) {
                        var expanded by rememberSaveable { mutableStateOf(false) }
                        TextButton(onClick = { expanded = !expanded }) {
                            Text(if (expanded) "收起读取失败原因" else "查看读取失败原因")
                        }
                        if (expanded) failures.forEach { (reason, count) -> Text("$count 个 · ${reason.detail}") }
                    }
                }
            }
            item {
                OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("搜索应用名或包名") })
            }
            item {
                val counts = remember(apps) { apps.groupingBy { it.finding.registration }.eachCount() }
                val filters = listOf("全部" to apps.size) + Registration.entries.map { it.label to (counts[it] ?: 0) } +
                    ("有 SDK 迹象" to apps.count { it.components.isNotEmpty() })
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    filters.forEach { (name, count) ->
                        FilterChip(filter == name, { filter = name }, { Text("$name $count") })
                    }
                }
            }
            if (visible.isEmpty()) item { Text("没有匹配的应用") }
            items(visible, key = { it.pkg }) { row ->
                ListItem(
                    headlineContent = { Text(row.label) },
                    supportingContent = { Text(row.pkg) },
                    trailingContent = { Text(row.finding.registration.label, color = MaterialTheme.colorScheme.primary) },
                    modifier = Modifier.clickable { selected = row.pkg }
                )
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun Section(title: String, content: String) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(content, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
