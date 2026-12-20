package com.minavigatering.probe.navigation

import android.app.Notification
import android.content.ComponentName
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import com.minavigatering.probe.protocol.NavCodec
import com.minavigatering.probe.protocol.StateMessage
import com.minavigatering.probe.transport.ProbeActions
import com.minavigatering.probe.transport.ProbeForegroundService
import com.minavigatering.probe.transport.ProbeRuntime
import com.minavigatering.probe.transport.TimelineEvent
import com.minavigatering.probe.transport.WearAutoLaunch

/** Reads only Amap text after the user grants notification access. No raw notification logging. */
class AmapNotificationService : NotificationListenerService() {
    companion object {
        private const val TAG = "AmapNotification"
        @Volatile private var connected: AmapNotificationService? = null

        /**
         * True only while the OS has this listener bound and connected. A granted notification
         * access permission alone is not a live connection.
         */
        val isConnected: Boolean get() = connected != null
        fun refreshCurrent() { connected?.readCurrent() }

        /**
         * Minimum gap between two background START attempts while no session runs.
         * A refused attempt still occupies its window, so a rejecting OS cannot be retried
         * into a tight loop; the first attempt after a process start is always allowed.
         */
        private const val RESTORE_START_INTERVAL_MS = 30_000L

        /** Delay after a successful auto launch before the newest state is re-sent as UPDATE. */
        private const val RESEND_AFTER_LAUNCH_MS = 3_000L

        /** Interval for periodic listener reconnection checks. */
        private const val REBIND_CHECK_INTERVAL_MS = 10_000L

        /** Minimum gap between requestRebind attempts to avoid spamming the system. */
        private const val REBIND_MIN_INTERVAL_MS = 15_000L
    }
    private val handler = Handler(Looper.getMainLooper())
    private val turns = AmapTurnTracker(System.currentTimeMillis().toString(36))
    private val tracked = mutableSetOf<String>()
    private var removal: Runnable? = null

    /** Fluid-cloud logcat reader for OPPO/ColorOS where 高德 pushes nav text via Seedling SDK. */
    private var fluidReader: FluidCloudReader? = null

    /** The newest published state, kept in memory so a resend needs no restore pass. */
    private var latestPublished: StateMessage? = null
    private val resendAfterLaunch = Runnable { resendLatestUpdate() }

    /** Elapsed stamp of the last background START attempt; null means none since process start. */
    private var lastRestoreAttemptElapsedMs: Long? = null

    /** Elapsed stamp of the last requestRebind call; used to throttle rebind attempts. */
    private var lastRebindAttemptElapsedMs: Long = 0L

    override fun onListenerConnected() {
        connected = this
        recordTimelineEvent(System.currentTimeMillis(), TimelineEvent.LISTENER_CONNECTED, "connected")
        Log.i(TAG, "Listener connected")
        readCurrent()
        startFluidReader()
        startRebindChecker()
    }
    private fun readCurrent() {
        activeNotifications?.filter { it.packageName == AmapParser.PACKAGE }
            ?.sortedBy { it.postTime }?.forEach(::onNotificationPosted)
    }
    override fun onListenerDisconnected() {
        if (connected === this) connected = null
        recordTimelineEvent(System.currentTimeMillis(), TimelineEvent.LISTENER_DISCONNECTED, "disconnected")
        Log.w(TAG, "Listener disconnected — requesting rebind")
        stopFluidReader()
        tracked.clear()
        turns.reset()
        updateNavigationPresent(tracked.isNotEmpty(), canAutoLaunch = false)
        WearAutoLaunch.onNavigationEnded()
        handler.removeCallbacks(resendAfterLaunch)
        removal?.let(handler::removeCallbacks)
        removal = null
        publish(AmapCloseout.listenerDisconnected())
        // OPPO/ColorOS's OplusAppStartupManager can kill the listener binding when the
        // app goes to background.  requestRebind() asks the system to rebind — this is
        // exactly what happens when the user manually toggles notification access off/on.
        // Also schedule a delayed retry in case the immediate requestRebind is throttled
        // or ignored by the system.
        requestRebindQuietly()
        handler.postDelayed({ requestRebindQuietly() }, 5_000L)
    }

    /**
     * Calls [NotificationListenerService.requestRebind] for this component, throttled
     * to at most once per [REBIND_MIN_INTERVAL_MS].  This is the programmatic equivalent
     * of the user toggling notification access off then on.
     */
    private fun requestRebindQuietly() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRebindAttemptElapsedMs < REBIND_MIN_INTERVAL_MS) {
            Log.d(TAG, "requestRebind throttled (last attempt ${now - lastRebindAttemptElapsedMs}ms ago)")
            return
        }
        lastRebindAttemptElapsedMs = now
        try {
            requestRebind(ComponentName(this, AmapNotificationService::class.java))
            Log.i(TAG, "requestRebind sent")
        } catch (e: RuntimeException) {
            Log.w(TAG, "requestRebind failed: ${e.message}")
        }
    }

    /**
     * Periodically checks if the listener is connected.  If not, calls [requestRebindQuietly].
     * This handles the case where OPPO kills the binding silently without calling
     * onListenerDisconnected, or where a previous requestRebind was throttled.
     */
    private val rebindChecker = object : Runnable {
        override fun run() {
            if (connected == null) {
                Log.i(TAG, "Rebind checker: listener not connected, requesting rebind")
                requestRebindQuietly()
            } else {
                Log.d(TAG, "Rebind checker: listener OK")
            }
            handler.postDelayed(this, REBIND_CHECK_INTERVAL_MS)
        }
    }

    private fun startRebindChecker() {
        handler.removeCallbacks(rebindChecker)
        handler.postDelayed(rebindChecker, REBIND_CHECK_INTERVAL_MS)
    }

    private fun stopRebindChecker() {
        handler.removeCallbacks(rebindChecker)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != AmapParser.PACKAGE) return // Other apps never reach the timeline.
        if (!NavigationSettings(this).enabled) {
            recordTimelineEvent(System.currentTimeMillis(), TimelineEvent.AMAP_NOTIFICATION_IGNORED, "bridge-off")
            return
        }
        val extras = sbn.notification.extras
        val fields = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT,
            Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUB_TEXT).mapNotNull { extras.getCharSequence(it)?.toString() } +
            (extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.map { it.toString() } ?: emptyList())

        // On OPPO/ColorOS, EXTRA_TEXT is always "正在为您步行导航>>" and the real
        // turn instruction lives only in the RemoteViews layout.  Render the
        // notification's contentView / bigContentView into a dummy parent and
        // walk the View tree to extract every TextView — this is the same
        // technique used by pocket-ride-navi and does NOT require Shizuku.
        val rvTexts = extractRemoteViewsTexts(sbn.notification.contentView) +
            extractRemoteViewsTexts(sbn.notification.bigContentView)
        val allFields = (fields + rvTexts).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        if (rvTexts.isNotEmpty()) {
            Log.d(TAG, "RemoteViews extracted ${rvTexts.size} texts: $rvTexts")
        }

        val sessionActive = tracked.isNotEmpty() || removal != null
        val instruction = AmapParser.parse(sbn.packageName, allFields, sessionActive = sessionActive)
        if (instruction == null) {
            onTrackedKeyGone(sbn.key)
            recordTimelineEvent(System.currentTimeMillis(), TimelineEvent.AMAP_NOTIFICATION_IGNORED, "not-navigation")
            return
        }
        recordInstruction(instruction)
        removal?.let(handler::removeCallbacks)
        removal = null
        if (instruction.status == "ended") {
            tracked.clear()
            turns.reset()
            updateNavigationPresent(tracked.isNotEmpty(), canAutoLaunch = false)
            WearAutoLaunch.onNavigationEnded()
            handler.removeCallbacks(resendAfterLaunch)
            publish(AmapCloseout.navigationEnded())
        } else if (instruction.status == "unrecognized" && fluidReader != null) {
            // On OPPO/ColorOS, EXTRA_TEXT is always "正在为您步行导航>>" which parses
            // as unrecognized.  When the FluidCloudReader is active and supplying real
            // turn instructions, don't let the notification path's unrecognized state
            // overwrite the good active state — just track the key for removal detection.
            tracked.add(sbn.key)
            updateNavigationPresent(true, canAutoLaunch = false)
            Log.d(TAG, "Notification parsed as unrecognized but FluidCloudReader is active — skipping publish to avoid overwriting good state")
        } else {
            tracked.add(sbn.key)
            updateNavigationPresent(tracked.isNotEmpty(), canAutoLaunch = instruction.action != "arrive")
            publish(instruction)
        }
    }

    /** One category event per handled Amap notification: active, unrecognized or ended. */
    private fun recordInstruction(instruction: AmapInstruction) {
        val event = when (instruction.status) {
            "active" -> TimelineEvent.AMAP_NOTIFICATION_ACTIVE
            "ended" -> TimelineEvent.AMAP_NOTIFICATION_ENDED
            else -> TimelineEvent.AMAP_NOTIFICATION_UNRECOGNIZED
        }
        recordTimelineEvent(System.currentTimeMillis(), event, instruction.status)
    }
    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName != AmapParser.PACKAGE) return
        onTrackedKeyGone(sbn.key)
    }

    /**
     * Renders a [RemoteViews] into a dummy [FrameLayout] and walks the resulting
     * View tree to extract every non-blank [TextView] string.
     *
     * On most devices the notification extras ([Notification.EXTRA_TEXT] etc.)
     * carry the real navigation text.  But on OPPO/ColorOS, 高德 pushes the turn
     * instruction through the SeedlingSupportSDK fluid-cloud channel and leaves
     * EXTRA_TEXT as a constant "正在为您步行导航>>".  The actual "16米后右转" text
     * is only in the RemoteViews layout, so we render it and walk the tree.
     *
     * This approach needs no Shizuku, no READ_LOGS, no shell UID — it works
     * inside the normal NotificationListenerService sandbox.
     *
     * Credit: the technique comes from
     * https://github.com/zjs215/pocket-ride-navi
     */
    @Suppress("DEPRECATION")
    private fun extractRemoteViewsTexts(rv: RemoteViews?): List<String> {
        if (rv == null) return emptyList()
        return try {
            val parent = FrameLayout(this)
            val view = rv.apply(this, parent)
            val out = mutableListOf<String>()
            fun walk(v: View) {
                if (v is TextView && !v.text.isNullOrBlank()) {
                    out.add(v.text.toString().trim())
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
            }
            walk(view)
            out
        } catch (e: Exception) {
            Log.w(TAG, "RemoteViews inspect failed: ${e.message}")
            emptyList()
        }
    }

    private fun onTrackedKeyGone(key: String) {
        // A removal must update the wake-lease flag before the early return below.
        val removed = tracked.remove(key)
        updateNavigationPresent(tracked.isNotEmpty(), canAutoLaunch = false)
        if (!removed || tracked.isNotEmpty()) return
        removal?.let(handler::removeCallbacks)
        // A removal alone is not proof of arrival/end. Stop displaying old directions after a grace period.
        removal = Runnable {
            removal = null
            // Only an expired grace with nothing tracked left is a real session end.
            val closeout = AmapCloseout.afterRemovalGrace(tracked.isEmpty()) ?: return@Runnable
            turns.reset()
            WearAutoLaunch.onNavigationEnded()
            handler.removeCallbacks(resendAfterLaunch)
            publish(closeout)
        }.also { handler.postDelayed(it, AmapCloseout.REMOVAL_GRACE_MS) }
    }
    private fun publish(instruction: AmapInstruction) {
        val settings = NavigationSettings(this)
        if (!settings.enabled) return
        val now = System.currentTimeMillis()
        val state = StateMessage(id = "amap-$now", sentAtMs = now, navStatus = instruction.status,
            action = instruction.action, distanceM = instruction.distanceM, roadName = instruction.roadName,
            exitNumber = instruction.exitNumber, actionId = turns.actionId(instruction), mode = settings.mode)
        settings.save(state)
        latestPublished = state
        if (ProbeRuntime.session.running) {
            // Running session: the unchanged UPDATE branch, throttled by the send policy itself.
            try {
                startService(Intent(this, ProbeForegroundService::class.java).setAction(ProbeActions.UPDATE)
                    .putExtra(ProbeForegroundService.EXTRA_STATE, NavCodec.encodeToString(state)))
            } catch (e: RuntimeException) { ProbeRuntime.session.onSubmitFailed("后台更新未启动，请打开导航桥") }
        } else {
            tryRestoreStart(settings, state)
        }
    }

    /**
     * Attempts one background START carrying the freshly saved state, at most once per
     * [RESTORE_START_INTERVAL_MS]. The attempt itself consumes the window, so an OS that
     * rejects the start is not retried in a loop; the outcome is persisted as a word plus,
     * on failure, only the exception class name.
     */
    private fun tryRestoreStart(settings: NavigationSettings, state: StateMessage) {
        val elapsed = SystemClock.elapsedRealtime()
        val last = lastRestoreAttemptElapsedMs
        if (last != null && elapsed - last < RESTORE_START_INTERVAL_MS) return
        lastRestoreAttemptElapsedMs = elapsed
        val wallMs = System.currentTimeMillis()
        val outcome = try {
            startForegroundService(Intent(this, ProbeForegroundService::class.java).setAction(ProbeActions.START)
                .putExtra(ProbeForegroundService.EXTRA_STATE, NavCodec.encodeToString(state)))
            RESTORE_OK
        } catch (e: RuntimeException) {
            RESTORE_FAILED_PREFIX + e.javaClass.simpleName
        }
        settings.lastRestoreText = outcome
        settings.lastRestoreAtMs = wallMs
        recordTimelineEvent(wallMs, TimelineEvent.RECOVERY_RESULT, outcome)
    }
    /** Writes the wake-lease flag; only a false-to-true edge asks for one auto launch. */
    private fun updateNavigationPresent(present: Boolean, canAutoLaunch: Boolean = true) {
        val previous = ProbeRuntime.wakePolicy.amapNavigationPresent
        ProbeRuntime.wakePolicy.amapNavigationPresent = present
        if (!previous && present && canAutoLaunch) WearAutoLaunch.onNavigationStarted(this, ::scheduleResendAfterLaunch)
    }

    // ---- Fluid-cloud (OPPO/ColorOS Seedling SDK) logcat tap ----

    private fun startFluidReader() {
        // Always stop any existing reader first.  After a silent disconnect/reconnect
        // (where onListenerDisconnected was not called), the old reader may still be
        // running with a stale lastFirstDesc — which would cause it to deduplicate the
        // current navigation instruction and never republish.  Restarting ensures the
        // first matching logcat line always publishes.
        stopFluidReader()
        // Initialize Shizuku and request permission if needed (for OPPO/ColorOS).
        ShizukuManager.init()
        ShizukuManager.requestPermissionIfNeeded()
        fluidReader = FluidCloudReader(
            context = this,
            turns = turns,
            onNavigationPresent = ::onFluidNavigationPresent,
        ).also { it.start() }
    }

    private fun stopFluidReader() {
        fluidReader?.stop()
        fluidReader = null
    }

    /**
     * Called from [FluidCloudReader] when the fluid-cloud stream indicates navigation
     * started or ended.  We merge this with the notification-based [tracked] set: if
     * either source says navigation is present, the wake-lease stays on.
     */
    private fun onFluidNavigationPresent(present: Boolean, canAutoLaunch: Boolean) {
        // The notification listener's tracked set is the primary source; fluid cloud
        // only supplements.  If notifications already track a session, don't override.
        if (present) {
            if (tracked.isEmpty()) updateNavigationPresent(true, canAutoLaunch)
        } else {
            // Only clear if notifications also have nothing tracked.
            if (tracked.isEmpty()) {
                updateNavigationPresent(false, false)
                WearAutoLaunch.onNavigationEnded()
                handler.removeCallbacks(resendAfterLaunch)
            }
        }
    }

    /** One pending resend per launch; a newer launch replaces the older timer. */
    private fun scheduleResendAfterLaunch() {
        handler.removeCallbacks(resendAfterLaunch)
        handler.postDelayed(resendAfterLaunch, RESEND_AFTER_LAUNCH_MS)
    }

    /** Re-sends the newest in-memory state as UPDATE; restore would strip the navigation content. */
    private fun resendLatestUpdate() {
        val state = latestPublished ?: return
        try {
            startService(Intent(this, ProbeForegroundService::class.java).setAction(ProbeActions.UPDATE)
                .putExtra(ProbeForegroundService.EXTRA_STATE, NavCodec.encodeToString(state)))
        } catch (e: RuntimeException) { ProbeRuntime.session.onSubmitFailed("后台更新未启动，请打开导航桥") }
    }

    override fun onDestroy() {
        stopRebindChecker()
        stopFluidReader()
        turns.reset()
        updateNavigationPresent(false, canAutoLaunch = false)
        WearAutoLaunch.onNavigationEnded()
        handler.removeCallbacks(resendAfterLaunch)
        if (connected === this) {
            connected = null
            publish(AmapCloseout.listenerDisconnected())
        }
        removal?.let(handler::removeCallbacks)
        removal = null
        super.onDestroy()
    }
}
