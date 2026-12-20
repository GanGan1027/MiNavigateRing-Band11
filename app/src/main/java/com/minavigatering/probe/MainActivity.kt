package com.minavigatering.probe

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import com.minavigatering.probe.WearLaunchDiagnostics
import com.minavigatering.probe.engine.NavigationEngine
import com.minavigatering.probe.protocol.NavCodec
import com.minavigatering.probe.protocol.NavProtocol
import com.minavigatering.probe.protocol.StateMessage
import com.minavigatering.probe.transport.ProbeActions
import com.minavigatering.probe.transport.ProbeForegroundService
import com.minavigatering.probe.transport.ProbeRuntime
import com.minavigatering.probe.transport.SendPhase
import com.minavigatering.probe.transport.SendResult
import com.minavigatering.probe.transport.XiaomiWearableTransport

/**
 * Minimal probe page. It exists to exercise the message channel and protocol states,
 * not to be the product UI (PROJECT_SPEC.md section 8, V1)。
 *
 * Sending state and watch-receipt state are shown as two separate lines: a queued channel
 * task or a successful SDK `Task` is *not* a watch acknowledgement (work order W-618).
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // One transport per process, shared with the foreground service so both use the
        // same refreshed node and the same inbound listener registration.
        val transport = ProbeRuntime.transport(applicationContext)
        // Diagnostics flow into the shared session so the page can read host service,
        // node, permission and the last SDK error (work order W-625).
        transport.attachDiagnostics(ProbeRuntime.session)
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = if (dark) darkColorScheme() else lightColorScheme()
            val navColors = if (dark) NavColors.dark else NavColors.light
            CompositionLocalProvider(LocalNavColors provides navColors) {
                MiuixTheme(colors = colors) {
                    NavigationScreen(transport)
                }
            }
        }
    }

    override fun onDestroy() {
        // Leaving the page must not leave a stacked service-connection listener behind.
        ProbeRuntime.transport(applicationContext).unregisterDiagnostics()
        super.onDestroy()
    }
}

@Composable
fun ProbeScreen(transport: XiaomiWearableTransport) {
    val context = LocalContext.current
    val session = ProbeRuntime.session
    val engine = remember { NavigationEngine() }
    var lastEnvelope by remember { mutableStateOf<String?>(null) }
    var sendText by remember { mutableStateOf(session.lastSendText) }
    var ackText by remember { mutableStateOf(session.lastAckText) }
    var linkText by remember { mutableStateOf(NavProtocol.LINK_CONNECTING) }
    var lastStatus by remember { mutableStateOf("（尚未发送）") }
    var hostText by remember { mutableStateOf(session.hostText) }
    var nodeText by remember { mutableStateOf(session.nodeText) }
    var permissionText by remember { mutableStateOf(session.permissionText) }
    var sdkErrorText by remember { mutableStateOf(session.sdkErrorText) }
    var customDistance by remember { mutableStateOf("200") }
    var customExit by remember { mutableStateOf("") }
    var customRoadName by remember { mutableStateOf("合成道路") }

    fun refreshFromSession() {
        sendText = session.lastSendText
        ackText = session.lastAckText
    }

    fun refreshDiagnostics() {
        hostText = session.hostText
        nodeText = session.nodeText
        permissionText = session.permissionText
        sdkErrorText = session.sdkErrorText
    }

    /**
     * Runs the read-only channel diagnostics.
     *
     * It never mints a receipt: these lines only describe the phone side. The device
     * manager permission is *checked* here, never requested — an automatic grant prompt
     * on page entry is explicitly out of scope.
     */
    fun runChannelDiagnostics() {
        transport.attachDiagnostics(session)
        transport.registerDiagnostics()
        // Until the diagnostics come back the link must not claim to be connected.
        linkText = NavProtocol.LINK_CONNECTING
        transport.queryServiceApiLevel { _, _ ->
            runOnUiThreadCompat { refreshDiagnostics() }
        }
        transport.refreshNode { node ->
            if (node != null) transport.ensureListening()
            // Records "no node, checkPermission not called" when there is no node.
            transport.checkDeviceManagerPermission { _, _ ->
                runOnUiThreadCompat { refreshDiagnostics() }
            }
            runOnUiThreadCompat { refreshDiagnostics() }
        }
    }

    // Auto-run once on page entry: host service API level, connection listener and node
    // refresh, then a permission *check* only. No requestPermission here.
    LaunchedEffect(Unit) { runChannelDiagnostics() }

    // The watch receipt only ever comes from the session's inbound path. The activity is
    // handed inbound messages by ProbeRuntime, so wrap the handler to hop to the UI thread.
    transport.setInboundHandler { message ->
        val accepted = session.onInbound(message)
        if (accepted) {
            runOnUiThreadCompat {
                ackText = session.lastAckText
                sendText = session.lastSendText
            }
        }
    }

    var pendingStartAction by remember { mutableStateOf(ProbeActions.START) }
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            context.startForegroundService(
                Intent(context, ProbeForegroundService::class.java)
                    .setAction(pendingStartAction),
            )
        } else {
            session.onSubmitFailed("通知权限未授予，未启动前台会话")
            refreshFromSession()
        }
    }

    fun startSession(action: String = ProbeActions.START) {
        pendingStartAction = action
        val needsPermission = Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (needsPermission) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            context.startForegroundService(
                Intent(context, ProbeForegroundService::class.java)
                    .setAction(action),
            )
        }
    }

    fun stopSession() {
        context.startService(
            Intent(context, ProbeForegroundService::class.java)
                .setAction(ProbeActions.STOP),
        )
    }

    fun send(state: StateMessage) {
        // Non-heartbeat sends register their own identity so only their own ack counts,
        // and the service learns the newest state before it heartbeats it.
        session.rememberInstruction(state.id)
        session.update(state)
        context.startService(
            Intent(context, ProbeForegroundService::class.java)
                .setAction(ProbeActions.UPDATE)
                .putExtra(ProbeForegroundService.EXTRA_STATE, NavCodec.encodeToString(state)),
        )

        val outcome = engine.accept(state, System.currentTimeMillis())
        lastEnvelope = NavCodec.encodeToString(state)
        lastStatus = outcome.state.statusText

        when (val result = transport.sendState(state) { phase ->
            when (phase) {
                is SendPhase.Queued -> {
                    session.onQueued(phase.messageId, phase.nodeId)
                    runOnUiThreadCompat { refreshFromSession() }
                }

                is SendPhase.TaskSucceeded -> {
                    session.onTaskSuccess(phase.messageId)
                    runOnUiThreadCompat { refreshFromSession() }
                }

                is SendPhase.TaskFailed -> {
                    session.onTaskFailure(phase.messageId, phase.reason)
                    runOnUiThreadCompat { refreshFromSession() }
                }
            }
        }) {
            is SendResult.Queued -> {
                linkText = NavProtocol.LINK_CONNECTED
                session.onQueued(result.messageId, result.nodeId)
            }

            is SendResult.NoNode -> {
                linkText = NavProtocol.LINK_CONNECTING
                session.onNoNode(result.reason)
            }

            is SendResult.Failed -> {
                linkText = NavProtocol.LINK_DISCONNECTED
                session.onSubmitFailed(result.reason)
            }
        }
        refreshFromSession()
    }

    fun sendDirection(action: String, distanceStr: String) {
        val distanceM = distanceStr.toIntOrNull()
        val exit = customExit.toIntOrNull()
        send(
            StateMessage(
                id = "probe-custom-${System.currentTimeMillis()}",
                sentAtMs = System.currentTimeMillis(),
                link = NavProtocol.LINK_CONNECTED,
                navStatus = NavProtocol.STATUS_ACTIVE,
                action = action,
                exitNumber = exit,
                distanceM = distanceM,
                roadName = customRoadName.ifBlank { "合成道路" },
                actionId = "probe-custom-$action",
                mode = NavProtocol.MODE_WALK,
                heartbeat = false,
            )
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SmallTitle("链路状态")
        DiagCard {
            DiagStatusRow("链路", linkText, linkText == NavProtocol.LINK_CONNECTED)
            DiagRow("状态", lastStatus)
            DiagRow("包名", "com.minavigatering.probe")
        }

        SmallTitle("通道诊断")
        DiagCard {
            DiagRow("宿主服务", hostText)
            DiagRow("节点", nodeText)
            DiagRow("权限", permissionText)
            if (sdkErrorText.isNotBlank() && sdkErrorText != "无") {
                DiagRow("SDK 错误", sdkErrorText)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = { runChannelDiagnostics() }, modifier = Modifier.weight(1f)) { Text("刷新诊断") }
                Button(onClick = {
                    transport.requestDeviceManagerPermission { _, _ ->
                        runOnUiThreadCompat { refreshDiagnostics() }
                    }
                }, modifier = Modifier.weight(1f)) { Text("请求权限") }
            }
        }

        RuntimeTimelineDiagnostics()
        BackgroundPolicyDiagnostics()
        WearLaunchDiagnostics(transport)
        ShizukuDiagnostics()

        SmallTitle("会话控制")
        DiagCard {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { startSession() },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) { Text("开始会话") }
                Button(
                    onClick = { stopSession() },
                    modifier = Modifier.weight(1f),
                ) { Text("停止会话") }
            }
            TextButton(
                text = "熄屏定时回归（45秒）",
                onClick = { startSession(ProbeForegroundService.ACTION_SCREEN_OFF_TEST) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "15秒右转300m \u2192 25秒200m \u2192 35秒30m \u2192 45秒左转100m",
                color = MiuixTheme.colorScheme.onBackgroundVariant,
                fontSize = NavigationTheme.TextSize.caption,
            )
        }

        SmallTitle("方向测试")
        DiagCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                Text("距离", color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = NavigationTheme.TextSize.body)
                Button(
                    onClick = { customDistance = ((customDistance.toIntOrNull() ?: 200) - 50).coerceAtLeast(50).toString() },
                    colors = ButtonDefaults.buttonColors(),
                ) { Text("\u2212") }
                Text(
                    "$customDistance m",
                    color = MiuixTheme.colorScheme.onSurface,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = { customDistance = ((customDistance.toIntOrNull() ?: 200) + 50).coerceAtMost(9999).toString() },
                    colors = ButtonDefaults.buttonColors(),
                ) { Text("+") }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                Text("出口", color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = NavigationTheme.TextSize.body)
                Button(
                    onClick = {
                        val n = (customExit.toIntOrNull() ?: 0) - 1
                        customExit = if (n <= 0) "" else n.toString()
                    },
                    colors = ButtonDefaults.buttonColors(),
                ) { Text("\u2212") }
                Text(
                    if (customExit.isEmpty()) "无" else "第 $customExit 出口",
                    color = MiuixTheme.colorScheme.onSurface,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        val n = (customExit.toIntOrNull() ?: 0) + 1
                        customExit = n.toString()
                    },
                    colors = ButtonDefaults.buttonColors(),
                ) { Text("+") }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                Text("路名", color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = NavigationTheme.TextSize.body)
                androidx.compose.foundation.text.BasicTextField(
                    value = customRoadName,
                    onValueChange = { customRoadName = it },
                    modifier = Modifier
                        .weight(1f)
                        .background(MiuixTheme.colorScheme.surfaceVariant, androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    singleLine = true,
                    textStyle = androidx.compose.ui.text.TextStyle(
                        color = MiuixTheme.colorScheme.onSurface,
                        fontSize = 16.sp,
                    ),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(MiuixTheme.colorScheme.primary),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { sendDirection("straight", customDistance) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) { Text("前进", fontWeight = FontWeight.Medium) }
                Button(
                    onClick = { sendDirection("right", customDistance) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) { Text("右转", fontWeight = FontWeight.Medium) }
                Button(
                    onClick = { sendDirection("left", customDistance) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) { Text("左转", fontWeight = FontWeight.Medium) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { sendDirection("slight-left", customDistance) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) { Text("左前方", fontWeight = FontWeight.Medium) }
                Button(
                    onClick = { sendDirection("slight-right", customDistance) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) { Text("右前方", fontWeight = FontWeight.Medium) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { sendDirection("open-area", customDistance) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) { Text("开阔地带", fontWeight = FontWeight.Medium) }
            }
        }

        SmallTitle("预设夹具")
        DiagCard {
            Text(
                "以下道路名与转向均为合成数据，不代表高德真实解析。",
                color = MiuixTheme.colorScheme.onBackgroundVariant,
                fontSize = NavigationTheme.TextSize.caption,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                TextButton(text = "左转 300m", onClick = {
                    send(StateMessage(
                        id = "probe-1", sentAtMs = System.currentTimeMillis(),
                        link = NavProtocol.LINK_CONNECTED, navStatus = NavProtocol.STATUS_ACTIVE,
                        action = "left", exitNumber = null, distanceM = 300,
                        roadName = "合成道路", actionId = "probe-left-1",
                        mode = NavProtocol.MODE_WALK, heartbeat = false,
                    ))
                }, modifier = Modifier.weight(1f))
                TextButton(text = "右转 300m", onClick = {
                    send(StateMessage(
                        id = "probe-2", sentAtMs = System.currentTimeMillis(),
                        link = NavProtocol.LINK_CONNECTED, navStatus = NavProtocol.STATUS_ACTIVE,
                        action = "right", exitNumber = null, distanceM = 300,
                        roadName = "合成道路", actionId = "probe-right-1",
                        mode = NavProtocol.MODE_WALK, heartbeat = false,
                    ))
                }, modifier = Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                TextButton(text = "不可识别方向", onClick = {
                    send(StateMessage(
                        id = "probe-3", sentAtMs = System.currentTimeMillis(),
                        link = NavProtocol.LINK_CONNECTED, navStatus = NavProtocol.STATUS_ACTIVE,
                        action = "mystery", exitNumber = null, distanceM = 150,
                        roadName = "合成道路", actionId = "probe-mystery-1",
                        mode = NavProtocol.MODE_WALK, heartbeat = false,
                    ))
                }, modifier = Modifier.weight(1f))
                TextButton(text = "结束导航", onClick = {
                    send(StateMessage(
                        id = "probe-4", sentAtMs = System.currentTimeMillis(),
                        link = NavProtocol.LINK_CONNECTED, navStatus = NavProtocol.STATUS_ENDED,
                        action = null, exitNumber = null, distanceM = null,
                        roadName = null, actionId = null,
                        mode = NavProtocol.MODE_WALK, heartbeat = false,
                    ))
                }, modifier = Modifier.weight(1f))
            }
            TextButton(text = "空闲", onClick = {
                send(StateMessage(
                    id = "probe-5", sentAtMs = System.currentTimeMillis(),
                    link = NavProtocol.LINK_CONNECTED, navStatus = NavProtocol.STATUS_IDLE,
                    action = null, exitNumber = null, distanceM = null,
                    roadName = null, actionId = null,
                    mode = NavProtocol.MODE_WALK, heartbeat = false,
                ))
            }, modifier = Modifier.fillMaxWidth())
        }

        SmallTitle("报文与回执")
        DiagCard {
            DiagRow("本地报文", lastEnvelope ?: "尚未发送")
            DiagRow("发送状态", sendText)
            DiagRow("回执", ackText)
        }

        Spacer(Modifier.padding(bottom = 24.dp))
    }
}

@Composable
private fun DiagCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 16.dp,
        insideMargin = androidx.compose.foundation.layout.PaddingValues(16.dp),
        colors = CardDefaults.defaultColors(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) { content() }
    }
}

@Composable
private fun DiagRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = NavigationTheme.TextSize.body)
        Text(
            value,
            color = MiuixTheme.colorScheme.onSurface,
            fontSize = NavigationTheme.TextSize.body,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f, fill = false).padding(start = 12.dp),
        )
    }
}

@Composable
private fun DiagStatusRow(label: String, value: String, ok: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = NavigationTheme.TextSize.body)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(8.dp)
                    .background(
                        if (ok) Color(0xFF1D9E75) else Color(0xFFBA7517),
                        androidx.compose.foundation.shape.CircleShape,
                    ),
            )
            Spacer(Modifier.size(6.dp))
            Text(
                value,
                color = MiuixTheme.colorScheme.onSurface,
                fontSize = NavigationTheme.TextSize.body,
            )
        }
    }
}

/** Runs [block] on the UI thread when the composable is hosted by an activity. */
private fun runOnUiThreadCompat(block: () -> Unit) {
    Handler(Looper.getMainLooper()).post(block)
}

/**
 * Shows Shizuku connection status and lets the user request permission.
 *
 * On OPPO/ColorOS, the fluid-cloud reader needs Shizuku to run logcat as
 * shell UID — the app's own UID cannot read other apps' logs even with
 * READ_LOGS granted, due to SELinux policy.
 */
@Composable
private fun ShizukuDiagnostics() {
    var shizukuAvailable by remember { mutableStateOf(false) }
    var hasPermission by remember { mutableStateOf(false) }
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        while (true) {
            shizukuAvailable = com.minavigatering.probe.navigation.ShizukuManager.isAvailable
            hasPermission = com.minavigatering.probe.navigation.ShizukuManager.hasPermission
            kotlinx.coroutines.delay(2000)
        }
    }

    SmallTitle("流体云（Shizuku）")
    DiagCard {
        DiagStatusRow("Shizuku 运行", if (shizukuAvailable) "已连接" else "未运行", shizukuAvailable)
        DiagStatusRow("授权状态", if (hasPermission) "已授权" else "未授权", hasPermission)
        if (!shizukuAvailable) {
            Text(
                "OPPO/ColorOS 上，高德导航方向通过流体云推送，不在通知文字中。" +
                "需要 Shizuku 以 shell 权限读取 logcat 来获取导航方向。" +
                "请安装 Shizuku 并通过 ADB 激活。",
                color = MiuixTheme.colorScheme.onBackgroundVariant,
                fontSize = NavigationTheme.TextSize.caption,
            )
            TextButton(
                text = "安装 Shizuku",
                onClick = {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/"))
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                },
                modifier = Modifier.fillMaxWidth(),
            )
        } else if (!hasPermission) {
            Text(
                "Shizuku 已运行但未授权本应用。点击下方按钮授权。",
                color = MiuixTheme.colorScheme.onBackgroundVariant,
                fontSize = NavigationTheme.TextSize.caption,
            )
            TextButton(
                text = "授权 Shizuku",
                onClick = { com.minavigatering.probe.navigation.ShizukuManager.requestPermissionIfNeeded() },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Text(
                "Shizuku 已就绪，流体云读取器将以 shell 权限运行 logcat。",
                color = MiuixTheme.colorScheme.onBackgroundVariant,
                fontSize = NavigationTheme.TextSize.caption,
            )
        }
    }
}
