package dev.nirlvy.mipush

import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val cardShape = RoundedCornerShape(20.dp)
internal val capsuleShape = RoundedCornerShape(24.dp)
private val appIconShape = RoundedCornerShape(12.dp)
private val icons = LruCache<String, ImageBitmap>(96)

@Composable
internal fun AppIcon(app: AppRecord, size: Dp) {
    val pm = LocalContext.current.packageManager
    val sizePx = with(LocalDensity.current) { size.roundToPx().coerceAtLeast(1) }
    val cacheKey = "${app.pkg}:${app.uid}:${app.lastUpdateTime}:$sizePx"
    val bitmap by key(cacheKey) {
        produceState<ImageBitmap?>(icons.get(cacheKey)) {
            if (value == null) {
                value = withContext(Dispatchers.IO) {
                    runCatching { pm.getApplicationIcon(app.pkg).toBitmap(sizePx, sizePx).asImageBitmap() }
                        .getOrNull()?.also { icons.put(cacheKey, it) }
                }
            }
        }
    }
    Box(Modifier.size(size).clip(appIconShape).background(hyperColors.primaryContainer), contentAlignment = Alignment.Center) {
        val image = bitmap
        if (image != null) {
            Image(image, contentDescription = null, modifier = Modifier.fillMaxSize())
        } else {
            val label = app.label.trim().ifEmpty { app.pkg }
            val monogram = String(Character.toChars(label.codePointAt(0))).uppercase()
            Text(monogram, color = hyperColors.blue.text, style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

@Composable
internal fun HyperCard(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = cardShape, color = hyperColors.surface) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
internal fun Pill(label: String, colors: PillColors) {
    Text(label, Modifier.clip(CircleShape).background(colors.background).padding(horizontal = 9.dp, vertical = 4.dp),
        color = colors.text, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold,
        maxLines = 1)
}

@Composable
internal fun StatusPill(app: AppRecord) {
    val colors = hyperColors
    val (label, palette) = if (app.pending) "检查中" to colors.blue else when (app.finding) {
        Finding.VALID -> "有效" to colors.green
        Finding.INVALID -> "已失效" to colors.amber
        Finding.UNSPECIFIED -> "曾注册" to colors.green
        else -> when (app.finding.registration) {
            Registration.ABSENT -> "未发现" to colors.slate
            Registration.UNREADABLE -> "不可读取" to colors.red
            Registration.HISTORY -> "曾注册" to colors.green
        }
    }
    Pill(label, palette)
}

@Composable
internal fun AppRow(app: AppRecord, onClick: () -> Unit) {
    val time = remember(app.prefsModifiedAtMillis) { formatPrefsTimestamp(app.prefsModifiedAtMillis) }
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp), color = hyperColors.surface) {
        AppIdentity(app, 42.dp, Modifier.padding(12.dp), time?.compact)
    }
}

@Composable
internal fun AppIdentity(app: AppRecord, iconSize: Dp, modifier: Modifier = Modifier, compactTime: String? = null) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        AppIcon(app, iconSize)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(app.label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (app.components.isNotEmpty()) Pill("SDK", hyperColors.blue)
            }
            Text(app.pkg, color = hyperColors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall)
            if (compactTime != null) Text("记录更新 · $compactTime", color = hyperColors.muted,
                style = MaterialTheme.typography.bodySmall)
        }
        StatusPill(app)
    }
}

internal enum class Glyph { BACK, REFRESH, SEARCH, CLOSE }

@Composable
internal fun GlyphIcon(glyph: Glyph, color: Color, description: String? = null) {
    val modifier = if (description == null) Modifier else Modifier.semantics { contentDescription = description }
    Canvas(modifier.size(22.dp)) {
        val unit = size.width / 24f
        val stroke = 2 * unit
        fun point(x: Int, y: Int) = Offset(x * unit, y * unit)
        fun line(x: Int, y: Int, toX: Int, toY: Int) =
            drawLine(color, point(x, y), point(toX, toY), stroke, StrokeCap.Round)
        when (glyph) {
            Glyph.BACK -> {
                line(5, 12, 19, 12)
                line(5, 12, 11, 6)
                line(5, 12, 11, 18)
            }
            Glyph.REFRESH -> {
                drawArc(color, 30f, 295f, false, point(4, 4), Size(16 * unit, 16 * unit),
                    style = Stroke(stroke, cap = StrokeCap.Round))
                line(19, 4, 19, 8)
                line(19, 8, 15, 8)
            }
            Glyph.SEARCH -> {
                drawCircle(color, 6 * unit, point(10, 10), style = Stroke(stroke))
                line(15, 15, 20, 20)
            }
            Glyph.CLOSE -> {
                line(6, 6, 18, 18)
                line(6, 18, 18, 6)
            }
        }
    }
}

@Composable
internal fun RoundAction(glyph: Glyph, description: String, onClick: () -> Unit, enabled: Boolean = true) {
    FilledIconButton(onClick, Modifier.size(48.dp), enabled = enabled, shape = CircleShape,
        colors = IconButtonDefaults.filledIconButtonColors(containerColor = hyperColors.surface,
            contentColor = hyperColors.accent, disabledContainerColor = hyperColors.surfaceVariant)) {
        GlyphIcon(glyph, LocalContentColor.current, description)
    }
}

@Composable
internal fun ActionButton(
    label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    destructive: Boolean = false
) {
    val colors = hyperColors
    Button(onClick = onClick, modifier = modifier.heightIn(min = 48.dp), enabled = enabled, shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (destructive) colors.red.background else colors.primaryButton,
            contentColor = if (destructive) colors.red.text else Color.White
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
    ) { Text(label, fontWeight = FontWeight.SemiBold) }
}

@Composable
internal fun ReportContent(report: DiagnosticReport) {
    Text(report.subtitle, color = hyperColors.muted, style = MaterialTheme.typography.bodySmall)
    for (step in report.steps) {
        HorizontalDivider(color = hyperColors.hairline)
        DiagnosticStepContent(step)
    }
    Text(report.note, color = hyperColors.muted, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun DiagnosticStepContent(step: DiagnosticStep) {
    val (label, colors) = when (step.status) {
        StepStatus.PASS -> "通过" to hyperColors.green
        StepStatus.WARN -> "提示" to hyperColors.amber
        StepStatus.FAIL -> "异常" to hyperColors.red
        StepStatus.INFO -> "信息" to hyperColors.slate
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(step.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Pill(label, colors)
    }
    Text(step.detail, color = hyperColors.muted, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun FrameworkDiagnosticsPanel(
    report: DiagnosticReport?, localResult: DiagnosticStep?, actionsEnabled: Boolean, onLocalNotificationTest: () -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth()) {
        Text(if (expanded) "收起框架诊断结果" else "查看框架诊断结果")
    }
    if (expanded) {
        if (report != null) ReportContent(report)
        Button(
            onClick = onLocalNotificationTest, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            enabled = actionsEnabled, shape = CircleShape, colors = ButtonDefaults.buttonColors(
                containerColor = hyperColors.primaryContainer, contentColor = hyperColors.blue.text
            )
        ) {
            Text("本机通知栏测试", fontWeight = FontWeight.SemiBold)
        }
        if (localResult != null) DiagnosticStepContent(localResult)
    }
}
