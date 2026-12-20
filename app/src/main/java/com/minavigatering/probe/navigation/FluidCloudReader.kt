package com.minavigatering.probe.navigation

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.minavigatering.probe.protocol.NavCodec
import com.minavigatering.probe.protocol.StateMessage
import com.minavigatering.probe.transport.ProbeActions
import com.minavigatering.probe.transport.ProbeForegroundService
import com.minavigatering.probe.transport.ProbeRuntime
import com.minavigatering.probe.transport.TimelineEvent
import com.minavigatering.probe.transport.WearAutoLaunch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On OPPO/ColorOS, 高德 maps pushes navigation instructions ("17米后右转") through the
 * SeedlingSupportSDK fluid-cloud channel — NOT through the notification text extras.
 * The notification bar text stays a constant "正在为您步行导航>>" regardless of the
 * actual turn.  This reader taps the system logcat stream where
 * [CardWidget_SEEDLING_SUPPORT_SDK] prints the full JSON payload every second,
 * extracts [eventBody.first_desc], and feeds it to [AmapParser] just like a
 * notification text field.
 *
 * Requires `android.permission.READ_LOGS` in the manifest plus a runtime grant
 * (`adb shell pm grant … android.permission.READ_LOGS`).  On OPPO/ColorOS the
 * permission is granted via ADB; keep "禁用系统优化" **off** — enabling it breaks
 * logcat access.
 *
 * For devices where SELinux blocks READ_LOGS, a Shizuku-based fallback exists
 * in the git history (commit 82bde7e); see README for details.
 */
class FluidCloudReader(
    private val context: Context,
    private val turns: AmapTurnTracker,
    private val onNavigationPresent: (Boolean, Boolean) -> Unit,
) {
    companion object {
        private const val TAG = "FluidCloudReader"
        private const val PROVIDER_KEY = "com.autonavi.minimap"

        /** Minimum interval between two published states, to avoid flooding the band. */
        private const val MIN_PUBLISH_INTERVAL_MS = 1_000L

        /** Grace period after the last seedling update before we consider navigation ended. */
        private const val STALE_TIMEOUT_MS = 10_000L

        /** Delay before auto-restarting the logcat process after a stream failure. */
        private const val RESTART_DELAY_MS = 3_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private var process: Process? = null
    private var lastPublishedAtMs = 0L
    private var lastFirstDesc: String? = null
    private var tracked = false
    private var staleRunnable: Runnable? = null

    /** The newest published state, kept for resend after auto-launch. */
    private var latestPublished: StateMessage? = null
    private val resendAfterLaunch = Runnable { resendLatestUpdate() }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread({ runLogcatLoop() }, "fluid-cloud-reader").start()
    }

    /**
     * Main logcat loop with auto-restart.  When the logcat stream ends (process killed,
     * buffer overflow, Shizuku crash, etc.), we wait [RESTART_DELAY_MS] and start a fresh
     * logcat process.  This keeps the reader alive across transient stream failures.
     */
    private fun runLogcatLoop() {
        val shizukuAvail = ShizukuManager.isAvailable
        val shizukuPerm = ShizukuManager.hasPermission
        val useShizuku = shizukuPerm
        val backend = if (useShizuku) "Shizuku (shell UID)" else "Runtime.exec (app UID — limited)"
        Log.i(TAG, "Starting fluid-cloud logcat reader (backend=$backend, shizukuAvail=$shizukuAvail, shizukuPerm=$shizukuPerm)")

        while (running.get()) {
            try {
                // The OPPO seedling SDK logs under tag "CardWidget_SEEDLING_SUPPORT_SDK(4000011)"
                // — the parenthesised suffix is part of the tag, so a plain -s filter won't match.
                // Use -T to only read logs from this moment forward, avoiding stale history
                // (old navigation sessions, ended events) that would corrupt the current state.
                val nowDate = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
                val cmd = arrayOf("logcat", "-T", nowDate, "-v", "raw", "*:D")

                process = if (useShizuku) {
                    ShizukuManager.newProcess(cmd)
                } else {
                    Runtime.getRuntime().exec(cmd)
                }

                if (process == null) {
                    Log.w(TAG, "Failed to start logcat process (Shizuku newProcess returned null)")
                    break
                }

                val reader = BufferedReader(InputStreamReader(process!!.inputStream))
                var lineCount = 0
                var matchCount = 0
                while (running.get()) {
                    val line = reader.readLine() ?: break
                    lineCount++
                    // Fast reject: only inspect lines that carry our JSON payload.
                    if (!line.contains("paramsJSON:") || !line.contains("autonavi")) continue
                    matchCount++
                    if (matchCount <= 3) {
                        Log.d(TAG, "Matched logcat line #$matchCount (total read=$lineCount): ${line.take(200)}")
                    }
                    parseLine(line)
                }
                Log.i(TAG, "Logcat stream ended: read=$lineCount matched=$matchCount")
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "Logcat stream ended: ${e.message}")
            } finally {
                try { process?.destroy() } catch (_: Exception) {}
                process = null
            }

            if (!running.get()) break

            // Auto-restart: wait a bit, then loop to start a fresh logcat process.
            Log.i(TAG, "Auto-restarting logcat reader in ${RESTART_DELAY_MS}ms")
            try {
                Thread.sleep(RESTART_DELAY_MS)
            } catch (_: InterruptedException) {
                break
            }
        }

        running.set(false)
        Log.i(TAG, "Fluid-cloud logcat reader stopped")
    }

    fun stop() {
        running.set(false)
        try { process?.destroy() } catch (_: Exception) {}
        process = null
        handler.removeCallbacks(staleRunnable ?: Runnable {})
        handler.removeCallbacks(resendAfterLaunch)
        if (tracked) {
            tracked = false
            onNavigationPresent(false, false)
        }
    }

    private fun parseLine(line: String) {
        // With "-v raw", logcat outputs only the message text (no tag/timestamp prefix).
        // The message looks like:
        // (OT_IOdfd_2) buildIntelligentParams,paramsJSON:{"serviceProvider":"com.autonavi.minimap",...}
        val jsonMarker = "paramsJSON:"
        val idx = line.indexOf(jsonMarker)
        if (idx < 0) {
            Log.d(TAG, "parseLine: no paramsJSON marker found")
            return
        }
        val jsonStr = line.substring(idx + jsonMarker.length).trim()
        try {
            val root = JSONObject(jsonStr)
            val provider = root.optString("serviceProvider")
            if (provider != PROVIDER_KEY) {
                Log.d(TAG, "parseLine: provider mismatch='$provider'")
                return
            }

            val eventBody = root.optJSONObject("eventBody") ?: run {
                Log.d(TAG, "parseLine: no eventBody")
                return
            }
            val status = eventBody.optInt("status", -1)
            val firstDesc = eventBody.optString("first_desc", "")
            val secondDesc = eventBody.optString("second_desc", "")

            Log.d(TAG, "parseLine: status=$status first='$firstDesc' second='$secondDesc' last='$lastFirstDesc'")

            // status 2 = navigating; status 3 = ended
            if (status == 3 || firstDesc.contains("导航已结束") || firstDesc.contains("结束导航")) {
                Log.d(TAG, "parseLine → handleEnded (status=$status)")
                handleEnded()
                return
            }

            if (firstDesc.isBlank()) {
                Log.d(TAG, "parseLine: firstDesc blank, skipping")
                return
            }

            // Skip duplicate updates (高德 pushes the same first_desc every second).
            if (firstDesc == lastFirstDesc) {
                // If the session lost its state (e.g. app was killed and restarted
                // by the FGS without onListenerConnected firing), republish the
                // current instruction so the UI picks it up again.  A restore-id
                // means the state was reconstructed from disk (strippedRecovery)
                // and has no real action/distance — republish to replace it.
                val state = ProbeRuntime.session.latestState
                val needsRepublish = !tracked ||
                    state == null ||
                    state.id.startsWith(NavigationSettings.RESTORE_ID_PREFIX) ||
                    state.navStatus != "active"
                if (needsRepublish) {
                    // Only force republish if the throttle window has elapsed.
                    // Otherwise we'd reset lastFirstDesc on every dedup iteration,
                    // re-enter the publish path, get throttled again, and loop
                    // dozens of times per second spinning the CPU.
                    val now = System.currentTimeMillis()
                    if (now - lastPublishedAtMs < MIN_PUBLISH_INTERVAL_MS) {
                        Log.d(TAG, "parseLine: dedup skip, state stale, but throttled — wait (tracked=$tracked state=${state?.id?.take(20)}/${state?.navStatus})")
                        if (tracked) scheduleStaleTimeout()
                        return
                    }
                    Log.d(TAG, "parseLine: dedup skip but session state stale — force republish (tracked=$tracked state=${state?.id?.take(20)}/${state?.navStatus})")
                    lastFirstDesc = null // reset so the branch below publishes
                } else {
                    // Still refresh the stale timeout — the seedling stream is alive.
                    if (tracked) scheduleStaleTimeout()
                    return
                }
            }
            lastFirstDesc = firstDesc

            // Combine first_desc + second_desc for the parser; second_desc often = "高德导航中"
            val combined = if (secondDesc.isNotBlank()) "$firstDesc\n$secondDesc" else firstDesc
            Log.d(TAG, "parseLine → handleNavigationText: '$combined'")
            handleNavigationText(combined)
        } catch (e: Exception) {
            Log.w(TAG, "parseLine: JSON parse error: ${e.message}, json='${jsonStr.take(150)}'")
        }
    }

    private fun handleNavigationText(text: String) {
        val settings = NavigationSettings(context)
        if (!settings.enabled) {
            Log.d(TAG, "handleNavigationText: bridge disabled, skipping")
            return
        }

        val sessionActive = tracked
        val instruction = AmapParser.parse(AmapParser.PACKAGE, listOf(text), sessionActive = sessionActive)
        Log.d(TAG, "handleNavigationText: parsed instruction=$instruction sessionActive=$sessionActive")

        if (instruction == null || instruction.status == "unrecognized") {
            // Even if the parser doesn't recognise a turn, the seedling data proves
            // navigation is active.  Track the session so a subsequent recognised
            // turn is not filtered.  But don't publish an "unrecognized" state from
            // the fluid cloud alone — wait for a real instruction.
            Log.d(TAG, "handleNavigationText: instruction null/unrecognized, tracking session only")
            if (!tracked) {
                tracked = true
                onNavigationPresent(true, true)
            }
            scheduleStaleTimeout()
            return
        }

        if (!tracked) {
            tracked = true
            onNavigationPresent(true, instruction.action != "arrive")
        }
        scheduleStaleTimeout()
        Log.d(TAG, "handleNavigationText → publish: action=${instruction.action} dist=${instruction.distanceM}")
        publish(instruction, settings)
    }

    private fun handleEnded() {
        if (!tracked) return
        tracked = false
        lastFirstDesc = null
        staleRunnable?.let(handler::removeCallbacks)
        onNavigationPresent(false, false)
        WearAutoLaunch.onNavigationEnded()
        handler.removeCallbacks(resendAfterLaunch)
        publish(AmapCloseout.navigationEnded(), NavigationSettings(context))
    }

    private fun scheduleStaleTimeout() {
        staleRunnable?.let(handler::removeCallbacks)
        staleRunnable = Runnable {
            if (tracked) {
                Log.w(TAG, "No fluid-cloud update for ${STALE_TIMEOUT_MS}ms, treating as session end")
                tracked = false
                lastFirstDesc = null
                onNavigationPresent(false, false)
                WearAutoLaunch.onNavigationEnded()
                handler.removeCallbacks(resendAfterLaunch)
                publish(AmapCloseout.afterRemovalGrace(true) ?: return@Runnable, NavigationSettings(context))
            }
        }.also { handler.postDelayed(it, STALE_TIMEOUT_MS) }
    }

    private fun publish(instruction: AmapInstruction, settings: NavigationSettings) {
        val now = System.currentTimeMillis()
        // Throttle: don't publish more than once per MIN_PUBLISH_INTERVAL_MS,
        // unless it's an ended/unrecognized closeout, or the current state is
        // non-active (ended/unrecognized) and we're trying to publish a real
        // active instruction — this is a recovery from a stale state and
        // should go through immediately.
        val currentState = ProbeRuntime.session.latestState
        val isRecovery = instruction.status == "active" &&
            (currentState == null || currentState.navStatus != "active")
        if (instruction.status == "active" && !isRecovery && now - lastPublishedAtMs < MIN_PUBLISH_INTERVAL_MS) {
            Log.d(TAG, "publish: throttled (now=$now last=$lastPublishedAtMs)")
            return
        }
        lastPublishedAtMs = now
        Log.i(TAG, "publish: action=${instruction.action} dist=${instruction.distanceM} road='${instruction.roadName}' status=${instruction.status} sessionRunning=${ProbeRuntime.session.running}")

        val state = StateMessage(
            id = "fluid-$now", sentAtMs = now, navStatus = instruction.status,
            action = instruction.action, distanceM = instruction.distanceM,
            roadName = instruction.roadName, exitNumber = instruction.exitNumber,
            actionId = turns.actionId(instruction), mode = settings.mode,
        )
        settings.save(state)
        latestPublished = state
        recordTimelineEvent(now, TimelineEvent.AMAP_NOTIFICATION_ACTIVE, "fluid:${instruction.status}")
        if (ProbeRuntime.session.running) {
            try {
                context.startService(
                    android.content.Intent(context, ProbeForegroundService::class.java)
                        .setAction(ProbeActions.UPDATE)
                        .putExtra(ProbeForegroundService.EXTRA_STATE, NavCodec.encodeToString(state))
                )
            } catch (e: RuntimeException) {
                ProbeRuntime.session.onSubmitFailed("后台更新未启动，请打开导航桥")
            }
        } else {
            // Session not running (app killed/restarted, user hasn't opened it).
            // Start the FGS with START action so it begins the heartbeat loop and
            // sends this state to the band — same as AmapNotificationService.tryRestoreStart.
            try {
                context.startForegroundService(
                    android.content.Intent(context, ProbeForegroundService::class.java)
                        .setAction(ProbeActions.START)
                        .putExtra(ProbeForegroundService.EXTRA_STATE, NavCodec.encodeToString(state))
                )
            } catch (e: RuntimeException) {
                Log.w(TAG, "tryRestoreStart failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Schedule a resend of the latest state after an auto-launch completes. */
    fun scheduleResendAfterLaunch() {
        handler.removeCallbacks(resendAfterLaunch)
        handler.postDelayed(resendAfterLaunch, 1_500L)
    }

    private fun resendLatestUpdate() {
        val state = latestPublished ?: return
        try {
            context.startService(
                android.content.Intent(context, ProbeForegroundService::class.java)
                    .setAction(ProbeActions.UPDATE)
                    .putExtra(ProbeForegroundService.EXTRA_STATE, NavCodec.encodeToString(state))
            )
        } catch (e: RuntimeException) {
            ProbeRuntime.session.onSubmitFailed("后台更新未启动，请打开导航桥")
        }
    }
}
