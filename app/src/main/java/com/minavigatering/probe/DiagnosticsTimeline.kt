package com.minavigatering.probe

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import com.minavigatering.probe.navigation.NavigationSettings
import com.minavigatering.probe.navigation.isIgnoringBatteryOptimizations
import com.minavigatering.probe.navigation.miFitnessAppDetailsIntent
import com.minavigatering.probe.navigation.requestIgnoreBatteryOptimizations
import com.minavigatering.probe.navigation.startActivitySafely
import com.minavigatering.probe.transport.EntryTimestamp
import com.minavigatering.probe.transport.RuntimeTimeline
import com.minavigatering.probe.transport.TimelineEntry
import com.minavigatering.probe.transport.TimelineEvent
import com.minavigatering.probe.transport.TimelineStatistics
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
private fun TimelineSummaryLine(statistics: TimelineStatistics) {
    val window = statistics.window
    val latestMs = statistics.ackRtt.latestMs
    val averageMs = statistics.ackRtt.averageMs
    val latestText = latestMs?.let { "${it}ms" } ?: "无样本"
    val averageText = averageMs?.let { "${it}ms" } ?: "无样本"
    Text(
        "最近 60 秒：通知 ${window.notifications} · 发送帧 ${window.framesSent}" +
            " · ACK ${window.acks} · RTT 最近 $latestText / 平均 $averageText",
        color = NavigationTheme.Colors.textSecondary,
        fontSize = NavigationTheme.TextSize.caption,
    )
}

@Composable
private fun TimelineEntryList(entries: List<TimelineEntry>) {
    val clock = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    Column {
        if (entries.isEmpty()) {
            Text("尚无时间线记录。", color = NavigationTheme.Colors.textSecondary, fontSize = NavigationTheme.TextSize.caption)
        }
        entries.forEach { entry ->
            val wallText = clock.format(Date(entry.timestamp.wallMs))
            val elapsedText = "${entry.timestamp.elapsedMs}ms"
            Text(
                "$wallText ｜ +$elapsedText ｜ ${entry.event} ｜ ${entry.detail}",
                color = NavigationTheme.Colors.textSecondary,
                fontSize = NavigationTheme.TextSize.caption,
            )
        }
    }
}

private data class RecentCategory(val label: String, val events: List<TimelineEvent>)

private val RECENT_CATEGORIES = listOf(
    RecentCategory("发送轮次", listOf(TimelineEvent.SEND_ROUND)),
    RecentCategory("发送帧", listOf(TimelineEvent.FRAME_SENT)),
    RecentCategory("SDK Task成功", listOf(TimelineEvent.SDK_TASK_SUCCEEDED)),
    RecentCategory("SDK Task失败", listOf(TimelineEvent.SDK_TASK_FAILED)),
    RecentCategory("ACK", listOf(TimelineEvent.ACK_RECEIVED)),
    RecentCategory(
        "高德通知",
        listOf(
            TimelineEvent.AMAP_NOTIFICATION_ACTIVE,
            TimelineEvent.AMAP_NOTIFICATION_UNRECOGNIZED,
            TimelineEvent.AMAP_NOTIFICATION_ENDED,
            TimelineEvent.AMAP_NOTIFICATION_IGNORED,
        ),
    ),
    RecentCategory("监听连上", listOf(TimelineEvent.LISTENER_CONNECTED)),
    RecentCategory("监听断开", listOf(TimelineEvent.LISTENER_DISCONNECTED)),
    RecentCategory("屏幕灭", listOf(TimelineEvent.SCREEN_OFF)),
    RecentCategory("屏幕亮", listOf(TimelineEvent.SCREEN_ON)),
    RecentCategory("解锁", listOf(TimelineEvent.SCREEN_UNLOCK)),
    RecentCategory("Idle变化", listOf(TimelineEvent.DEVICE_IDLE_CHANGED)),
    RecentCategory("省电变化", listOf(TimelineEvent.POWER_SAVE_CHANGED)),
    RecentCategory("恢复结果", listOf(TimelineEvent.RECOVERY_RESULT)),
)

private fun recentOnceText(
    timeline: RuntimeTimeline,
    category: RecentCategory,
    nowElapsedMs: Long,
    clock: SimpleDateFormat,
): String {
    val latest = category.events.mapNotNull { timeline.lastSeen(it) }.maxByOrNull { it.elapsedMs }
        ?: return "${category.label}：尚无"
    val total = category.events.sumOf { timeline.totalCount(it) }
    return "${category.label}：${clock.format(Date(latest.wallMs))}（${secondsAgo(latest, nowElapsedMs)} 秒前）" +
        "累计 $total 次"
}

private fun secondsAgo(latest: EntryTimestamp, nowElapsedMs: Long): Long =
    ((nowElapsedMs - latest.elapsedMs).coerceAtLeast(0L)) / 1_000L

@Composable
private fun RecentOnceLines(timeline: RuntimeTimeline, nowElapsedMs: Long) {
    val clock = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    Column {
        RECENT_CATEGORIES.forEach { category ->
            Text(
                recentOnceText(timeline, category, nowElapsedMs, clock),
                color = NavigationTheme.Colors.textSecondary,
                fontSize = NavigationTheme.TextSize.caption,
            )
        }
    }
}

@Composable
fun RuntimeTimelineDiagnostics() {
    val timeline = RuntimeTimeline.shared
    val refreshIntervalMs = 1_000L
    val stateRows = 40
    val trafficRows = 20
    var nowElapsedMs by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
    var statistics by remember { mutableStateOf(timeline.statistics(nowElapsedMs)) }
    var stateEntries by remember { mutableStateOf(timeline.stateSnapshot(stateRows)) }
    var trafficEntries by remember { mutableStateOf(timeline.trafficSnapshot(trafficRows)) }

    LaunchedEffect(timeline) {
        while (true) {
            val now = SystemClock.elapsedRealtime()
            nowElapsedMs = now
            statistics = timeline.statistics(now)
            stateEntries = timeline.stateSnapshot(stateRows)
            trafficEntries = timeline.trafficSnapshot(trafficRows)
            delay(refreshIntervalMs)
        }
    }

    Text("运行时间线（记录在内存，进程退出即丢）", color = NavigationTheme.Colors.textPrimary, fontSize = NavigationTheme.TextSize.diagnosticTitle, fontWeight = FontWeight.Medium)
    TimelineSummaryLine(statistics)
    Text("最近一次（每秒刷新，\u201cN 秒前\u201d取自单调时钟）", color = NavigationTheme.Colors.textSecondary, fontSize = NavigationTheme.TextSize.caption)
    RecentOnceLines(timeline, nowElapsedMs)
    Text("系统事件 最近 $stateRows 条（新到旧）", color = NavigationTheme.Colors.textSecondary, fontSize = NavigationTheme.TextSize.caption)
    TimelineEntryList(stateEntries)
    Text("最近传输 最近 $trafficRows 条（新到旧）", color = NavigationTheme.Colors.textSecondary, fontSize = NavigationTheme.TextSize.caption)
    TimelineEntryList(trafficEntries)
}

@Composable
fun BackgroundPolicyDiagnostics() {
    val context = LocalContext.current
    val settings = remember { NavigationSettings(context) }
    val clock = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    val refreshIntervalMs = 1_000L
    var exempt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var restoreResult by remember { mutableStateOf(settings.lastRestoreText) }
    var restoreAtMs by remember { mutableStateOf(settings.lastRestoreAtMs) }

    LaunchedEffect(context) {
        while (true) {
            exempt = isIgnoringBatteryOptimizations(context)
            restoreResult = settings.lastRestoreText
            restoreAtMs = settings.lastRestoreAtMs
            delay(refreshIntervalMs)
        }
    }

    val restoreResultText = restoreResult.ifEmpty { "尚无记录" }
    val restoreAtText = if (restoreAtMs <= 0L) "尚无记录" else clock.format(Date(restoreAtMs))
    Text("后台策略诊断（每秒刷新，从设置返回后无需重进页面）", color = NavigationTheme.Colors.textPrimary, fontSize = NavigationTheme.TextSize.diagnosticTitle, fontWeight = FontWeight.Medium)
    Text("电池优化豁免：${if (exempt) "是" else "否"}", color = NavigationTheme.Colors.textSecondary, fontSize = NavigationTheme.TextSize.caption)
    Text("最近一次后台恢复：$restoreResultText（$restoreAtText）", color = NavigationTheme.Colors.textSecondary, fontSize = NavigationTheme.TextSize.caption)
    Text(
        "说明：ok / failed:异常类名 / skipped 只是启动调用的结果，不表示锁屏链路已生效。",
        color = NavigationTheme.Colors.textSecondary,
        fontSize = NavigationTheme.TextSize.caption,
    )
    Button(onClick = { requestIgnoreBatteryOptimizations(context) }) { Text("允许后台运行") }
    Button(onClick = { startActivitySafely(context, miFitnessAppDetailsIntent()) }) {
        Text("打开小米运动健康应用信息")
    }
}
