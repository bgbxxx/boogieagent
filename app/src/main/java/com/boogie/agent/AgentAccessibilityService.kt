package com.boogie.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import android.util.Base64
import android.app.ActivityOptions
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

class AgentAccessibilityService : AccessibilityService() {

    companion object {
        var instance: AgentAccessibilityService? = null
        private const val MAX_STEPS = 500
    }

    private val agentExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "NiobiAgentBg").apply { isDaemon = true }
    }
    private val agentDispatcher = agentExecutor.asCoroutineDispatcher()
    private val serviceScope = CoroutineScope(agentDispatcher + SupervisorJob())
    private var loopJob: Job? = null
    private lateinit var prefs: PrefsManager
    private lateinit var gemini: GeminiApiClient
    private val session = AgentSession()
    private val uiDiffWatcher by lazy { UiDiffWatcher(packageName) { getActiveRootWindow() } }
    private val nodeMap = java.util.concurrent.ConcurrentHashMap<String, AccessibilityNodeInfo>()

    // Делегаты состояния текущей задачи в единую стейт-машину AgentSession
    private var lastTypedText: String
        get() = session.lastTypedText
        set(v) { session.lastTypedText = v }
    private var lastTypedTargetY: Int
        get() = session.lastTypedTargetY
        set(v) { session.lastTypedTargetY = v }
    private var hasSentMessageInTask: Boolean
        get() = session.hasSentMessageInTask
        set(v) { session.hasSentMessageInTask = v }
    private var blockedPrematureDoneCount: Int
        get() = session.blockedPrematureDoneCount
        set(v) { session.blockedPrematureDoneCount = v }
    private var lastActionSig: String
        get() = session.lastActionSig
        set(v) { session.lastActionSig = v }
    private var repeatCount: Int
        get() = session.repeatCount
        set(v) { session.repeatCount = v }
    private var uiUpdateSignal: CompletableDeferred<Unit>?
        get() = session.uiUpdateSignal
        set(v) { session.uiUpdateSignal = v }
    private var hasBlindListRows: Boolean
        get() = session.hasBlindListRows
        set(v) { session.hasBlindListRows = v }
    private var informativeTextCount: Int
        get() = session.informativeTextCount
        set(v) { session.informativeTextCount = v }
    private var currentIncomingReply: String
        get() = session.currentIncomingReply
        set(v) { session.currentIncomingReply = v }
    private var hasCompletedWaitReply: Boolean
        get() = session.hasCompletedWaitReply
        set(v) { session.hasCompletedWaitReply = v }
    private var agentTargetPackage: String
        get() = session.agentTargetPackage
        set(v) { session.agentTargetPackage = v }
    private var goalEditedWhilePaused: Boolean
        get() = session.goalEditedWhilePaused
        set(v) { session.goalEditedWhilePaused = v }
    private var apiCanceledByPause: Boolean
        get() = session.apiCanceledByPause
        set(v) { session.apiCanceledByPause = v }
    private var activeApiJob: Job?
        get() = session.activeApiJob
        set(v) { session.activeApiJob = v }
    private var activeApiPauseCancelFlag: java.util.concurrent.atomic.AtomicBoolean?
        get() = session.activeApiPauseCancelFlag
        set(v) { session.activeApiPauseCancelFlag = v }
    private var forceNextVision: Boolean
        get() = session.forceNextVision
        set(v) { session.forceNextVision = v }
    private var prevStepUiJson: String
        get() = session.prevStepUiJson
        set(v) { session.prevStepUiJson = v }
    private var prevVisualSamples: VisualSampleGrid?
        get() = session.prevVisualSamples
        set(v) { session.prevVisualSamples = v }
    private var lastCapturedVisualSamples: VisualSampleGrid?
        get() = session.lastCapturedVisualSamples
        set(v) { session.lastCapturedVisualSamples = v }
    private var visualNoiseFloor: Float
        get() = session.visualNoiseFloor
        set(v) { session.visualNoiseFloor = v }
    private var lastVisualDiffPkg: String
        get() = session.lastVisualDiffPkg
        set(v) { session.lastVisualDiffPkg = v }
    private var lastActionTargetX: Int
        get() = session.lastActionTargetX
        set(v) { session.lastActionTargetX = v }
    private var lastActionTargetY: Int
        get() = session.lastActionTargetY
        set(v) { session.lastActionTargetY = v }
    private val recentFailedCoords get() = session.recentFailedCoords
    private var consecutiveNoEffectSteps: Int
        get() = session.consecutiveNoEffectSteps
        set(v) { session.consecutiveNoEffectSteps = v }
    private var consecutiveGameWaits: Int
        get() = session.consecutiveGameWaits
        set(v) { session.consecutiveGameWaits = v }
    private var lastBatchSig: String
        get() = session.lastBatchSig
        set(v) { session.lastBatchSig = v }
    private var batchRepeatCount: Int
        get() = session.batchRepeatCount
        set(v) { session.batchRepeatCount = v }
    private var lastExecutedSummary: String
        get() = session.lastExecutedSummary
        set(v) { session.lastExecutedSummary = v }
    private var lastStepFeedback: String
        get() = session.lastStepFeedback
        set(v) { session.lastStepFeedback = v }
    private var lastStepWasPassiveWait: Boolean
        get() = session.lastStepWasPassiveWait
        set(v) { session.lastStepWasPassiveWait = v }
    private var lastStepWasBlocked: Boolean
        get() = session.lastStepWasBlocked
        set(v) { session.lastStepWasBlocked = v }
    private var sameUiStreak: Int
        get() = session.sameUiStreak
        set(v) { session.sameUiStreak = v }
    private var openedNotificationsInGoal: Boolean
        get() = session.openedNotificationsInGoal
        set(v) { session.openedNotificationsInGoal = v }
    private var totalApiRequestsInTask: Int
        get() = session.totalApiRequestsInTask
        set(v) { session.totalApiRequestsInTask = v }
    private var lastScreenDumpMs: Long
        get() = session.lastScreenDumpMs
        set(v) { session.lastScreenDumpMs = v }
    private var waitUserSkipRequested: Boolean
        get() = session.waitUserSkipRequested
        set(v) { session.waitUserSkipRequested = v }
    private var actionAlreadyWaitedUi: Boolean
        get() = session.actionAlreadyWaitedUi
        set(v) { session.actionAlreadyWaitedUi = v }

    private val isDiffWatchActive: Boolean get() = uiDiffWatcher.isActive
    private val lastIncomingMessageMs: Long get() = uiDiffWatcher.lastIncomingMessageMs
    private var incomingMessageSignal: CompletableDeferred<Unit>?
        get() = uiDiffWatcher.incomingMessageSignal
        set(v) { uiDiffWatcher.incomingMessageSignal = v }

    @Volatile private var lastMiniWindowBounds: Rect = Rect()
    @Volatile private var pendingMiniWindowApply: Boolean = false
    @Volatile private var modeChangedAtMs: Long = 0L
    @Volatile private var userMiniWindowPauseUntilMs: Long = 0L
    @Volatile private var isAgentPerformingAction: Boolean = false
    @Volatile private var agentActionFinishedAtMs: Long = 0L
    private val uiPreviewRegex = Regex("\"[td]\":\"([^\"]{1,36})\"")
    private var lastPauseLogMs: Long = 0L
    private var effectsOverlay: AgentEffectsOverlay? = null
    private var effectsWatcherJob: Job? = null
    private var ghostEasterEggJob: Job? = null
    @Volatile private var isGhostEasterEggRunning: Boolean = false

    private fun getMiniWindowBounds(): Rect {
        val dm = resources.displayMetrics
        val w = (dm.widthPixels * 0.46f).toInt().coerceAtLeast(360)
        val h = (dm.heightPixels * 0.44f).toInt().coerceAtLeast(640)
        val left = dm.widthPixels - w - 24
        val top = 140
        return Rect(left, top, left + w, top + h)
    }

    fun onWindowModeChanged(mode: WindowMode) {
        if (mode == WindowMode.FULLSCREEN) {
            lastMiniWindowBounds = Rect()
            pendingMiniWindowApply = false
        } else {
            if (mode == WindowMode.FREEFORM) {
                lastMiniWindowBounds = getMiniWindowBounds()
            }
            pendingMiniWindowApply = true
            modeChangedAtMs = android.os.SystemClock.elapsedRealtime()
        }
        AgentState.addLog("Режим окна: ${mode.label}")
    }

    private suspend fun applyPendingMiniWindowIfReady(fromPauseResume: Boolean) {
        if (!pendingMiniWindowApply) return
        if (!fromPauseResume && (android.os.SystemClock.elapsedRealtime() - modeChangedAtMs) < 1200L) return
        pendingMiniWindowApply = false
        if (AgentState.windowMode != WindowMode.FULLSCREEN) {
            isAgentPerformingAction = true
            try {
                ensureMiniWindowIfNeeded()
            } finally {
                isAgentPerformingAction = false
                agentActionFinishedAtMs = android.os.SystemClock.elapsedRealtime()
            }
        }
    }

    private fun buildLaunchOptionsBundle(): Bundle? {
        if (AgentState.windowMode != WindowMode.FREEFORM || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        return try {
            val bounds = getMiniWindowBounds()
            lastMiniWindowBounds = bounds
            val opts = ActivityOptions.makeBasic()
            opts.setLaunchBounds(bounds)
            val bundle = opts.toBundle() ?: Bundle()
            bundle.putInt("android.activity.windowingMode", 5)
            AgentState.addDetailedOnly("[LAUNCH] Bundle Freeform rect=${bounds.left},${bounds.top}-${bounds.right},${bounds.bottom} ; wm=5")
            bundle
        } catch (e: Exception) {
            AgentState.addDetailedOnly("[LAUNCH] Bundle err: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun matchesTargetPackage(pkg: String): Boolean {
        if (agentTargetPackage.isEmpty()) return true
        val pLow = pkg.lowercase()
        val tLow = agentTargetPackage.lowercase()
        if (pLow.contains(tLow)) return true
        if ((tLow.contains("telegram") || tLow.contains("exteragram") || tLow == "tg") &&
            (pLow.contains("telegram") || pLow.contains("exteragram") || pLow.contains("challegram"))
        ) return true
        return false
    }

    private fun isWindowFloating(rect: Rect): Boolean {
        val dm = resources.displayMetrics
        if (rect.width() <= 0 || rect.height() <= 0) return false
        val wRatio = rect.width().toFloat() / dm.widthPixels.coerceAtLeast(1)
        val hRatio = rect.height().toFloat() / dm.heightPixels.coerceAtLeast(1)
        return wRatio < 0.88f || hRatio < 0.82f
    }

    private fun getActiveRootWindow(): AccessibilityNodeInfo? {
        if (AgentState.isMiniWindowMode) {
            val appWins = (windows ?: emptyList()).mapNotNull { w ->
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@mapNotNull null
                val r = w.root ?: return@mapNotNull null
                Triple(w, r, r.packageName?.toString() ?: "")
            }
            val realAppWins = appWins.filter { (_, _, pkg) ->
                pkg.isNotEmpty() && pkg != packageName && !RomAdapter.isLauncherPackage(pkg) && !pkg.contains("systemui")
            }
            fun isAliasTarget(pkg: String): Boolean {
                if (matchesTargetPackage(pkg)) return true
                val t = agentTargetPackage.lowercase()
                val p = pkg.lowercase()
                return (t.contains("bard") && p == "com.google.android.googlequicksearchbox") ||
                    (p.contains("bard") && t == "com.google.android.googlequicksearchbox")
            }
            val targetWin = (if (agentTargetPackage.isNotEmpty()) realAppWins.firstOrNull { (_, _, p) -> isAliasTarget(p) } else null)
                ?: realAppWins.firstOrNull { (w, _, _) -> isWindowFloating(Rect().also { w.getBoundsInScreen(it) }) }
                ?: realAppWins.firstOrNull()
                ?: appWins.firstOrNull { (_, _, p) -> p.isNotEmpty() && p != packageName && !RomAdapter.isLauncherPackage(p) }
            if (targetWin != null) {
                val r = Rect().also { targetWin.first.getBoundsInScreen(it) }
                if (isWindowFloating(r)) lastMiniWindowBounds = r
                return targetWin.second
            }
        }
        val raw = rootInActiveWindow
        if (raw != null) {
            val winType = raw.window?.type
            val isOverlayWin = winType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                winType == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
            if (!isOverlayWin) return raw
        }
        val appWin = (windows ?: emptyList())
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .firstOrNull { w ->
                val p = w.root?.packageName?.toString() ?: ""
                p.isNotEmpty() && p != packageName && !RomAdapter.isLauncherPackage(p)
            }
        return appWin?.root ?: raw
    }

    private fun collectRecentsNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int = 0
    ) {
        if (node == null || depth > 22 || !node.isVisibleToUser) return
        val text = node.text?.toString()?.trim() ?: ""
        val desc = node.contentDescription?.toString()?.trim() ?: ""
        val vid = node.viewIdResourceName ?: ""
        if (node.isClickable || text.isNotEmpty() || desc.isNotEmpty() || vid.isNotEmpty()) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            collectRecentsNodes(node.getChild(i), out, depth + 1)
        }
    }


    private fun clickNodeOrBounds(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        while (cur != null && !cur.isClickable) {
            cur = cur.parent
        }
        if (cur != null) {
            val rr = Rect().also { node.getBoundsInScreen(it) }
            if (rr.width() > 0 && rr.height() > 0) {
                OverlayService.instance?.peekScreenRect(rr, 620L)
                effectsOverlay?.dimEdgeNear(rr.centerX().toFloat(), rr.centerY().toFloat())
            }
            if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                if (shouldShowCursorEffect() && rr.width() > 0 && rr.height() > 0) {
                    effectsOverlay?.showTap(rr.centerX().toFloat(), rr.centerY().toFloat())
                }
                return true
            }
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        val (sw, sh) = getRealScreenSize()
        if (r.width() > 0 && r.height() > 0 && r.intersect(0, 0, sw, sh)) {
            dispatchGestureTap(r.centerX(), r.centerY())
            return true
        }
        return false
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
                val b = wm.maximumWindowMetrics.bounds
                Pair(b.width(), b.height())
            } else {
                val dm = resources.displayMetrics
                Pair(dm.widthPixels, dm.heightPixels)
            }
        } catch (_: Exception) {
            val dm = resources.displayMetrics
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription, timeoutMs: Long = 2500L): Boolean {
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }, null)
                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
    }

    private suspend fun performGestureSwipeWithHold(
        x1: Int, y1: Int, x2: Int, y2: Int, moveMs: Long, holdMs: Long
    ): Boolean {
        val overlay = OverlayService.instance
        val needPass = overlay?.intersectsSegment(x1, y1, x2, y2) == true
        if (needPass) overlay?.peekScreenSegment(x1, y1, x2, y2, holdMs = moveMs + holdMs + 400L)
        effectsOverlay?.dimEdgeNear(x1.toFloat(), y1.toFloat())
        return try {
            if (needPass) overlay?.setPassThroughSync(true)
            val movePath = Path().apply {
                moveTo(x1.toFloat(), y1.toFloat())
                lineTo(x2.toFloat(), y2.toFloat())
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && holdMs > 0L) {
                val stroke1 = GestureDescription.StrokeDescription(movePath, 0L, moveMs, true)
                val ok1 = dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke1).build(), (moveMs + 1500L).coerceAtLeast(2500L))
                if (!ok1) return false
                val maxW = resources.displayMetrics.widthPixels.coerceAtLeast(2)
                val holdX = if (x2 + 1 < maxW) x2 + 1 else (x2 - 1).coerceAtLeast(0)
                val holdPath = Path().apply {
                    moveTo(x2.toFloat(), y2.toFloat())
                    lineTo(holdX.toFloat(), y2.toFloat())
                }
                val stroke2 = stroke1.continueStroke(holdPath, 0L, holdMs, false)
                dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke2).build(), (holdMs + 1500L).coerceAtLeast(2500L))
            } else {
                val stroke = GestureDescription.StrokeDescription(movePath, 0L, moveMs)
                dispatchGestureSuspend(GestureDescription.Builder().addStroke(stroke).build(), (moveMs + 1500L).coerceAtLeast(2500L))
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            AgentState.addDetailedOnly("[MINI] Gesture err: ${e.javaClass.simpleName}: ${e.message}")
            false
        } finally {
            if (needPass) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                overlay?.setPassThroughSync(false)
                overlay?.endPeekSoon()
            }
        }
    }

    private suspend fun ensureMiniWindowIfNeeded() {
        val mode = AgentState.windowMode
        if (mode == WindowMode.FULLSCREEN) return
        var root = getActiveRootWindow() ?: return
        val pkg = root.packageName?.toString() ?: ""
        if (pkg.isEmpty() || pkg == packageName || RomAdapter.isLauncherPackage(pkg) || pkg.contains("systemui")) return

        var rect = Rect()
        root.getBoundsInScreen(rect)
        if (isWindowFloating(rect)) {
            delay(420L)
            val settledRoot = getActiveRootWindow()
            val settledPkg = settledRoot?.packageName?.toString() ?: ""
            if (settledRoot == null || settledPkg != pkg) {
                AgentState.addDetailedOnly("[MINI] Целевое окно изменилось во время стабилизации ($pkg -> $settledPkg)")
                return
            }
            val settledRect = Rect().also { settledRoot.getBoundsInScreen(it) }
            if (settledRect != rect) {
                AgentState.addDetailedOnly("[MINI] Анимация запуска ($pkg): ${rect.left},${rect.top}-${rect.right},${rect.bottom} -> ${settledRect.left},${settledRect.top}-${settledRect.right},${settledRect.bottom}")
            }
            root = settledRoot
            rect = settledRect
        }
        if (mode == WindowMode.FREEFORM) {
            if (isWindowFloating(rect)) {
                lastMiniWindowBounds = rect
                AgentState.addDetailedOnly("[MINI] Уже в окне (Freeform): $pkg (${rect.left},${rect.top}-${rect.right},${rect.bottom})")
            } else {
                AgentState.addDetailedOnly("[MINI] Перевожу $pkg в Freeform (wm=5)...")
                launchAppSmart(pkg)
                delay(700L)
                val afterRoot = getActiveRootWindow()
                val afterPkg = afterRoot?.packageName?.toString() ?: ""
                val afterRect = Rect().also { afterRoot?.getBoundsInScreen(it) }
                if (isWindowFloating(afterRect) && (afterPkg == pkg || matchesTargetPackage(afterPkg))) lastMiniWindowBounds = afterRect
                AgentState.addDetailedOnly("[MINI] Итог Freeform: rect=${afterRect.left},${afterRect.top}-${afterRect.right},${afterRect.bottom} floating=${isWindowFloating(afterRect)}")
            }
            return
        }
        if (mode == WindowMode.SPLIT) {
            val dmSplit = resources.displayMetrics
            val alreadySplit = (rect.width() >= (dmSplit.widthPixels * 0.90f).toInt() && rect.height() < (dmSplit.heightPixels * 0.82f).toInt()) ||
                (rect.height() >= (dmSplit.heightPixels * 0.90f).toInt() && rect.width() < (dmSplit.widthPixels * 0.85f).toInt())
            if (alreadySplit) {
                lastMiniWindowBounds = rect
                AgentState.addDetailedOnly("[MINI] Уже в Split: $pkg (${rect.left},${rect.top}-${rect.right},${rect.bottom})")
                return
            }
            AgentState.addDetailedOnly("[MINI] Перевожу в разделённый экран ($pkg)...")
            val ok = performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
            delay(850L)
            val afterRoot = getActiveRootWindow()
            val afterPkg = afterRoot?.packageName?.toString() ?: ""
            val afterRect = Rect().also { afterRoot?.getBoundsInScreen(it) }
            val isNowFloat = isWindowFloating(afterRect)
            if (isNowFloat && (afterPkg == pkg || matchesTargetPackage(afterPkg))) lastMiniWindowBounds = afterRect
            AgentState.addDetailedOnly("[MINI] Итог Split: ok=$ok pkg=${afterRoot?.packageName} rect=${afterRect.left},${afterRect.top}-${afterRect.right},${afterRect.bottom} floating=$isNowFloat")
            return
        }
        if (isWindowFloating(rect)) {
            lastMiniWindowBounds = rect
            AgentState.addDetailedOnly("[MINI] Уже в окне (${mode.shortLabel}): $pkg (${rect.left},${rect.top}-${rect.right},${rect.bottom})")
            return
        }

        if (mode == WindowMode.GESTURE) {
            val (realW, realH) = getRealScreenSize()
            val rom = RomAdapter.current
            val spec = rom.buildFloatingGesture(realW, realH)
            if (spec == null) {
                AgentState.addDetailedOnly("[MINI] Оболочка ${rom.displayName} не поддерживает жест мини-окна — пробую Split")
                performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
                delay(850L)
                return
            }
            AgentState.addDetailedOnly("[MINI] Жест ${rom.displayName} ($pkg): (${spec.startX},${spec.startY})->(${spec.endX},${spec.endY}) screen=${realW}x${realH}")
            val ok = performGestureSwipeWithHold(spec.startX, spec.startY, spec.endX, spec.endY, spec.moveMs, spec.holdMs)
            delay(900L)
            val afterRoot = getActiveRootWindow()
            val afterRect = Rect().also { afterRoot?.getBoundsInScreen(it) }
            val afterPkg = afterRoot?.packageName?.toString() ?: ""
            val isNowFloat = isWindowFloating(afterRect)
            if (isNowFloat && (afterPkg == pkg || matchesTargetPackage(afterPkg))) lastMiniWindowBounds = afterRect
            AgentState.addDetailedOnly("[MINI] Итог жеста (${rom.displayName}): ok=$ok pkg=${afterRoot?.packageName} rect=${afterRect.left},${afterRect.top}-${afterRect.right},${afterRect.bottom} floating=$isNowFloat")
            return
        }

        val rom = RomAdapter.current
        if (!rom.supportsRecentsMiniWindow) {
            AgentState.addDetailedOnly("[MINI] ${rom.displayName}: Recents мини-окно не поддерживается, пробую Split")
            performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
            delay(850L)
            return
        }

        val appLabel = try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai)?.toString()?.trim()?.lowercase() ?: ""
        } catch (_: Exception) { "" }

        AgentState.addDetailedOnly("[MINI] Полноэкранное окно ($pkg ${rect.width()}x${rect.height()}, rom=${rom.shortTag}, label=$appLabel), перевожу через Recents...")
        if (!performGlobalAction(GLOBAL_ACTION_RECENTS)) {
            AgentState.addDetailedOnly("[MINI] GLOBAL_ACTION_RECENTS отклонён системой")
            return
        }
        delay(800L)

        val dm = resources.displayMetrics
        fun isSmallCandidate(n: AccessibilityNodeInfo): Boolean {
            val r = Rect().also { n.getBoundsInScreen(it) }
            if (r.width() <= 0 || r.height() <= 0) return false
            if (r.width() > dm.widthPixels * 0.88f && r.height() > dm.heightPixels * 0.50f) return false
            return true
        }

        val smallWinTextKeys = rom.smallWindowKeywords
        val menuKeys = listOf(
            "more", "menu", "arrow", "drop", "option", "expand", "multi", "task_menu", "header", "app_icon",
            "меню", "ещё", "еще", "больше", "дополн", "параметр", "действ"
        )
        val ignoreIds = listOf("floating_icon", "clear", "clean", "trash", "workspace", "scrim")

        fun isSystemBarNode(n: AccessibilityNodeInfo): Boolean {
            val idLow = (n.viewIdResourceName ?: "").lowercase()
            val resName = idLow.substringAfterLast('/')
            val isClockBar = resName.contains("clock") && (idLow.startsWith("com.android.systemui") || idLow.contains("status_bar"))
            return idLow.contains("status_bar") || idLow.contains("navigation_bar") ||
                idLow.contains("notification_icon") || idLow.contains("system_icon") ||
                idLow.contains("mobile_") || idLow.contains("cutout") || isClockBar ||
                idLow.contains("gesture_bar")
        }

        fun scanAllRecents(): List<AccessibilityNodeInfo> {
            val all = mutableListOf<AccessibilityNodeInfo>()
            val scannedWinIds = HashSet<Int>()
            val wins = windows ?: emptyList()
            for (w in wins) {
                val wRoot = w.root ?: continue
                val wPkg = wRoot.packageName?.toString() ?: ""
                if (wPkg == packageName || wPkg == pkg) continue
                val wr = Rect().also { w.getBoundsInScreen(it) }
                val isTopStatusBar = wPkg.contains("systemui") && wr.top <= 20 && wr.height() < (dm.heightPixels * 0.08f).toInt()
                val isBottomNavBar = wPkg.contains("systemui") && wr.bottom >= dm.heightPixels - 20 && wr.height() < (dm.heightPixels * 0.08f).toInt()
                scannedWinIds.add(w.id)
                if (isTopStatusBar || isBottomNavBar) continue
                collectRecentsNodes(wRoot, all)
            }
            val activeRoot = rootInActiveWindow
            if (activeRoot != null && activeRoot.windowId !in scannedWinIds) {
                val aPkg = activeRoot.packageName?.toString() ?: ""
                if (aPkg.isNotEmpty() && aPkg != packageName && aPkg != pkg) {
                    collectRecentsNodes(activeRoot, all)
                }
            }
            return all.filterNot { isSystemBarNode(it) }
        }

        fun findSmallWindowBtn(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
            return nodes.firstOrNull { n ->
                if (!isSmallCandidate(n)) return@firstOrNull false
                val idLow = (n.viewIdResourceName ?: "").lowercase()
                if (ignoreIds.any { idLow.contains(it) }) return@firstOrNull false
                val td = ((n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: "") + " " + idLow).lowercase().trim()
                td.isNotEmpty() && smallWinTextKeys.any { td.contains(it) }
            }
        }

        fun resolveHeaderMenuTarget(container: AccessibilityNodeInfo): AccessibilityNodeInfo {
            val idLow = (container.viewIdResourceName ?: "").lowercase()
            if (!idLow.contains("task_header") && container.childCount == 0) return container
            val children = mutableListOf<AccessibilityNodeInfo>()
            fun walk(n: AccessibilityNodeInfo?, depth: Int) {
                if (n == null || depth > 5 || !n.isVisibleToUser) return
                if (n !== container) {
                    val r = Rect().also { n.getBoundsInScreen(it) }
                    if (r.width() > 0 && r.height() > 0 && n.isClickable) {
                        children.add(n)
                    }
                }
                for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
            }
            walk(container, 0)
            if (children.isEmpty()) return container
            val explicit = children.firstOrNull { c ->
                val comb = ((c.viewIdResourceName ?: "") + " " + (c.contentDescription?.toString() ?: "") + " " + (c.text?.toString() ?: "")).lowercase()
                comb.contains("more") || comb.contains("menu") || comb.contains("option") || comb.contains("ещ") || comb.contains("меню")
            }
            return explicit ?: children.maxByOrNull { c -> Rect().also { c.getBoundsInScreen(it) }.right } ?: container
        }

        var nodes = scanAllRecents()
        var smallBtn = findSmallWindowBtn(nodes)
        var openedSubMenu = false

        if (smallBtn == null) {
            val headerLimitY = (dm.heightPixels * 0.52f).toInt()
            val screenCenterX = dm.widthPixels / 2
            val minCenterX = (dm.widthPixels * 0.16f).toInt()
            val maxCenterX = (dm.widthPixels * 0.94f).toInt()

            fun isAppInfoButton(n: AccessibilityNodeInfo): Boolean {
                val idLow = (n.viewIdResourceName ?: "").lowercase()
                val descLow = (n.contentDescription?.toString() ?: "").lowercase()
                return idLow.contains("miui.home:id/icon") ||
                    descLow.contains("сведения о приложении") ||
                    descLow.contains("app info")
            }

            fun isCenterCardArea(n: AccessibilityNodeInfo): Boolean {
                val r = Rect().also { n.getBoundsInScreen(it) }
                return r.centerX() in minCenterX..maxCenterX
            }

            fun pickBestCentered(cands: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
                return cands.minByOrNull { n ->
                    val r = Rect().also { n.getBoundsInScreen(it) }
                    val dist = kotlin.math.abs(r.centerX() - screenCenterX)
                    val clickPenalty = if (n.isClickable) 0 else 180
                    dist + clickPenalty
                }
            }

            val rawMenuBtn = pickBestCentered(nodes.filter { n ->
                if (!isSmallCandidate(n) || isAppInfoButton(n) || !isCenterCardArea(n)) return@filter false
                val idLow = (n.viewIdResourceName ?: "").lowercase()
                rom.recentsHeaderIds.any { idLow.contains(it) }
            }) ?: pickBestCentered(nodes.filter { n ->
                if (!isSmallCandidate(n) || isAppInfoButton(n) || !isCenterCardArea(n)) return@filter false
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (r.top !in 50..headerLimitY) return@filter false
                val idLow = (n.viewIdResourceName ?: "").lowercase()
                if (ignoreIds.any { idLow.contains(it) }) return@filter false
                val txtLow = (n.text?.toString() ?: "").lowercase().trim()
                val descLow = (n.contentDescription?.toString() ?: "").lowercase().trim()
                if (txtLow.contains("очист") || descLow.contains("очист") || descLow.contains("навигац")) return@filter false
                val combined = "$txtLow $descLow $idLow"
                menuKeys.any { combined.contains(it) }
            }) ?: pickBestCentered(nodes.filter { n ->
                if (!isSmallCandidate(n) || isAppInfoButton(n) || !isCenterCardArea(n) || appLabel.isEmpty()) return@filter false
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (r.top !in 50..headerLimitY) return@filter false
                val txtLow = (n.text?.toString() ?: "").lowercase().trim()
                val descLow = (n.contentDescription?.toString() ?: "").lowercase().trim()
                txtLow == appLabel || descLow == appLabel || (appLabel.length >= 4 && (txtLow.contains(appLabel) || descLow.contains(appLabel)))
            })

            val menuBtn = rawMenuBtn?.let { resolveHeaderMenuTarget(it) }

            if (menuBtn != null) {
                val mr = Rect().also { menuBtn.getBoundsInScreen(it) }
                val idLow = (menuBtn.viewIdResourceName ?: "").lowercase()
                if (idLow.contains("vivo.recents")) {
                    val tapX = (mr.left + minOf((mr.width() * 0.30f).toInt(), 120)).coerceIn(mr.left + 12, (mr.right - 12).coerceAtLeast(mr.left + 12))
                    val tapY = mr.centerY()
                    AgentState.addDetailedOnly("[MINI] Жест-тап по заголовку (${rom.displayName}): id=${menuBtn.viewIdResourceName} click=${menuBtn.isClickable} txt=${menuBtn.text} (${mr.left},${mr.top}-${mr.right},${mr.bottom}) -> ($tapX,$tapY)")
                    dispatchGestureTapSuspend(tapX, tapY)
                    delay(650L)
                } else if (idLow.contains("oplus_task_header") && !menuBtn.isClickable && mr.width() > 260) {
                    AgentState.addDetailedOnly("[MINI] Жму заголовок/меню карточки (${rom.displayName}): id=${menuBtn.viewIdResourceName} desc=${menuBtn.contentDescription} txt=${menuBtn.text} (${mr.left},${mr.top}-${mr.right},${mr.bottom})")
                    dispatchGestureTapSuspend((mr.right - 44).coerceAtLeast(mr.centerX()), mr.centerY())
                    delay(550L)
                } else {
                    AgentState.addDetailedOnly("[MINI] Жму заголовок/меню карточки (${rom.displayName}): id=${menuBtn.viewIdResourceName} desc=${menuBtn.contentDescription} txt=${menuBtn.text} (${mr.left},${mr.top}-${mr.right},${mr.bottom})")
                    clickNodeOrBounds(menuBtn)
                    delay(550L)
                }
                openedSubMenu = true
                nodes = scanAllRecents()
                smallBtn = findSmallWindowBtn(nodes)
            } else if (rom.tryCardLongPressInRecents) {
                val cardAnchor = nodes.firstOrNull { n ->
                    val idLow = (n.viewIdResourceName ?: "").lowercase()
                    val txtLow = (n.text?.toString() ?: "").lowercase().trim()
                    val descLow = (n.contentDescription?.toString() ?: "").lowercase().trim()
                    (idLow.contains("miui.home:id/icon") || idLow.contains("title")) &&
                        (appLabel.isEmpty() || txtLow.contains(appLabel) || descLow.contains(appLabel))
                }
                val (cx, cy) = if (cardAnchor != null) {
                    val ir = Rect().also { cardAnchor.getBoundsInScreen(it) }
                    val px = (ir.left + dm.widthPixels * 0.18f).toInt().coerceIn(80, (dm.widthPixels - 80).coerceAtLeast(80))
                    val py = (ir.bottom + dm.heightPixels * 0.14f).toInt().coerceIn(220, (dm.heightPixels - 240).coerceAtLeast(220))
                    Pair(px, py)
                } else {
                    Pair((dm.widthPixels * 0.28f).toInt(), (dm.heightPixels * 0.45f).toInt())
                }
                AgentState.addDetailedOnly("[MINI] Долгое нажатие карточки Recents (${rom.displayName}) в ($cx,$cy) anchor=${cardAnchor != null}")
                openedSubMenu = performGestureSwipeWithHold(cx, cy, cx + 1, cy, 50L, 700L)
                delay(650L)
                nodes = scanAllRecents()
                smallBtn = findSmallWindowBtn(nodes)
            }
        }

        if (smallBtn != null) {
            val sr = Rect().also { smallBtn.getBoundsInScreen(it) }
            val ok = clickNodeOrBounds(smallBtn)
            AgentState.addDetailedOnly("[MINI] Нажал мини-окно (${rom.displayName}): id=${smallBtn.viewIdResourceName} desc=${smallBtn.contentDescription} txt=${smallBtn.text} (${sr.left},${sr.top}-${sr.right},${sr.bottom}) ok=$ok")
            delay(900L)
            val afterRoot = getActiveRootWindow()
            val afterRect = Rect().also { afterRoot?.getBoundsInScreen(it) }
            val afterPkg = afterRoot?.packageName?.toString() ?: ""
            val isNowFloat = isWindowFloating(afterRect)
            if (isNowFloat && (afterPkg == pkg || matchesTargetPackage(afterPkg))) lastMiniWindowBounds = afterRect
            AgentState.addDetailedOnly("[MINI] Итог перевода (${rom.displayName}): pkg=${afterRoot?.packageName} rect=${afterRect.left},${afterRect.top}-${afterRect.right},${afterRect.bottom} floating=$isNowFloat")
        } else {
            val dumpSample = nodes.take(35).joinToString(" ; ") { n ->
                val r = Rect().also { n.getBoundsInScreen(it) }
                val idShort = (n.viewIdResourceName ?: "").substringAfterLast("/")
                val t = (n.text?.toString() ?: "").take(24)
                val d = (n.contentDescription?.toString() ?: "").take(24)
                "[$idShort, t=$t, d=$d, c=${if (n.isClickable) 1 else 0}, ${r.left},${r.top}-${r.right},${r.bottom}]"
            }
            AgentState.addDetailedOnly("[MINI] Кнопка мини-окна не найдена в Recents (${rom.shortTag}). Узлы: $dumpSample")
            AgentState.addDetailedOnly("[MINI] Окна после тапа: ${describeOpenWindows()}")
            var curPkg = getActiveRootWindow()?.packageName?.toString() ?: ""
            if (curPkg != pkg) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(380L)
                curPkg = getActiveRootWindow()?.packageName?.toString() ?: ""
                if (openedSubMenu && curPkg != pkg && !RomAdapter.isLauncherPackage(curPkg)) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    delay(380L)
                    curPkg = getActiveRootWindow()?.packageName?.toString() ?: ""
                }
                if (curPkg != pkg) {
                    launchAppSmart(pkg)
                    delay(450L)
                }
            }
        }
    }

    private fun logSessionDiagnostics() {
        val ver = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Exception) { "?" }
        val dm = resources.displayMetrics
        AgentState.addDetailedOnly(
            "[SYS] v=$ver | ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | ${dm.widthPixels}x${dm.heightPixels}@${dm.densityDpi}dpi | ${RomAdapter.current.shortTag}"
        )
        AgentState.addDetailedOnly(
            "[CFG] windowMode=${AgentState.windowMode.id} | autoSend=${prefs.autoSendMessages} | prov=${prefs.activeProvider.id} | model=${prefs.getProviderModel(prefs.activeProvider)} | think=${prefs.thinkingMode} | keys=${prefs.getTotalConfiguredKeysCount()}(${prefs.activeProvider.shortName}:${prefs.getProviderKeysList(prefs.activeProvider).size}) | memLines=${prefs.userMemory.lines().count { it.isNotBlank() }}"
        )
    }

    private fun describeOpenWindows(): String {
        val wins = windows ?: return "windows=null"
        if (wins.isEmpty()) return "windows=empty"
        return wins.joinToString("; ") { w ->
            val pkg = w.root?.packageName?.toString() ?: "null"
            val r = Rect()
            w.getBoundsInScreen(r)
            val flags = buildString {
                if (w.isActive) append("A")
                if (w.isFocused) append("F")
            }
            "t=${w.type}[$flags] $pkg (${r.left},${r.top}-${r.right},${r.bottom})"
        }
    }

    private fun extractScreenTextItems(root: AccessibilityNodeInfo?): List<Pair<String, Int>> =
        UiTreeDumper.extractScreenTextItems(root)

    private var keyProvisionJob: kotlinx.coroutines.Job? = null
    private val keyProvisionScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default
    )

    fun startKeyProvisioning(browserAlreadyOpened: Boolean = false) {
        keyProvisionJob?.cancel()
        if (android.provider.Settings.canDrawOverlays(this)) {
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) startForegroundService(android.content.Intent(this, OverlayService::class.java)) else startService(android.content.Intent(this, OverlayService::class.java))
            } catch (_: Exception) {}
        }
        val localPrefs = PrefsManager(this)
        val existing = localPrefs.getApiKeysList().toSet()
        var skipFirstOpen = browserAlreadyOpened
            val provisioner = ApiKeyProvisioner(
            getActiveRoot = { getActiveRootWindow() },
            isBrowserPackage = { pkg -> isBrowserPackage(pkg) },
            openUrl = { url ->
                if (skipFirstOpen) {
                    skipFirstOpen = false
                    AgentState.addDetailedOnly("[KEYBOT] Браузер уже открыт из UI: $url")
                    true
                } else {
                    val uri = android.net.Uri.parse(url)
                    fun makeIntent(pkg: String? = null) = android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        uri
                    ).apply {
                        addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (!pkg.isNullOrBlank()) setPackage(pkg)
                    }
                    fun tryLaunch(intent: android.content.Intent): Boolean {
                        try {
                            startActivity(intent)
                            return true
                        } catch (e: Exception) {
                            AgentState.addDetailedOnly("[KEYBOT] startActivity(${intent.`package` ?: "default"}) err: ${e.javaClass.simpleName}: ${e.message}")
                        }
                        return try {
                            val pi = android.app.PendingIntent.getActivity(
                                this@AgentAccessibilityService,
                                4041,
                                intent,
                                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                            )
                            if (android.os.Build.VERSION.SDK_INT >= 34) {
                                val opts = android.app.ActivityOptions.makeBasic()
                                    .setPendingIntentBackgroundActivityStartMode(
                                        android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                                    )
                                pi.send(this@AgentAccessibilityService, 0, null, null, null, null, opts.toBundle())
                            } else {
                                pi.send()
                            }
                            true
                        } catch (e: Exception) {
                            AgentState.addDetailedOnly("[KEYBOT] PendingIntent(${intent.`package` ?: "default"}) err: ${e.javaClass.simpleName}: ${e.message}")
                            false
                        }
                    }
                    val candidates = listOf(
                        null,
                        "com.brave.browser",
                        "com.android.chrome",
                        "com.yandex.browser",
                        "org.mozilla.firefox",
                        "com.microsoft.emmx",
                        "com.opera.browser",
                        "com.vivo.browser"
                    )
                    var launched = false
                    for (pkg in candidates) {
                        if (tryLaunch(makeIntent(pkg))) {
                            AgentState.addDetailedOnly("[KEYBOT] openUrl OK (pkg=${pkg ?: "default"}): $url")
                            launched = true
                            break
                        }
                    }
                    launched
                }
            },
            clickNode = { node -> clickNodeOrBounds(node) },
            clickCoords = { x, y -> dispatchGestureTapSuspend(x, y) },
            scrollDown = {
                val (sw, sh) = getRealScreenSize()
                performSwipe(sw / 2, (sh * 0.72f).toInt(), sw / 2, (sh * 0.28f).toInt())
            },
            captureScreenshot = { captureScreenshotBase64() },
            askAiStep = { uiDump, shot -> BootstrapKeyVault.decideProvisionStep(localPrefs, uiDump, shot) },
            returnToKeysScreen = { capturedKey, readClipboard ->
                keyProvisionJob = null
                AgentState.setStatus(Status.IDLE, "Готов к работе")
                try {
                    val backIntent = android.content.Intent(
                        this@AgentAccessibilityService,
                        ApiKeysActivity::class.java
                    ).apply {
                        addFlags(
                            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                        )
                        putExtra(ApiKeysActivity.EXTRA_PROVIDER_ID, AiProvider.GEMINI.id)
                        if (!capturedKey.isNullOrBlank()) {
                            putExtra(ApiKeysActivity.EXTRA_CAPTURED_KEY, capturedKey)
                        }
                        if (readClipboard) {
                            putExtra(ApiKeysActivity.EXTRA_READ_CLIPBOARD, true)
                        }
                    }
                    startActivity(backIntent)
                } catch (_: Exception) {}
            }
        )
        keyProvisionJob = keyProvisionScope.launch {
            try {
                provisioner.run(existing)
            } finally {
                keyProvisionJob = null
            }
        }
    }

    fun stopKeyProvisioning() {
        val wasProv = AgentState.isKeyProvisioningActive || keyProvisionJob != null
        keyProvisionJob?.cancel()
        keyProvisionJob = null
        AgentState.isKeyProvisioningActive = false
        AgentState.awaitingClipboardKey = false
        if (wasProv && (AgentState.status.value == Status.PROVISIONING_KEY || AgentState.status.value == Status.PAUSED)) {
            AgentState.setStatus(Status.IDLE, "Автополучение остановлено")
        }
    }

    private fun isBrowserPackage(pkg: String): Boolean = UiTreeDumper.isBrowserPackage(pkg)

    private fun isMessengerPackage(pkg: String): Boolean = UiTreeDumper.isMessengerPackage(pkg)

    private fun isCurrentWindowMessenger(): Boolean =
        UiTreeDumper.isMessengerPackage(getActiveRootWindow()?.packageName?.toString() ?: "")

    private fun isCurrentChatGroup(root: AccessibilityNodeInfo? = getActiveRootWindow()): Boolean =
        UiTreeDumper.isCurrentChatGroup(root)

    private fun isPeerTypingOnScreen(): Boolean = uiDiffWatcher.isPeerTypingOnScreen()

    private fun refreshDiffBaselineNow() = uiDiffWatcher.refreshBaselineNow()

    private fun startUiDiffWatch(reset: Boolean) = uiDiffWatcher.start(serviceScope, reset)

    private fun stopUiDiffWatch(clearLog: Boolean = false) = uiDiffWatcher.stop(clearLog)

    private fun sampleUiDiffIfNeeded(force: Boolean = false) = uiDiffWatcher.sampleIfNeeded(force)

    private fun formatUiDiffTimeline(): String =
        uiDiffWatcher.formatTimeline(getActiveRootWindow()?.packageName?.toString().orEmpty())

    private suspend fun performSmartWait(maxSec: Int, wakeOnIncoming: Boolean) {
        waitUserSkipRequested = false
        if (!isDiffWatchActive) {
            startUiDiffWatch(reset = false)
        } else if (wakeOnIncoming) {
            sampleUiDiffIfNeeded(force = true)
        }
        val baselineIncomingMs = if (wakeOnIncoming && lastScreenDumpMs > 0L) lastScreenDumpMs else lastIncomingMessageMs
        var remainingMs = maxSec * 1000L
        var wokeByMessage = wakeOnIncoming && lastIncomingMessageMs > baselineIncomingMs
        if (wokeByMessage) {
            AgentState.addDetailedOnly("[WAIT] Входящее пришло во время обдумывания, просыпаюсь сразу")
            remainingMs = 0L
        } else if (wakeOnIncoming) {
            AgentState.addLog("Жду ответа в чате (до $maxSec сек., проснусь сразу при сообщении)...")
        } else {
            AgentState.addLog("Жду и наблюдаю за экраном ($maxSec сек.)...")
        }

        while (currentCoroutineContext().isActive && remainingMs > 0L) {
            var wasPaused = false
            while (currentCoroutineContext().isActive && AgentState.status.value == Status.PAUSED) {
                wasPaused = true
                delay(250L)
            }
            if (!currentCoroutineContext().isActive) return
            applyPendingMiniWindowIfReady(fromPauseResume = wasPaused)
            if (goalEditedWhilePaused) {
                AgentState.addDetailedOnly("[WAIT] Прерываю ожидание — условия задачи изменены на паузе")
                break
            }

            if (wakeOnIncoming && lastIncomingMessageMs > baselineIncomingMs) {
                wokeByMessage = true
                break
            }

            val sig = CompletableDeferred<Unit>()
            incomingMessageSignal = sig
            val slice = minOf(remainingMs, 400L)
            val stepStart = android.os.SystemClock.elapsedRealtime()
            withTimeoutOrNull(slice) {
                sig.await()
            }
            if (incomingMessageSignal === sig) {
                incomingMessageSignal = null
            }

            if (sig.isCompleted) {
                if (wakeOnIncoming && lastIncomingMessageMs > baselineIncomingMs) {
                    wokeByMessage = true
                    break
                } else if (waitUserSkipRequested || goalEditedWhilePaused) {
                    waitUserSkipRequested = false
                    AgentState.addDetailedOnly("[WAIT] Прервано пользователем")
                    break
                }
            }
            val elapsed = (android.os.SystemClock.elapsedRealtime() - stepStart).coerceAtLeast(1L)
            remainingMs -= elapsed
        }

        if (wokeByMessage) {
            val inGroup = isCurrentChatGroup()
            AgentState.addDetailedOnly("[WAIT] Новое входящее сообщение (group=$inGroup), жду дописывания...")
            var lastSeenMsgMs = lastIncomingMessageMs
            val settleLimitMs = if (inGroup) 3200L else 14000L
            val quietTargetMs = if (inGroup) 1100L else 1800L
            val settleDeadline = android.os.SystemClock.elapsedRealtime() + settleLimitMs
            var quietSinceMs = android.os.SystemClock.elapsedRealtime()
            while (currentCoroutineContext().isActive && android.os.SystemClock.elapsedRealtime() < settleDeadline) {
                if (AgentState.status.value == Status.PAUSED) {
                    delay(250L)
                    quietSinceMs = android.os.SystemClock.elapsedRealtime()
                    continue
                }
                delay(400L)
                val nowMs = android.os.SystemClock.elapsedRealtime()
                if (lastIncomingMessageMs > lastSeenMsgMs) {
                    lastSeenMsgMs = lastIncomingMessageMs
                    quietSinceMs = nowMs
                    AgentState.addDetailedOnly("[WAIT] Пришла ещё реплика, продлеваю паузу...")
                    continue
                }
                if (!inGroup && isPeerTypingOnScreen()) {
                    quietSinceMs = nowMs
                    continue
                }
                if (nowMs - quietSinceMs >= quietTargetMs) {
                    break
                }
            }
        }
        sampleUiDiffIfNeeded(force = true)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        prefs = PrefsManager(this)
        GeminiApiClient.attachBlockCache(this)
        ProviderStatsStore.attachContext(this)
        AgentState.windowMode = WindowMode.fromId(prefs.windowModeId)
        gemini = GeminiApiClient(prefs)
        effectsOverlay = AgentEffectsOverlay(this)
        startEffectsStatusWatcher()
    }

    private fun startEffectsStatusWatcher() {
        effectsWatcherJob?.cancel()
        effectsWatcherJob = serviceScope.launch {
            AgentState.status.collect { refreshEffectsOverlayState() }
        }
    }

    fun refreshEffectsOverlayState() {
        val st = AgentState.status.value
        val enabled = isGhostEasterEggRunning || (
            ::prefs.isInitialized && prefs.agentVisualEffectsEnabled &&
                (st == Status.RUNNING || st == Status.PROVISIONING_KEY)
            )
        effectsOverlay?.setActive(enabled)
    }

    private fun shouldShowCursorEffect(): Boolean =
        isGhostEasterEggRunning || (::prefs.isInitialized && prefs.agentVisualEffectsEnabled)

    private suspend fun flyCursorBeforeAction(x: Int, y: Int) {
        if (!shouldShowCursorEffect() || (x <= 0 && y <= 0)) return
        val flyMs = effectsOverlay?.moveCursorTo(x.toFloat(), y.toFloat()) ?: 0L
        if (flyMs > 0L) delay(flyMs)
    }

    override fun onKeyEvent(event: android.view.KeyEvent?): Boolean {
        if (isGhostEasterEggRunning && event != null && event.action == android.view.KeyEvent.ACTION_DOWN) {
            val c = event.keyCode
            if (c == android.view.KeyEvent.KEYCODE_VOLUME_DOWN ||
                c == android.view.KeyEvent.KEYCODE_VOLUME_UP ||
                c == android.view.KeyEvent.KEYCODE_BACK
            ) {
                stopGhostSearchEasterEgg()
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val type = event?.eventType ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        val evPkg = event.packageName?.toString() ?: ""
        if (!isAgentPerformingAction &&
            (now - agentActionFinishedAtMs) > 650L &&
            AgentState.status.value == Status.RUNNING &&
            evPkg != packageName &&
            !evPkg.contains("systemui") &&
            (type == AccessibilityEvent.TYPE_VIEW_CLICKED || type == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED)
        ) {
            val mini = lastMiniWindowBounds
            if (isWindowFloating(mini)) {
                val src = event.source
                val evRect = Rect()
                if (src != null) {
                    src.getBoundsInScreen(evRect)
                    if (evRect.width() > 0 && evRect.height() > 0 && Rect.intersects(mini, evRect)) {
                        userMiniWindowPauseUntilMs = now + 1500L
                        if (now - lastPauseLogMs > 1200L) {
                            lastPauseLogMs = now
                            AgentState.addDetailedOnly("[PAUSE] 1.5с касание мини-окна (type=$type, pkg=$evPkg)")
                        }
                    }
                }
            }
        }
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            uiUpdateSignal?.complete(Unit)
            if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                uiDiffWatcher.onWindowContentChanged(serviceScope, now)
            }
        }
    }

    private suspend fun waitForUiUpdate(maxWaitMs: Long, minSettleMs: Long = 360L) {
        actionAlreadyWaitedUi = true
        val deferred = CompletableDeferred<Unit>()
        uiUpdateSignal = deferred
        try {
            withTimeoutOrNull(maxWaitMs) { deferred.await() }
        } finally {
            if (uiUpdateSignal === deferred) uiUpdateSignal = null
        }
        delay(minSettleMs)
    }

    private fun hasActiveAgentTask(): Boolean {
        val st = AgentState.status.value
        return st == Status.RUNNING ||
            st == Status.PAUSED ||
            st == Status.AWAITING_APPROVAL ||
            st == Status.WAITING_FOR_REPLY ||
            loopJob?.isActive == true
    }

    override fun onInterrupt() {
        if (hasActiveAgentTask()) {
            AgentState.addDetailedOnly("[A11Y] Системный onInterrupt() проигнорирован (служба активна)")
        }
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        stopGhostSearchEasterEgg()
        effectsOverlay?.destroy()
        if (hasActiveAgentTask() || keyProvisionJob != null) {
            stopAgent("Служба Accessibility отключена системой")
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (hasActiveAgentTask() || keyProvisionJob != null) {
            stopAgent("Служба Accessibility остановлена системой")
        }
        stopGhostSearchEasterEgg()
        effectsWatcherJob?.cancel()
        effectsOverlay?.destroy()
        effectsOverlay = null
        stopUiDiffWatch(clearLog = true)
        instance = null
        nodeMap.clear()
        keyProvisionScope.cancel()
        serviceScope.cancel()
        agentDispatcher.close()
        super.onDestroy()
    }

    private fun extractAttachedPayload(raw: String): Pair<String, String> =
        UiTreeDumper.extractAttachedPayload(raw)

    fun startGoal(goal: String, incomingReply: String? = null, attachments: List<ChatAttachment> = emptyList()) {
        stopUiDiffWatch(clearLog = (incomingReply == null))
        if (::gemini.isInitialized) gemini.cancelActiveRequest()
        activeApiJob?.cancel()
        loopJob?.cancel()
        session.beginNewTask(incomingReply)
        if (incomingReply == null) {
            AgentState.reset()
            pendingMiniWindowApply = false
            val (cleanGoal, payload) = extractAttachedPayload(goal)
            AgentState.attachedPayload = payload
            AgentState.currentGoal = cleanGoal
            if (attachments.isNotEmpty()) {
                val (attCtx, attMedia) = AttachmentManager.buildAgentPayload(attachments)
                AgentState.attachedFiles = attachments
                AgentState.attachedFilesContext = attCtx
                AgentState.attachedInlineMedia = attMedia
                AgentState.addDetailedOnly("[ATTACH] вложения (${attachments.size}): ${attachments.joinToString(", ") { "${it.name} (${AttachmentManager.formatSize(it.sizeBytes)})" }}")
            }
            val chatCtx = AssistContextHolder.consumeOverlayChatContext()
            if (chatCtx.isNotBlank()) {
                AgentState.attachedFilesContext = listOf(AgentState.attachedFilesContext, chatCtx)
                    .filter { it.isNotBlank() }.joinToString("\n\n")
                AgentState.addDetailedOnly("[ASSIST-CHAT-CTX] ${chatCtx.length}ch")
            }
            val assistCtx = AssistContextHolder.getFresh(maxAgeMs = 45_000L)
            if (assistCtx != null && assistCtx.packageName != packageName) {
                val block = assistCtx.formatForPrompt()
                if (block.isNotBlank()) {
                    AgentState.attachedFilesContext = listOf(AgentState.attachedFilesContext, block)
                        .filter { it.isNotBlank() }
                        .joinToString("\n\n")
                    AgentState.addDetailedOnly("[ASSIST-CTX] pkg=${assistCtx.packageName} | url=${assistCtx.webUrl.take(60)} | text=${assistCtx.screenText.length}ch")
                }
            }
            val attNote = if (attachments.isNotEmpty()) " [вложений: ${attachments.size}]" else ""
            if (payload.isNotBlank()) {
                AgentState.addLog("Принял задачу: $cleanGoal (прикреплён текст: ${payload.length} симв.)$attNote")
            } else {
                AgentState.addLog("Принял задачу: $cleanGoal$attNote")
            }
            logSessionDiagnostics()

            // Zero-latency локальный перехватчик без обращения к Gemini API
            val hasAtts = AgentState.attachedFiles.isNotEmpty() ||
                AgentState.attachedPayload.isNotBlank() ||
                AgentState.attachedInlineMedia.isNotEmpty()
            val fastCmd = if (hasAtts) null else LocalFastPath.parse(cleanGoal, prefs)
            if (fastCmd != null) {
                when (fastCmd) {
                    is FastCommand.SetAlarm -> {
                        val ok = executeSetAlarm(fastCmd.hour, fastCmd.minute, fastCmd.label)
                        val fmt = String.format("%02d:%02d", fastCmd.hour, fastCmd.minute)
                        val msg = if (ok) "Мгновенно поставил и включил будильник на $fmt" else "Не удалось поставить будильник"
                        AgentState.addLog(msg)
                        AgentState.finishTask("$msg (локально, 0 мс)", aborted = !ok)
                        return
                    }
                    is FastCommand.SetTimer -> {
                        val ok = executeSetTimer(fastCmd.seconds, fastCmd.label)
                        val msg = if (ok) "Мгновенно запустил таймер на ${fastCmd.seconds} сек." else "Не удалось запустить таймер"
                        AgentState.addLog(msg)
                        AgentState.finishTask("$msg (локально, 0 мс)", aborted = !ok)
                        return
                    }
                    is FastCommand.OpenApp -> {
                        val ok = launchAppSmart(fastCmd.appQuery)
                        val msg = if (ok) "Мгновенно открыл: ${fastCmd.appQuery}" else "Не удалось найти приложение: ${fastCmd.appQuery}"
                        AgentState.addLog(msg)
                        AgentState.finishTask("$msg (локально, 0 мс)", aborted = !ok)
                        return
                    }
                    is FastCommand.WebSearch -> {
                        val ok = executeWebSearch(fastCmd.queryOrUrl)
                        val msg = if (ok) "Мгновенно открыл поиск/сайт: ${fastCmd.queryOrUrl}" else "Не удалось открыть браузер"
                        AgentState.addLog(msg)
                        AgentState.finishTask("$msg (локально, 0 мс)", aborted = !ok)
                        return
                    }
                    is FastCommand.Dial -> {
                        val ok = executeDial(fastCmd.phone)
                        val msg = if (ok) "Мгновенно открыл набор: ${fastCmd.phone}" else "Не удалось открыть звонилку"
                        AgentState.addLog(msg)
                        AgentState.finishTask("$msg (локально, 0 мс)", aborted = !ok)
                        return
                    }
                    is FastCommand.OpenNotifications -> {
                        val ok = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                        val msg = if (ok) "Мгновенно открыл шторку уведомлений" else "Не удалось открыть шторку"
                        AgentState.addLog(msg)
                        AgentState.finishTask("$msg (локально, 0 мс)", aborted = !ok)
                        return
                    }
                }
            }
        } else {
            AgentState.addLog("Получен ответ собеседника: $incomingReply")
        }
        AgentState.setStatus(Status.RUNNING, "Анализирую экран...")

        loopJob = serviceScope.launch {
            if (incomingReply != null) delay(900)
            runLoop(incomingReply)
        }
    }

    private fun resumeAgentFromPause() {
        serviceScope.launch {
            if (AgentState.status.value != Status.PAUSED || AgentState.isKeyProvisioningActive) return@launch
            refreshDiffBaselineNow()
            if (AgentState.status.value != Status.PAUSED) return@launch
            session.markResumed()
            AgentState.addLog("Продолжаю выполнение с шага ${AgentState.stepCount}")
            AgentState.setStatus(Status.RUNNING, "Продолжаю работу...")
        }
    }

    private fun cancelActiveApiForPause() {
        activeApiPauseCancelFlag?.set(true)
        if (activeApiJob != null) {
            apiCanceledByPause = true
            if (::gemini.isInitialized) gemini.cancelActiveRequest()
            activeApiJob?.cancel()
        }
    }

    fun togglePause() {
        when (AgentState.status.value) {
            Status.RUNNING -> {
                session.markPaused()
                AgentState.setStatus(Status.PAUSED, "На паузе (шаг ${AgentState.stepCount})")
                cancelActiveApiForPause()
                AgentState.addLog("Пауза: выполнение приостановлено пользователем")
            }
            Status.PROVISIONING_KEY -> {
                AgentState.addDetailedOnly("[KEYBOT] Пауза пользователем")
                AgentState.setStatus(Status.PAUSED, "Автополучение на паузе")
            }
            Status.PAUSED -> {
                if (AgentState.isKeyProvisioningActive) {
                    AgentState.addDetailedOnly("[KEYBOT] Продолжаю автополучение")
                    AgentState.setStatus(Status.PROVISIONING_KEY, "Продолжаю автополучение ключа...")
                } else { resumeAgentFromPause() }
            }
            else -> {}
        }
    }

    fun pauseAgent() {
        when (AgentState.status.value) {
            Status.RUNNING -> {
                session.markPaused()
                AgentState.setStatus(Status.PAUSED, "На паузе (шаг ${AgentState.stepCount})")
                cancelActiveApiForPause()
                AgentState.addLog("Пауза: выполнение приостановлено пользователем")
            }
            Status.PROVISIONING_KEY -> {
                AgentState.addDetailedOnly("[KEYBOT] Пауза пользователем")
                AgentState.setStatus(Status.PAUSED, "Автополучение на паузе")
            }
            else -> {}
        }
    }

    fun updateGoalDuringPause(newRawGoal: String, resumeImmediately: Boolean = false) {
        val raw = newRawGoal.trim()
        if (raw.isEmpty()) return
        val (cleanGoal, newPayload) = extractAttachedPayload(raw)
        if (newPayload.isNotBlank()) {
            AgentState.attachedPayload = newPayload
        }
        AgentState.currentGoal = cleanGoal
        session.onGoalEditedWhilePaused()
        cancelActiveApiForPause()
        stopUiDiffWatch(clearLog = true)
        uiDiffWatcher.wakeWaitingSignal()
        AgentState.addLog("Условия задачи изменены пользователем: «$cleanGoal». Учти новые условия и продолжай с текущего экрана.")
        if (resumeImmediately) {
            resumeOrStepForward()
        } else if (AgentState.status.value == Status.PAUSED) {
            AgentState.setStatus(Status.PAUSED, "Задача обновлена (на паузе)")
        }
    }

    fun resumeOrStepForward() {
        when (AgentState.status.value) {
            Status.AWAITING_APPROVAL -> approvePendingAction()
            Status.PAUSED -> {
                if (AgentState.isKeyProvisioningActive) {
                    AgentState.addDetailedOnly("[KEYBOT] Продолжаю автополучение")
                    AgentState.setStatus(Status.PROVISIONING_KEY, "Продолжаю автополучение ключа...")
                } else { resumeAgentFromPause() }
            }
            Status.RUNNING -> {
                userMiniWindowPauseUntilMs = 0L
                waitUserSkipRequested = true
                uiUpdateSignal?.complete(Unit)
                incomingMessageSignal?.complete(Unit)
                AgentState.addDetailedOnly("Принудительный переход к следующему шагу")
            }
            else -> {}
        }
    }

    fun undoLastAction() {
        if (AgentState.isKeyProvisioningActive) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            AgentState.addDetailedOnly("[KEYBOT] Нажата кнопка Назад на пульте")
            return
        }
        val last = AgentState.lastExecutedAction
        if (last == null) {
            AgentState.addLog("Нет действия для отката")
            return
        }
        if (AgentState.status.value == Status.RUNNING) {
            AgentState.setStatus(Status.PAUSED, "Откат последнего действия...")
            cancelActiveApiForPause()
        }
        serviceScope.launch {
            var undoDesc = "Откатил действие: ${last.action}"
            when (last.action) {
                "type" -> {
                    val root = getActiveRootWindow()
                    val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    if (focused != null && focused.isEditable) {
                        val curText = focused.text?.toString().orEmpty()
                        val pref = (lastTypedText.ifEmpty { last.text }).trim().take(24)
                        if (pref.isEmpty() || curText.contains(pref, ignoreCase = true)) {
                            val args = Bundle().apply {
                                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                            }
                            if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                                lastTypedText = ""
                                undoDesc = "Очистил введённый текст «${last.text.take(25)}»"
                            } else undoDesc = "Не удалось очистить поле ввода"
                        } else undoDesc = "Пропустил очистку: в фокусе другое поле или текст изменён"
                    }
                }
                "click", "open_app", "web_search" -> {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    undoDesc = "Выполнил возврат Назад после ${last.action}"
                }
                "swipe" -> {
                    executeAction(last.copy(x = last.x2, y = last.y2, x2 = last.x, y2 = last.y), bypassedApproval = true)
                    undoDesc = "Выполнил обратный свайп"
                }
            }
            AgentState.lastExecutedAction = null
            AgentState.addLog("СИСТЕМА (ОТКАТ): $undoDesc. Учти отмену и выбери другой шаг.")
        }
    }

    fun approvePendingAction() {
        val action = AgentState.pendingAction.value ?: return
        loopJob?.cancel()
        AgentState.setPendingAction(null)
        AgentState.setStatus(Status.RUNNING, "Подтверждено, отправляю...")
        loopJob = serviceScope.launch {
            executeAction(action, bypassedApproval = true)
            delay(700)
            runLoop(null)
        }
    }

    fun stopAgent(reason: String) {
        if (keyProvisionJob != null) {
            stopKeyProvisioning()
            if (!hasActiveAgentTask()) return
        }
        val wasActive = hasActiveAgentTask()
        stopUiDiffWatch(clearLog = false)
        if (::gemini.isInitialized) gemini.cancelActiveRequest()
        activeApiJob?.cancel()
        loopJob?.cancel()
        session.markStopped()
        nodeMap.clear()
        if (!wasActive) {
            return
        }
        val mb = lastMiniWindowBounds
        AgentState.addDetailedOnly("[STOP] reason=$reason | steps=${AgentState.stepCount} | targetPkg=$agentTargetPackage | miniRect=${mb.left},${mb.top}-${mb.right},${mb.bottom}")
        val report = buildString {
            appendLine("Выполнение остановлено: $reason")
            appendLine("\nВыполненные шаги:")
            AgentState.getActionLogSnapshot().forEachIndexed { idx, s -> appendLine("${idx + 1}. $s") }
        }
        AgentState.finishTask(report, aborted = true)
    }
    private fun extractNodeSnippet(uiJson: String, nodeId: String): String =
        UiTreeDumper.extractNodeSnippet(uiJson, nodeId)

    private fun parseBrowserTabCount(uiJson: String): Int =
        UiTreeDumper.parseBrowserTabCount(uiJson)

    private fun scanRecentDownloads(sinceMs: Long): Map<String, String> {
        val found = LinkedHashMap<String, String>()
        fun fmtSize(bytes: Long): String = if (bytes >= 1024L * 1024L) {
            String.format(java.util.Locale.US, "%.1fМБ", bytes / 1048576f)
        } else {
            "${(bytes / 1024L).coerceAtLeast(1L)}КБ"
        }
        fun isTemp(n: String) = n.endsWith(".crdownload", true) || n.endsWith(".tmp", true) || n.startsWith(".pending-", true)
        fun queryUri(uri: android.net.Uri) {
            try {
                val cols = arrayOf(
                    android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                    android.provider.MediaStore.MediaColumns.SIZE,
                    android.provider.MediaStore.MediaColumns.DATE_MODIFIED,
                    android.provider.MediaStore.MediaColumns.DATE_ADDED
                )
                val sec = (sinceMs / 1000L).toString()
                contentResolver.query(
                    uri, cols,
                    "${android.provider.MediaStore.MediaColumns.DATE_MODIFIED} >= ? OR ${android.provider.MediaStore.MediaColumns.DATE_ADDED} >= ?",
                    arrayOf(sec, sec),
                    "${android.provider.MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )?.use { c ->
                    val iN = c.getColumnIndex(android.provider.MediaStore.MediaColumns.DISPLAY_NAME)
                    val iS = c.getColumnIndex(android.provider.MediaStore.MediaColumns.SIZE)
                    var cnt = 0
                    var scanned = 0
                    while (cnt < 15 && scanned < 60 && c.moveToNext()) {
                        scanned++
                        val name = if (iN >= 0) c.getString(iN)?.trim().orEmpty() else ""
                        val sz = if (iS >= 0) c.getLong(iS) else 0L
                        if (name.isNotEmpty() && sz > 0L && !isTemp(name) && !found.containsKey(name)) {
                            found[name] = "$name (${fmtSize(sz)})"
                            cnt++
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            queryUri(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI)
        }
        queryUri(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
        try {
            val dir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
            dir?.listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() >= sinceMs && f.length() > 0L && !isTemp(f.name) && !found.containsKey(f.name)) {
                    found[f.name] = "${f.name} (${fmtSize(f.length())})"
                }
            }
        } catch (_: Exception) {}
        return found
    }

    private suspend fun runLoop(initialReply: String?) {
        var replyContext = initialReply
        session.resetLoopCounters()
        var (realW, realH) = getRealScreenSize()
        val taskStartMs = System.currentTimeMillis()
        val seenDownloadFiles = HashSet<String>()
        var prevBrowserTabCount = -1
        var lastStepClickedDownload = false
        var lastStepActionName = ""
        var totalApiCalls = 0
        val maxTotalApiCalls = MAX_STEPS + 100
        while (currentCoroutineContext().isActive && AgentState.stepCount < MAX_STEPS) {
            var wasPaused = false
            while (currentCoroutineContext().isActive && AgentState.status.value == Status.PAUSED) {
                wasPaused = true
                delay(250L)
            }
            if (!currentCoroutineContext().isActive) return
            applyPendingMiniWindowIfReady(fromPauseResume = wasPaused)
            if (goalEditedWhilePaused) {
                goalEditedWhilePaused = false
                AgentState.addDetailedOnly("[GOAL] Продолжаю с обновлёнными условиями задачи")
            }
            AgentState.stepCount++
            getRealScreenSize().let { realW = it.first; realH = it.second }
            var settledRoot = getActiveRootWindow()
            val settledRect = Rect().also { settledRoot?.getBoundsInScreen(it) }
            if (!isWindowFloating(lastMiniWindowBounds)) {
                var animWait = 0
                while (animWait < 3 && currentCoroutineContext().isActive &&
                    settledRect.width() > 0 && settledRect.height() > 0 &&
                    (settledRect.left < -24 || settledRect.right > realW + 24 || settledRect.top < -24)
                ) {
                    if (animWait == 0) {
                        AgentState.addDetailedOnly("[ANIM] Окно в анимации (${settledRect.left},${settledRect.top}-${settledRect.right},${settledRect.bottom}) — жду стабилизации")
                    }
                    delay(180L)
                    animWait++
                    settledRoot = getActiveRootWindow()
                    settledRect.setEmpty()
                    settledRoot?.getBoundsInScreen(settledRect)
                }
            }
            val activeRoot = settledRoot
            val activePkg = activeRoot?.packageName?.toString() ?: "null"
            val activeRect = settledRect
            var (uiJson, nodeCount) = dumpScreenUi()
            lastScreenDumpMs = android.os.SystemClock.elapsedRealtime()
            var screenshotB64: String? = null
            var shotMs = 0L

            val isBrowser = isBrowserPackage(activePkg)
            if (isBrowser && informativeTextCount < 4) {
                delay(950L)
                val redump = dumpScreenUi()
                uiJson = redump.first
                nodeCount = redump.second
                lastScreenDumpMs = android.os.SystemClock.elapsedRealtime()
            }
            if (isBrowser && lastStepClickedDownload && uiJson.isNotEmpty() && uiJson == prevStepUiJson) {
                delay(1600L)
                val redumpDl = dumpScreenUi()
                uiJson = redumpDl.first
                nodeCount = redumpDl.second
                lastScreenDumpMs = android.os.SystemClock.elapsedRealtime()
            }

            // Подключаем Vision, если дерево UI пустое, есть слепые строки списка или браузер не отдал текст страницы
            val prevUiSnap = prevStepUiJson
            var uiUnchanged = uiJson.isNotEmpty() && uiJson == prevUiSnap
            if (activePkg.contains("chess") && !uiUnchanged && !lastStepWasPassiveWait && lastExecutedSummary.startsWith("click")) {
                delay(3000L)
                val redumpChess = dumpScreenUi()
                uiJson = redumpChess.first
                nodeCount = redumpChess.second
                lastScreenDumpMs = android.os.SystemClock.elapsedRealtime()
                uiUnchanged = uiJson.isNotEmpty() && uiJson == prevUiSnap
            }
            prevStepUiJson = uiJson
            if (activePkg == "com.android.systemui") openedNotificationsInGoal = true
            val isCanvasGame = activePkg.lowercase().let { it.contains("chess") || it.contains("lichess") }
            val needVision = forceNextVision || isCanvasGame || (uiUnchanged && !lastStepWasPassiveWait) || nodeCount < 2 || hasBlindListRows || (isBrowser && informativeTextCount < 4)
            forceNextVision = false
            lastCapturedVisualSamples = null
            if (AgentState.status.value == Status.PAUSED) {
                AgentState.stepCount = (AgentState.stepCount - 1).coerceAtLeast(0)
                forceNextVision = true
                continue
            }
            if (needVision && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                AgentState.setProgressMessage("Шаг ${AgentState.stepCount}: Vision-анализ...")
                val t0 = android.os.SystemClock.elapsedRealtime()
                val cropCandidate = if (
                    activePkg != "com.android.systemui" &&
                    isWindowFloating(activeRect) &&
                    activeRect.width() >= 180 &&
                    activeRect.height() >= 180
                ) Rect(activeRect) else null
                screenshotB64 = captureScreenshotBase64(cropCandidate)
                shotMs = android.os.SystemClock.elapsedRealtime() - t0
            }
            session.onPackageChanged(activePkg)
            val diffRep = if (screenshotB64 != null) {
                analyzeVisualDiff(prevVisualSamples, lastCapturedVisualSamples, lastActionTargetX, lastActionTargetY)
            } else {
                VisualDiffReport(-1, -1, -1, 0)
            }
            val diffPts = diffRep.globalChanged
            if (lastCapturedVisualSamples != null) {
                prevVisualSamples = lastCapturedVisualSamples
            }
            val adaptiveGlobalThr = kotlin.math.ceil(visualNoiseFloor * 1.65f + 4f).toInt().coerceIn(4, 36)
            val avgTileNoise = visualNoiseFloor / 54f
            val adaptiveTileThr = kotlin.math.ceil(avgTileNoise * 2.5f + 3f).toInt().coerceIn(3, 8)
            val adaptiveRoiThr = kotlin.math.ceil(avgTileNoise * 2.0f + 2f).toInt().coerceIn(2, 6)
            val hasLocalReaction = (diffRep.maxTileChanged >= adaptiveTileThr) ||
                (diffRep.roiChanged >= adaptiveRoiThr && diffRep.maxTileChanged >= 2)
            val visualChanged = diffPts < 0 || diffPts >= adaptiveGlobalThr || hasLocalReaction

            if (wasPaused) {
                lastStepWasBlocked = false
            } else if (lastStepWasBlocked) {
                if (diffPts >= 0) {
                    visualNoiseFloor = if (visualNoiseFloor <= 0.1f) diffPts.toFloat().coerceIn(0f, 30f)
                    else (visualNoiseFloor * 0.55f + diffPts * 0.45f).coerceIn(0f, 30f)
                }
                lastStepWasBlocked = false
            } else if (AgentState.stepCount > 1 && !lastStepWasPassiveWait) {
                val screenChanged = if (isCanvasGame && screenshotB64 != null && diffPts >= 0) {
                    visualChanged
                } else {
                    !uiUnchanged || (screenshotB64 != null && visualChanged)
                }
                if (!screenChanged) {
                    if (diffPts >= 0) {
                        visualNoiseFloor = (visualNoiseFloor * 0.75f + diffPts * 0.25f).coerceIn(0f, 30f)
                    }
                    if (lastActionTargetX >= 0 && lastActionTargetY >= 0) {
                        if (recentFailedCoords.size >= 6) recentFailedCoords.iterator().let { it.next(); it.remove() }
                        recentFailedCoords.add("($lastActionTargetX,$lastActionTargetY)")
                    }
                    consecutiveNoEffectSteps++
                    val avoidHint = if (recentFailedCoords.isNotEmpty()) {
                        " Не повторяй безрезультатные координаты: ${recentFailedCoords.joinToString(", ")}."
                    } else ""
                    lastStepFeedback = if (isCanvasGame && !uiUnchanged) {
                        "Прошлый шаг [$lastExecutedSummary] НЕ изменил доску/экран (visDiff=$diffPts/thr=$adaptiveGlobalThr, tile=${diffRep.maxTileChanged}, roi=${diffRep.roiChanged}).$avoidHint"
                    } else {
                        "Прошлый шаг [$lastExecutedSummary] НЕ изменил экран (uiUnchanged=true, visDiff=$diffPts/thr=$adaptiveGlobalThr, tile=${diffRep.maxTileChanged}, roi=${diffRep.roiChanged}).$avoidHint"
                    }
                } else {
                    if (diffPts >= adaptiveGlobalThr) {
                        visualNoiseFloor = (visualNoiseFloor * 0.85f).coerceAtLeast(0f)
                    }
                    if (!uiUnchanged || diffPts >= adaptiveGlobalThr * 2) {
                        recentFailedCoords.clear()
                    }
                    consecutiveNoEffectSteps = 0
                    lastStepFeedback = ""
                }
            } else if (!uiUnchanged || (screenshotB64 != null && visualChanged)) {
                consecutiveGameWaits = 0
            }
            if (isCanvasGame && uiUnchanged && !lastStepWasPassiveWait && !wasPaused) {
                sameUiStreak++
                if (sameUiStreak >= 4 && consecutiveNoEffectSteps == 0) {
                    consecutiveNoEffectSteps = 2
                    val avoidHint = if (recentFailedCoords.isNotEmpty()) " Избегай уже проверенных точек: ${recentFailedCoords.joinToString(", ")}." else ""
                    lastStepFeedback = "Уже $sameUiStreak шагов подряд в игре не зафиксирован ни один ход (только выделение или сброс фигуры). Проверь, не под шахом ли король и не заблокирована ли фигура — выбери ДРУГУЮ свою фигуру ОДНИМ кликом.$avoidHint"
                }
            } else if (!uiUnchanged && (!isCanvasGame || visualChanged)) {
                sameUiStreak = 0
                recentFailedCoords.clear()
            }
            val goalWantsDl = AgentState.currentGoal.contains("скач", true) || AgentState.currentGoal.contains("download", true)
            val newDlLabels = mutableListOf<String>()
            if (goalWantsDl || lastStepClickedDownload) {
                val curDls = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { scanRecentDownloads(taskStartMs - 1000L) }
                for ((fname, label) in curDls) {
                    if (seenDownloadFiles.add(fname)) newDlLabels.add(label)
                }
                if (newDlLabels.isNotEmpty()) {
                    AgentState.addDetailedOnly("[DL] Новые файлы в Download: ${newDlLabels.joinToString(", ")}")
                    lastStepFeedback = listOf(lastStepFeedback, "СИСТЕМА [DOWNLOAD]: в папке Download появились новые файлы: ${newDlLabels.joinToString(", ")}.").filter { it.isNotBlank() }.joinToString(" ")
                }
            }
            if (isBrowser) {
                val curTabs = parseBrowserTabCount(uiJson)
                if (lastStepActionName == "click" && prevBrowserTabCount > 0 && curTabs > prevBrowserTabCount) {
                    AgentState.addDetailedOnly("[BROWSER] Новая вкладка после клика ($prevBrowserTabCount -> $curTabs)")
                    lastStepFeedback = listOf(lastStepFeedback, "ВНИМАНИЕ [БРАУЗЕР]: после клика открылась новая вкладка ($prevBrowserTabCount -> $curTabs)! На сайтах загрузки это часто попандер/реклама или дубль — если загрузка не пошла, сразу нажми back.").filter { it.isNotBlank() }.joinToString(" ")
                }
                if (goalWantsDl && !lastStepClickedDownload && lastStepActionName != "wait" && newDlLabels.isEmpty() &&
                    (uiJson.contains("Скачивание ", true) || uiJson.contains("Ожидание скачивания", true))
                ) {
                    lastStepFeedback = listOf(lastStepFeedback, "ВНИМАНИЕ [БРАУЗЕР]: плашка «Скачивание…» внизу могла остаться от ПРОШЛОГО файла — не отмечай текущий трек как [OK], пока реально не нажмёшь кнопку скачивания на этой странице.").filter { it.isNotBlank() }.joinToString(" ")
                }
                if (curTabs > 0) prevBrowserTabCount = curTabs
            }
            lastStepWasPassiveWait = false

            if (AgentState.status.value == Status.PAUSED) {
                AgentState.stepCount = (AgentState.stepCount - 1).coerceAtLeast(0)
                forceNextVision = true
                continue
            }

            if (totalApiCalls >= maxTotalApiCalls) {
                stopAgent("Достигнут общий лимит запросов к ИИ ($totalApiCalls)")
                return
            }
            totalApiCalls++
            val historyText = AgentState.getActionLogTail(12).joinToString("\n")
            AgentState.setProgressMessage("Шаг ${AgentState.stepCount}: думаю...")

            AgentState.addDetailedOnly(
                "[STEP #${AgentState.stepCount}] pkg=$activePkg | rect=${activeRect.left},${activeRect.top}-${activeRect.right},${activeRect.bottom} | nodes=$nodeCount | blind=$hasBlindListRows | json=${uiJson.length}ch | vision=${screenshotB64 != null}(${screenshotB64?.length ?: 0}ch, ${shotMs}ms) | visDiff=$diffPts(thr=$adaptiveGlobalThr,tile=${diffRep.maxTileChanged},roi=${diffRep.roiChanged},noise=${visualNoiseFloor.toInt()}) | noEff=$consecutiveNoEffectSteps"
            )
            if (lastStepFeedback.length > 700) lastStepFeedback = lastStepFeedback.takeLast(700)
            val uiPreview = uiPreviewRegex
                .findAll(uiJson)
                .map { it.groupValues[1].trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(10)
                .joinToString(" | ")
            if (uiPreview.isNotEmpty()) {
                AgentState.addDetailedOnly("[UI] ${uiPreview.take(240)}")
            }
            if (nodeCount == 0) {
                AgentState.addDetailedOnly("[WINS] ${describeOpenWindows()}")
            }
            if (++totalApiRequestsInTask > 800) {
                stopAgent("Достигнут лимит API-запросов (800) для безопасности.")
                return
            }
            val reqPauseCanceled = java.util.concurrent.atomic.AtomicBoolean(false)
            apiCanceledByPause = false
            val result = try {
                kotlinx.coroutines.coroutineScope {
                    val reqDeferred = async {
                        gemini.decideNextStep(
                            goal = AgentState.currentGoal,
                            uiDumpJson = uiJson,
                            historySummary = historyText,
                            incomingReply = replyContext,
                            screenshotBase64 = screenshotB64,
                            screenWidth = realW,
                            screenHeight = realH,
                            uiDiffTimeline = formatUiDiffTimeline(),
                            isMessenger = isCurrentWindowMessenger(),
                            isGroupChat = isCurrentChatGroup(activeRoot),
                            hasBlindListRows = hasBlindListRows,
                            noEffectCount = consecutiveNoEffectSteps,
                            lastStepFeedback = lastStepFeedback
                        )
                    }
                    activeApiJob = reqDeferred
                    activeApiPauseCancelFlag = reqPauseCanceled
                    try {
                        reqDeferred.await()
                    } finally {
                        if (activeApiJob === reqDeferred) activeApiJob = null
                        if (activeApiPauseCancelFlag === reqPauseCanceled) activeApiPauseCancelFlag = null
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                if (!currentCoroutineContext().isActive) throw ce
                if (reqPauseCanceled.get() || goalEditedWhilePaused || apiCanceledByPause || AgentState.status.value == Status.PAUSED) {
                    val cancelMsg = if (goalEditedWhilePaused) {
                        "[GOAL] Прервал устаревший API-запрос — пересчитываю с обновлённой задачей"
                    } else {
                        "[PAUSE] Прервал активный API-запрос на паузе — пересчитаю после продолжения"
                    }
                    apiCanceledByPause = false
                    AgentState.addDetailedOnly(cancelMsg)
                    AgentState.stepCount = (AgentState.stepCount - 1).coerceAtLeast(0)
                    forceNextVision = true
                    continue
                }
                throw ce
            } catch (e: Exception) {
                Result.failure(e)
            }
            if (reqPauseCanceled.get() || AgentState.status.value == Status.PAUSED) {
                apiCanceledByPause = false
                AgentState.addDetailedOnly("[PAUSE] Ответ API пришёл уже на паузе — отбрасываю и пересчитаю после продолжения")
                AgentState.stepCount = (AgentState.stepCount - 1).coerceAtLeast(0)
                forceNextVision = true
                continue
            }
            replyContext = null

            val actionsBatch = result.getOrElse { err ->
                stopAgent("Ошибка API: ${err.message}")
                return
            }

            val isSingleWait = actionsBatch.size == 1 && actionsBatch[0].action == "wait"
            if (isSingleWait && !isCurrentWindowMessenger()) {
                consecutiveGameWaits++
                if (consecutiveGameWaits >= 3) {
                    forceNextVision = true
                    consecutiveNoEffectSteps = maxOf(consecutiveNoEffectSteps, 1)
                    lastStepFeedback = "Ожидание (wait) повторялось подряд, экран не меняется — не жди, сделай ход или действие!"
                    AgentState.addLog("СИСТЕМА: Экран не меняется — прерываю серию wait, выбери действие.")
                    consecutiveGameWaits = 0
                    lastStepWasBlocked = true
                    continue
                }
            } else if (!isSingleWait) {
                consecutiveGameWaits = 0
            }

            if (actionsBatch.isEmpty()) {
                consecutiveNoEffectSteps++
                forceNextVision = true
                AgentState.addDetailedOnly("[API] Пустой список действий — перечитываю экран")
                delay(500L)
                continue
            }
            val isPassiveBatch = actionsBatch.all { it.action == "wait" || it.action == "done" || it.action == "wait_reply" }
            val batchSig = actionsBatch.joinToString("|") { act ->
                when (act.action) {
                    "click" -> "click:${act.x / 28}:${act.y / 28}"
                    "swipe" -> "swipe:${act.x / 28}:${act.y / 28}->${act.x2 / 28}:${act.y2 / 28}"
                    else -> "${act.action}:${act.nodeId}:${act.packageName}:${act.hour}:${act.minute}:${act.seconds}:${act.text.take(32)}:${act.text.length}"
                }
            }
            if (!isPassiveBatch) {
                if (batchSig == lastBatchSig) {
                    batchRepeatCount++
                } else {
                    lastBatchSig = batchSig
                    batchRepeatCount = 0
                }
                if (batchRepeatCount >= 2 || (batchRepeatCount >= 1 && consecutiveNoEffectSteps >= 1)) {
                    forceNextVision = true
                    consecutiveNoEffectSteps = maxOf(consecutiveNoEffectSteps, 2)
                    val blockedHuman = actionsBatch.joinToString(" -> ") { a ->
                        when (a.action) {
                            "click" -> {
                                if (recentFailedCoords.size >= 6) recentFailedCoords.iterator().let { it.next(); it.remove() }
                                recentFailedCoords.add("(${a.x},${a.y})")
                                "click(${a.x},${a.y})"
                            }
                            "swipe" -> "swipe(${a.x},${a.y}->${a.x2},${a.y2})"
                            else -> "${a.action}(${a.nodeId.ifEmpty { a.text.take(16) }})"
                        }
                    }
                    val badPts = if (recentFailedCoords.isNotEmpty()) " Не кликай снова по: ${recentFailedCoords.joinToString(", ")}." else ""
                    if (actionsBatch.size == 1) {
                        lastStepFeedback = "Заблокирован повтор одиночного действия [$blockedHuman] без эффекта.$badPts Выбери ДРУГОЙ элемент или координаты на экране."
                        AgentState.addLog("СИСТЕМА: Действие $blockedHuman повторялось без эффекта и заблокировано — выбери другие координаты.")
                    } else {
                        lastStepFeedback = "Заблокирован повтор пакета [$blockedHuman] без эффекта.$badPts Смени цель или сделай ОДИН пробный клик по другому элементу."
                        AgentState.addLog("СИСТЕМА: Пакет $blockedHuman повторялся без эффекта и заблокирован — смени стратегию.")
                    }
                    batchRepeatCount = 1
                    lastStepWasBlocked = true
                    continue
                }
            }

            val executedDescs = mutableListOf<String>()
            lastActionTargetX = -1
            lastActionTargetY = -1
            lastStepClickedDownload = false
            lastStepActionName = ""
            for ((idx, action) in actionsBatch.withIndex()) {
                lastStepActionName = action.action
                when (action.action) {
                    "click" -> {
                        lastActionTargetX = action.x; lastActionTargetY = action.y
                        if (isBrowser) {
                            val dlRe = Regex("(скачат|download|dwn=|\\.mp3|\\.wav|загрузит)", RegexOption.IGNORE_CASE)
                            val nodeCtx = if (action.nodeId.isNotEmpty()) extractNodeSnippet(uiJson, action.nodeId) else ""
                            if (dlRe.containsMatchIn(action.thought) || dlRe.containsMatchIn(nodeCtx)) {
                                lastStepClickedDownload = true
                            }
                        }
                    }
                    "swipe" -> { lastActionTargetX = action.x2; lastActionTargetY = action.y2 }
                }
                if (!currentCoroutineContext().isActive) return

                if (action.thought.isNotEmpty()) {
                    AgentState.addLog(action.thought)
                }

                if (idx == 0 && actionsBatch.isNotEmpty()) {
                    val planStr = actionsBatch.joinToString(" -> ") { a ->
                        when (a.action) {
                            "open_app" -> "open_app(${a.packageName})"
                            "web_search" -> "web_search(${a.text.take(24)})"
                            "click" -> "click(${a.nodeId.ifEmpty { "raw" }}@${a.x},${a.y})"
                            "swipe" -> "swipe(${a.x},${a.y}->${a.x2},${a.y2})"
                            "type" -> "type(${a.text.take(16)})"
                            "wait" -> "wait(${a.seconds}s)"
                            else -> a.action
                        }
                    }
                    AgentState.addDetailedOnly("[PLAN] (${actionsBatch.size}) $planStr")
                }

                val isSendClick = !prefs.autoSendMessages && action.action == "click" && lastTypedText.isNotEmpty() && isLikelySendButton(action)
                if (isSendClick) {
                    AgentState.setPendingAction(action.copy(text = lastTypedText))
                    AgentState.setStatus(Status.AWAITING_APPROVAL, "Жду подтверждения отправки")
                    return
                }

                val sig = when (action.action) {
                    "click" -> "click:${action.x / 24}:${action.y / 24}"
                    "swipe" -> "swipe:${action.x / 40}:${action.y / 40}:${action.x2 / 40}:${action.y2 / 40}"
                    else -> "${action.action}:${action.nodeId}:${action.x}:${action.y}:${action.text}:${action.seconds}"
                }
                if (sig == lastActionSig) {
                    repeatCount++
                } else {
                    lastActionSig = sig
                    repeatCount = 0
                }

                val maxRepeats = when (action.action) {
                    "wait", "done" -> 9999
                    "swipe" -> 4
                    "click" -> 2
                    else -> 2
                }
                if (repeatCount >= maxRepeats) {
                    if (action.action == "click") {
                        forceNextVision = true
                        AgentState.addLog("СИСТЕМА: Клик по (${action.x},${action.y}) уже повторялся и ничего не меняет! Эта вкладка/кнопка уже активна или не срабатывает — выбери другой элемент, или проскролль экран.")
                    } else {
                        AgentState.addLog("СИСТЕМА: Действие '${action.action}' уже выполнено дважды! Переходи к следующему этапу или вызови done.")
                    }
                    lastActionSig = ""
                    repeatCount = 0
                    break
                }

                var wasPausedBeforeAct = false
                while (currentCoroutineContext().isActive && AgentState.status.value == Status.PAUSED) {
                    wasPausedBeforeAct = true
                    delay(250L)
                }
                applyPendingMiniWindowIfReady(fromPauseResume = wasPausedBeforeAct)
                if (goalEditedWhilePaused) {
                    AgentState.addDetailedOnly("[GOAL] Пропускаю устаревший шаг пакета после изменения задачи")
                    break
                }
                if (wasPausedBeforeAct) {
                    forceNextVision = true
                    AgentState.addDetailedOnly("[PAUSE] Пропускаю устаревший пакет после паузы — перечитываю свежий экран")
                    break
                }
            while (currentCoroutineContext().isActive && android.os.SystemClock.elapsedRealtime() < userMiniWindowPauseUntilMs) {
                delay(150L)
            }
            if (AgentState.status.value == Status.PAUSED || goalEditedWhilePaused) {
                forceNextVision = true
                AgentState.addDetailedOnly("[PAUSE] Пауза или смена цели во время ожидания — пропускаю шаг")
                break
            }
            val actStartMs = android.os.SystemClock.elapsedRealtime()
            isAgentPerformingAction = true
            actionAlreadyWaitedUi = false
            val shouldContinue = try {
                executeAction(action, bypassedApproval = false)
            } finally {
                isAgentPerformingAction = false
                agentActionFinishedAtMs = android.os.SystemClock.elapsedRealtime()
            }
            val actDurMs = android.os.SystemClock.elapsedRealtime() - actStartMs
            if (action.action != "done" && action.action != "wait_reply") {
                AgentState.lastExecutedAction = action
            }
            val actCoords = if (action.action == "swipe") {
                "x=${action.x}, y=${action.y} -> x2=${action.x2}, y2=${action.y2}"
            } else {
                "x=${action.x}, y=${action.y}"
            }
            AgentState.addDetailedOnly("Выполнено: ${action.action} (id=${action.nodeId}, $actCoords, text=${action.text.take(20)}) за ${actDurMs} мс")
            executedDescs.add(
                when (action.action) {
                    "click" -> "click(${action.x},${action.y})"
                    "swipe" -> "swipe(${action.x},${action.y}->${action.x2},${action.y2})"
                    else -> action.action
                }
            )
            lastExecutedSummary = executedDescs.joinToString(" -> ")
            if (action.action == "wait") lastStepWasPassiveWait = true
                if (!shouldContinue) return
                if (idx == 0 && actionsBatch.all { it.action == "wait" || it.action == "wait_reply" }) {
                    AgentState.stepCount = (AgentState.stepCount - 1).coerceAtLeast(0)
                }

                val nextAct = actionsBatch.getOrNull(idx + 1)?.action.orEmpty()
                val mustBreakBatch = idx < actionsBatch.lastIndex && when (action.action) {
                    "type", "open_app", "swipe", "back", "home", "recents", "notifications", "open_notifications" -> true
                    "web_search" -> nextAct != "web_search"
                    "click" -> nextAct == "done" || (action.nodeId.isEmpty() && nextAct != "click")
                    else -> false
                }
                if (mustBreakBatch) {
                    AgentState.addDetailedOnly("[BATCH] Обрываю хвост пакета после ${action.action} (пропущено ${actionsBatch.lastIndex - idx}, след.=$nextAct), перечитываю свежий UI")
                    if (!actionAlreadyWaitedUi && action.action != "wait") waitForUiUpdate(550L, 200L)
                    break
                }

                if (!actionAlreadyWaitedUi && action.action != "wait") {
                    if (idx < actionsBatch.lastIndex) waitForUiUpdate(350L, 100L)
                    else waitForUiUpdate(850L, 360L)
                }
            }
        }

        if (AgentState.stepCount >= MAX_STEPS) {
            stopAgent("Достигнут лимит шагов ($MAX_STEPS) для безопасности.")
        }
    }

    private suspend fun executeAction(action: AgentAction, bypassedApproval: Boolean): Boolean {
        when (action.action) {
            "set_alarm" -> {
                if (action.hour in 0..23 && action.minute in 0..59) {
                    val ok = executeSetAlarm(action.hour, action.minute, action.text)
                    val fmt = String.format("%02d:%02d", action.hour, action.minute)
                    AgentState.addLog(if (ok) "Поставил и включил будильник на $fmt" else "Не удалось поставить будильник")
                } else {
                    AgentState.addLog("Некорректное время будильника")
                }
                delay(400)
                return true
            }
            "set_timer" -> {
                val ok = executeSetTimer(action.seconds, action.text)
                AgentState.addLog(if (ok) "Запустил таймер на ${action.seconds} сек." else "Не удалось запустить таймер")
                delay(400)
                return true
            }
            "web_search" -> {
                val cleanUrl = action.text.trim()
                val tgHandle = when {
                    cleanUrl.startsWith("tg://resolve", ignoreCase = true) ->
                        Regex("domain=([^&\\s]+)", RegexOption.IGNORE_CASE).find(cleanUrl)?.groupValues?.get(1)?.trim() ?: ""
                    cleanUrl.contains("t.me/", ignoreCase = true) && !cleanUrl.contains("t.me/+") ->
                        Regex("t\\.me/([A-Za-z0-9_]+)", RegexOption.IGNORE_CASE).find(cleanUrl)?.groupValues?.get(1)?.trim() ?: ""
                    else -> null
                }
                if (tgHandle != null) {
                    val allowedSource = (AgentState.currentGoal + "\n" + prefs.userMemory).lowercase()
                    if (tgHandle.isEmpty() || !allowedSource.contains(tgHandle.lowercase())) {
                        agentTargetPackage = "telegram"
                        val ok = launchAppSmart("com.exteragram.messenger")
                        AgentState.addDetailedOnly("[GUARD] Заблокирован выдуманный диплинк: $cleanUrl")
                        AgentState.addLog(if (ok) "Юзернейм @$tgHandle не указан в задаче/памяти — открыл ExteraGram для поиска по имени" else "Не удалось открыть ExteraGram")
                        waitForUiUpdate(1100L, 160L)
                        if (ok) ensureMiniWindowIfNeeded()
                        return true
                    }
                }
                if (cleanUrl.startsWith("tg://")) agentTargetPackage = "telegram"
                else if (cleanUrl.startsWith("vk://")) agentTargetPackage = "vkontakte"
                val ok = executeWebSearch(cleanUrl)
                val isDeepLink = cleanUrl.startsWith("tg://") || cleanUrl.startsWith("vk://")
                AgentState.addLog(if (ok) (if (isDeepLink) "Открыл диалог по ссылке: $cleanUrl" else "Открыл в браузере: $cleanUrl") else "Не удалось открыть ссылку")
                waitForUiUpdate(if (isDeepLink) 1700L else 2500L, if (isDeepLink) 550L else 850L)
                if (ok) ensureMiniWindowIfNeeded()
                return true
            }
            "dial" -> {
                val ok = executeDial(action.text)
                AgentState.addLog(if (ok) "Открыл набор номера: ${action.text}" else "Не удалось открыть звонилку")
                delay(600)
                return true
            }
            "share_attachment" -> {
                val files = AgentState.attachedFiles
                if (files.isEmpty()) {
                    AgentState.addLog("Нет прикреплённых файлов для отправки")
                    return true
                }
                val rawIdx = action.text.trim()
                val parsedNum = rawIdx.toIntOrNull()
                val idx = when {
                    parsedNum != null && parsedNum in 1..files.size -> parsedNum - 1
                    rawIdx.isEmpty() && files.size == 1 -> 0
                    else -> {
                        AgentState.addLog("Вложение не выбрано: некорректный номер «$rawIdx» (1..${files.size})")
                        return true
                    }
                }
                val att = files[idx]
                val file = java.io.File(att.localPath)
                if (!file.exists()) {
                    AgentState.addLog("Прикреплённый файл не найден: ${att.name}")
                    return true
                }
                try {
                    val uri = androidx.core.content.FileProvider.getUriForFile(
                        this,
                        "$packageName.fileprovider",
                        file
                    )
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = att.mimeType
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val reqPkg = action.packageName.trim()
                    val resolvedPkg = when {
                        reqPkg.contains("telegram", ignoreCase = true) || reqPkg.contains("exteragram", ignoreCase = true) || reqPkg.equals("tg", ignoreCase = true) -> {
                            listOf("com.exteragram.messenger", "org.telegram.messenger", "org.thunderdog.challegram")
                                .firstOrNull { p -> packageManager.getLaunchIntentForPackage(p) != null }
                                ?: reqPkg
                        }
                        reqPkg.isNotEmpty() -> reqPkg
                        else -> ""
                    }
                    if (resolvedPkg.isNotEmpty()) {
                        sendIntent.setPackage(resolvedPkg)
                        agentTargetPackage = resolvedPkg
                    }
                    val targetIntent = if (resolvedPkg.isNotEmpty() && sendIntent.resolveActivity(packageManager) != null) {
                        sendIntent
                    } else {
                        sendIntent.setPackage(null)
                        Intent.createChooser(sendIntent, "Отправить ${att.name}").apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    }
                    startActivity(targetIntent)
                    AgentState.addLog("Передал вложение «${att.name}» в ${resolvedPkg.ifEmpty { "выбор приложения" }}")
                    waitForUiUpdate(1200L, 260L)
                    ensureMiniWindowIfNeeded()
                } catch (e: Exception) {
                    AgentState.addLog("Не удалось передать вложение: ${e.message}")
                }
                return true
            }
            "open_app" -> {
                agentTargetPackage = action.packageName
                val ok = launchAppSmart(action.packageName)
                AgentState.addLog(if (ok) "Открыл приложение: ${action.packageName}" else "Не удалось найти приложение: ${action.packageName}")
                if (ok) {
                    stopUiDiffWatch(clearLog = true)
                    val strictPkg = action.packageName.contains('.')
                    var openedTarget = false
                    val waitStart = android.os.SystemClock.elapsedRealtime()
                    while (android.os.SystemClock.elapsedRealtime() - waitStart < 1600L) {
                        val curPkg = getActiveRootWindow()?.packageName?.toString().orEmpty()
                        if (curPkg.isNotEmpty() && curPkg != packageName &&
                            curPkg != "com.android.systemui" && !RomAdapter.isLauncherPackage(curPkg) &&
                            (!strictPkg || matchesTargetPackage(curPkg))
                        ) {
                            openedTarget = true
                            break
                        }
                        delay(120L)
                    }
                    delay(240L)
                    val finalPkg = getActiveRootWindow()?.packageName?.toString().orEmpty()
                    if (openedTarget || (finalPkg.isNotEmpty() && finalPkg != packageName && !RomAdapter.isLauncherPackage(finalPkg))) {
                        ensureMiniWindowIfNeeded()
                    }
                } else {
                    waitForUiUpdate(1100L, 160L)
                }
                return true
            }
            "click" -> {
                val wasSend = lastTypedText.isNotEmpty() && isCurrentWindowMessenger()
                if (wasSend) startUiDiffWatch(reset = true)
                performSmartClick(action.nodeId, action.x, action.y)
                if (bypassedApproval) {
                    AgentState.addLog("Отправил сообщение: «$lastTypedText»")
                    hasSentMessageInTask = true
                    lastTypedText = ""
                }
                if (wasSend) waitForUiUpdate(1100L, 160L)
                return true
            }
            "type" -> {
                val rootCheck = getActiveRootWindow()
                val pkgCheck = (rootCheck?.packageName?.toString() ?: "").lowercase()
                val isChatAppCheck = isMessengerPackage(pkgCheck)
                val topSearchLimitY = (getRealScreenSize().second * 0.18f).toInt().coerceAtLeast(220)
                if (isChatAppCheck && action.y in 1..topSearchLimitY && lastTypedText.isNotEmpty() && action.text.length > 15) {
                    AgentState.addLog("СИСТЕМА: Чат ещё не открыт! Поле наверху — это поиск. Нажми на строку результата поиска ниже (y ~ 350), а не вводи туда сообщение.")
                    return true
                }
                val resolvedText = if (action.text.contains("{{PAYLOAD}}") && AgentState.attachedPayload.isNotBlank()) {
                    val rawPayload = AgentState.attachedPayload
                    val maxPayloadLen = if (isChatAppCheck) 3900 else 24_000
                    val safePayload = if (rawPayload.length > maxPayloadLen) {
                        val half = (maxPayloadLen - 200) / 2
                        val cut = rawPayload.length - half * 2
                        AgentState.addLog("Внимание: текст вложения (${rawPayload.length} симв.) сокращён на $cut симв. под лимит поля ввода")
                        rawPayload.take(half) + "\n...\n[сокращено $cut симв.]\n...\n" + rawPayload.takeLast(half)
                    } else {
                        rawPayload
                    }
                    action.text.replace("{{PAYLOAD}}", safePayload)
                } else {
                    action.text
                }
                val ok = performSmartType(action.nodeId, action.x, action.y, resolvedText)
                if (!ok) {
                    AgentState.addLog("Не удалось вставить текст в поле, пробую заново")
                    return true
                }
                lastTypedText = if (isCurrentWindowMessenger()) resolvedText else ""
                val logPreview = if (resolvedText.length > 120) resolvedText.take(120) + "… (${resolvedText.length} симв.)" else resolvedText
                AgentState.addLog("Набрал текст: «$logPreview»")
                if (prefs.autoSendMessages) {
                    delay(280)
                    val root = getActiveRootWindow()
                    val pkg = (root?.packageName?.toString() ?: "").lowercase()
                    val isChatApp = pkg.contains("telegram") || pkg.contains("exteragram") || pkg.contains("vkontakte") || pkg.contains("whatsapp")
                    val winRect = Rect().also { root?.getBoundsInScreen(it) }
                    val minSendY = if (winRect.height() > 0) winRect.top + (winRect.height() * 0.55f).toInt() else 900
                    val effectiveTypeY = if (lastTypedTargetY > 0) lastTypedTargetY else action.y
                    if (isChatApp && root != null && effectiveTypeY >= minSendY) {
                        val sendNode = findSendButtonNode(root)
                        if (sendNode != null) {
                            val r = Rect()
                            sendNode.getBoundsInScreen(r)
                            if (r.width() > 0 && r.height() > 0) {
                                startUiDiffWatch(reset = true)
                                val clickedNative = sendNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                AgentState.addDetailedOnly(
                                    "[AUTOSEND] cls=${sendNode.className} | id=${sendNode.viewIdResourceName} | desc=${sendNode.contentDescription} | rect=${r.left},${r.top}-${r.right},${r.bottom} | native=$clickedNative"
                                )
                                if (!clickedNative) {
                                    dispatchGestureTap(r.centerX(), r.centerY())
                                }
                                waitForUiUpdate(500L, 140L)
                                val checkRoot = getActiveRootWindow()
                                val checkEdits = mutableListOf<AccessibilityNodeInfo>()
                                findAllEditables(checkRoot, checkEdits)
                                val stillHasText = checkEdits.any { (it.text?.toString() ?: "").trim() == lastTypedText.trim() }
                                if (!stillHasText) {
                                    lastTypedText = ""
                                    AgentState.addLog("Автоматически нажал кнопку отправки")
                    hasSentMessageInTask = true
                                } else {
                                    AgentState.addLog("СИСТЕМА: Нажал кнопку рядом с полем, но текст «$lastTypedText» всё ещё не отправлен! Найди и нажми кнопку отправки вручную.")
                                }
                            }
                        }
                    }
                }
                return true
            }
            "swipe" -> {
                val sc = sanitizeSwipeCoords(action.x, action.y, action.x2, action.y2)
                if (sc[0] != action.x || sc[1] != action.y) {
                    AgentState.addDetailedOnly("[SWIPE-SAFE] Отодвинул старт свайпа от системного края: (${action.x},${action.y}) -> (${sc[0]},${sc[1]})")
                }
                flyCursorBeforeAction(sc[0], sc[1])
                performSwipe(sc[0], sc[1], sc[2], sc[3])
                delay(380L)
                return true
            }
            "back" -> {
                performGlobalAction(GLOBAL_ACTION_BACK)
                return true
            }
            "home" -> {
                performGlobalAction(GLOBAL_ACTION_HOME)
                return true
            }
            "recents" -> {
                AgentState.addLog("Открываю меню недавних приложений...")
                val ok = performGlobalAction(GLOBAL_ACTION_RECENTS)
                AgentState.addDetailedOnly("[RECENTS] performGlobalAction ok=$ok")
                waitForUiUpdate(900L, 250L)
                return true
            }
            "wait" -> {
                val goalL = AgentState.currentGoal.lowercase()
                val thoughtL = action.thought.lowercase()
                val rootNow = getActiveRootWindow()
                val pkgNow = (rootNow?.packageName?.toString() ?: "").lowercase()
                val inMessenger = isMessengerPackage(pkgNow)
                val editsNow = mutableListOf<AccessibilityNodeInfo>()
                findAllEditables(rootNow, editsNow)
                val winRectNow = Rect().also { rootNow?.getBoundsInScreen(it) }
                val minInputY = winRectNow.top + (winRectNow.height() * 0.32f).toInt()
                val hasChatInput = inMessenger && (findSendButtonNode(rootNow) != null || editsNow.any { ed ->
                    val er = Rect().also { ed.getBoundsInScreen(it) }
                    val meta = ((ed.viewIdResourceName ?: "") + " " + (ed.hintText ?: "") + " " + (ed.contentDescription ?: "")).lowercase()
                    val isSearchField = meta.contains("search") || meta.contains("поиск")
                    !isSearchField && er.width() > 0 && er.height() > 0 && (winRectNow.height() <= 0 || er.centerY() >= minInputY)
                })
                val isFixedWatch = goalL.contains("следи") || goalL.contains("на протяжении") ||
                    thoughtL.contains("видео") || thoughtL.contains("ролик") || thoughtL.contains("смотрю видео") || thoughtL.contains("смотрю ролик")
                val wantsChatWait = goalL.contains("жди ответ") || goalL.contains("жди от") ||
                    goalL.contains("не выходи") || goalL.contains("пока не остановлю") ||
                    goalL.contains("пока я тебя не остановлю") || goalL.contains("пообщ") ||
                    thoughtL.contains("жду ответ") || thoughtL.contains("жду сообщ")
                val wakeOnIncoming = !isFixedWatch && hasChatInput && wantsChatWait
                val isTurnWait = !inMessenger && !isFixedWatch && (
                    pkgNow.contains("chess") ||
                    thoughtL.contains("ход") || thoughtL.contains("соперник") ||
                    thoughtL.contains("противник") || thoughtL.contains("бот") ||
                    goalL.contains("шахмат") || goalL.contains("парти")
                )
                val rawSec = if (action.seconds > 0) action.seconds else if (wakeOnIncoming) 60 else if (isTurnWait) 3 else 10
                val hasExplicitGoalTime = Regex("""\d+\s*(?:сек|мин)""").containsMatchIn(goalL)
                val effectiveSec = when {
                    wakeOnIncoming && hasExplicitGoalTime -> rawSec.coerceIn(5, 300)
                    wakeOnIncoming -> rawSec.coerceIn(60, 300)
                    isTurnWait -> rawSec.coerceIn(1, 4)
                    else -> rawSec.coerceIn(1, 180)
                }
                performSmartWait(effectiveSec, wakeOnIncoming = wakeOnIncoming)
                if (!inMessenger) forceNextVision = true
                return true
            }
            "wait_reply" -> {
                val rootNow = getActiveRootWindow()
                if (lastTypedText.isNotEmpty() && rootNow != null) {
                    val sendNode = findSendButtonNode(rootNow)
                    if (!prefs.autoSendMessages) {
                        if (sendNode != null) {
                            val r = Rect().also { sendNode.getBoundsInScreen(it) }
                            if (r.width() > 0 && r.height() > 0) {
                                AgentState.addDetailedOnly("[GUARD] wait_reply при autoSend=false — запрашиваю подтверждение")
                                AgentState.setPendingAction(AgentAction("click", x = r.centerX(), y = r.centerY(), text = lastTypedText))
                                AgentState.setStatus(Status.AWAITING_APPROVAL, "Жду подтверждения отправки")
                                return false
                            }
                        }
                        AgentState.addLog("Ожидание отложено: проверьте и отправьте черновик вручную")
                        AgentState.setStatus(Status.PAUSED, "Проверьте черновик сообщения")
                        return true
                    }
                    if (sendNode != null) {
                        val r = Rect().also { sendNode.getBoundsInScreen(it) }
                        if (r.width() > 0 && r.height() > 0) {
                            val ok = sendNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) || dispatchGestureTapSuspend(r.centerX(), r.centerY())
                            if (ok) {
                                AgentState.addLog("Доотправил сообщение перед ожиданием ответа")
                                hasSentMessageInTask = true
                                lastTypedText = ""
                                waitForUiUpdate(800L, 250L)
                            } else {
                                AgentState.addLog("Не удалось доотправить сообщение перед ожиданием ответа")
                                return true
                            }
                        }
                    }
                }
                val goalL = AgentState.currentGoal.lowercase()
                val stayInChat = goalL.contains("не выходи") || goalL.contains("останься") ||
                    goalL.contains("оставайся") || goalL.contains("не сворачивай") ||
                    goalL.contains("пока не остановлю") || goalL.contains("пока я тебя не остановлю")
                if (stayInChat) {
                    AgentState.addDetailedOnly("[WAIT] Перехватил wait_reply — остаюсь в чате и включаю умное ожидание")
                    performSmartWait(60, wakeOnIncoming = true)
                    return true
                }
                val headerName = extractChatHeaderTitle(getActiveRootWindow())
                val resolvedSender = if (headerName.isNotBlank()) headerName else action.contactName
                AgentState.expectedSender = resolvedSender
                AgentState.expectedPackage = action.targetApp
                AgentState.addLog("Сворачиваюсь и жду ответа от «${action.contactName}»...")
                AgentState.setStatus(Status.WAITING_FOR_REPLY, "Жду ответ от ${action.contactName}")
                returnToAgentApp()
                return false
            }
            "notifications", "open_notifications" -> {
                val ok = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                if (ok) openedNotificationsInGoal = true
                forceNextVision = true
                AgentState.addLog(if (ok) "Открыл шторку уведомлений" else "Не удалось открыть шторку уведомлений")
                delay(550L)
                return true
            }
            "suggest_chat" -> {
                val msg = action.report.trim().ifEmpty {
                    "Сейчас включён режим Агента для управления смартфоном — для обычного общения и вопросов лучше переключиться в режим Чата."
                }
                val goalPrompt = AgentState.currentGoal.trim().replace(Regex("^(?:Вы:\\s*)+", RegexOption.IGNORE_CASE), "")
                AgentState.addDetailedOnly("[MODE] suggest_chat | goal=$goalPrompt | report=${msg.take(140).replace("\n", " ")}")
                stopUiDiffWatch(clearLog = false)
                AgentState.finishTask(
                    report = msg,
                    aborted = false,
                    suggestSwitchToChat = true,
                    suggestedChatPrompt = goalPrompt
                )
                if (getActiveRootWindow()?.packageName?.toString() != packageName) {
                    returnToAgentApp()
                }
                return false
            }
            "done" -> {
                val goalL = AgentState.currentGoal.lowercase()
                if (goalL.contains("шторк") && !openedNotificationsInGoal && blockedPrematureDoneCount < 2) {
                    blockedPrematureDoneCount++
                    forceNextVision = true
                    AgentState.addDetailedOnly("[GUARD] Заблокирован преждевременный done: не открыта шторка ($blockedPrematureDoneCount/2)")
                    AgentState.addLog("СИСТЕМА: Ты ещё НЕ открывал шторку уведомлений! В задаче требуется проверить её — вызови {\"action\":\"notifications\"}, посмотри содержимое и только потом завершай задачу.")
                    return true
                }
                val curRootDone = getActiveRootWindow()
                val curPkgDone = (curRootDone?.packageName?.toString() ?: "").lowercase()
                if (curPkgDone.contains("chess")) {
                    val screenTxt = extractScreenTextItems(curRootDone).joinToString(" ") { it.first }.lowercase()
                    val isChessPuzzle = listOf("задач", "puzzle", "головолом", "тактик").any { goalL.contains(it) }
                    if (isChessPuzzle) {
                        val hasPuzzleDone = listOf(
                            "решено", "solved", "выполнено", "верно", "correct",
                            "следующая задача", "next puzzle", "задача решена", "puzzle solved", "отлично"
                        ).any { screenTxt.contains(it) }
                        if (!hasPuzzleDone && blockedPrematureDoneCount < 2) {
                            blockedPrematureDoneCount++
                            forceNextVision = true
                            AgentState.addDetailedOnly("[GUARD] Заблокирован преждевременный done в задаче дня ($blockedPrematureDoneCount/2)")
                            AgentState.addLog("СИСТЕМА: Задача дня ещё не решена (нет статуса «Решено»/«Solved»)! Сделай ход или открой задачу дня.")
                            return true
                        }
                    } else {
                        val hasGameOver = listOf(
                            "мат", "checkmate", "побед", "выиграл", "проиграл", "won", "winner",
                            "ничья", "пат", "draw", "stalemate", "реванш", "rematch",
                            "новая партия", "new game", "game review", "обзор партии",
                            "сдался", "resigned", "время вышло", "time out"
                        ).any { screenTxt.contains(it) }
                        val hasActiveControls = listOf("сдаться", "прервать", "resign", "abort").any { screenTxt.contains(it) }
                        val maxBlocks = if (hasActiveControls) 6 else 3
                        if (!hasGameOver && blockedPrematureDoneCount < maxBlocks) {
                            blockedPrematureDoneCount++
                            forceNextVision = true
                            AgentState.addDetailedOnly("[GUARD] Заблокирован преждевременный done в шахматах ($blockedPrematureDoneCount/$maxBlocks, activeCtrl=$hasActiveControls)")
                            AgentState.addLog("СИСТЕМА: Партия ещё НЕ закончена (на экране нет мата/победы/ничьей)! Игнорируй реплики бота и продолжай играть.")
                            return true
                        }
                    }
                }
                val continuousMode = goalL.contains("пока не остановлю") ||
                    goalL.contains("пока я тебя не остановлю") ||
                    goalL.contains("пока не стопну") ||
                    goalL.contains("до остановки") ||
                    goalL.contains("не останавливайся")
                if (continuousMode) {
                    AgentState.addDetailedOnly("[GUARD] Заблокировал done — задача активна до ручной остановки пользователем")
                    AgentState.stepCount = (AgentState.stepCount - 1).coerceAtLeast(0)
                    performSmartWait(60, wakeOnIncoming = true)
                    return true
                }
                val mentionsChat = listOf(
                    "тг", "телег", "exteragram", "вк", "whatsapp", "чат", "диалог", "избранн", "сообщен", "@"
                ).any { goalL.contains(it) }
                val goalNoReport = goalL
                    .replace(Regex("напиши(?:\\s+(?:мне|сюда|кратк\\w*|коротк\\w*|небольш\\w*|подробн\\w*|общ\\w*|в))*\\s+(?:отч[её]т|итог|вывод|резюме|результат|ответ)\\w*"), "")
                    .replace(Regex("(?:в отч[её]т|итог|вывод|резюме)\\w*[^,.;]*напиши"), "")
                    .let { cleaned ->
                        if (!mentionsChat) {
                            cleaned.replace(Regex("напиши\\s+(?:мне\\s+)?(?:что|как|какой|какая|какие|сколько|где|когда)\\b"), "")
                        } else cleaned
                    }
                val wantsSendMsg = (goalNoReport.contains("напиши") || goalNoReport.contains("отправ") ||
                    goalNoReport.contains("скинь") || goalNoReport.contains("передай")) &&
                    (!goalL.contains("в отч") || mentionsChat)
                val looksLikeMediaSent = AgentState.attachedFiles.isNotEmpty() && (
                    formatUiDiffTimeline().lowercase().let { it.contains("отправлено") || it.contains("отправка") || it.contains("sent") } ||
                    AgentState.taskScratchpad.lowercase().let { it.contains("отправлен") || it.contains("sent") }
                )
                if (wantsSendMsg && !hasSentMessageInTask && !looksLikeMediaSent) {
                    if (!prefs.autoSendMessages && lastTypedText.isNotEmpty()) {
                        val sendNode = findSendButtonNode(getActiveRootWindow())
                        if (sendNode != null) {
                            val sr = Rect().also { sendNode.getBoundsInScreen(it) }
                            val sendAction = AgentAction(
                                action = "click",
                                x = sr.centerX(),
                                y = sr.centerY(),
                                text = lastTypedText
                            )
                            AgentState.addDetailedOnly("[GUARD] Модель вызвала done при autoSend=false — запрашиваю подтверждение отправки")
                            AgentState.setPendingAction(sendAction)
                            AgentState.setStatus(Status.AWAITING_APPROVAL, "Жду подтверждения отправки")
                            return false
                        }
                    }
                    if (blockedPrematureDoneCount < 2) {
                        blockedPrematureDoneCount++
                        AgentState.addDetailedOnly("[GUARD] Заблокирован преждевременный done — сообщение не отправлено ($blockedPrematureDoneCount/2)")
                        if (lastTypedText.isNotEmpty()) {
                            AgentState.addLog("СИСТЕМА: Текст «${lastTypedText.take(40)}» всё ещё в поле ввода и НЕ отправлен! Нажми кнопку Отправить через \"click\" вместо \"done\".")
                        } else {
                            AgentState.addLog("СИСТЕМА: Сообщение ещё НЕ отправлено! Сначала введи текст в чат через \"type\" и отправь его, только потом вызывай \"done\".")
                        }
                        return true
                    }
                }
                val stayInChat = goalL.contains("не выходи") || goalL.contains("останься") ||
                    goalL.contains("оставайся") || goalL.contains("не сворачивай")
                val needsReply = goalL.contains("жди от") || goalL.contains("жди ответ") ||
                    goalL.contains("дождись") || goalL.contains("как ответит") || goalL.contains("когда ответит")
                if (needsReply && (mentionsChat || isCurrentWindowMessenger()) && !stayInChat && !hasCompletedWaitReply && blockedPrematureDoneCount < 2) {
                    blockedPrematureDoneCount++
                    AgentState.addDetailedOnly("[GUARD] Заблокирован преждевременный done: не вызван wait_reply ($blockedPrematureDoneCount/2)")
                    AgentState.addLog("СИСТЕМА: Нельзя завершать задачу — ты ещё не отправил первое сообщение и не перешёл в режим wait_reply!")
                    return true
                }
                val fullReport = buildString {
                    appendLine(action.report.ifEmpty { "Задача выполнена." })
                    appendLine("\n--- Лог действий ---")
                    AgentState.getActionLogSnapshot().forEachIndexed { i, step ->
                        appendLine("${i + 1}. $step")
                    }
                }
                AgentState.addDetailedOnly("[DONE] steps=${AgentState.stepCount} | report=${action.report.take(140).replace("\n", " ")}")
                stopUiDiffWatch(clearLog = false)
                AgentState.finishTask(fullReport, aborted = false)
                returnToAgentApp()
                return false
            }
            else -> return true
        }
    }

    fun findContentRectsUnder(targetRect: Rect): List<Rect> {
        return try {
            val dm = resources.displayMetrics
            var root: AccessibilityNodeInfo? = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                val wins = windows
                if (wins != null) {
                    val w = wins.firstOrNull { it.isFocused && it.root?.packageName?.toString() != packageName }
                        ?: wins.firstOrNull {
                            it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                                it.root?.packageName?.toString() != packageName
                        }
                    root = w?.root
                }
            }
            if (root == null) {
                val cand = rootInActiveWindow
                if (cand != null && cand.packageName?.toString() != packageName) root = cand
            }
            UiTreeDumper.findContentRectsUnder(root, targetRect, dm.widthPixels, dm.heightPixels)
        } catch (_: Exception) { emptyList() }
    }

    suspend fun captureDebugSnapshot(): AgentDebugSnapshot? {
        val nowMs = System.currentTimeMillis()
        var pkgName = ""
        var nodeCount = 0
        val nodesArr = org.json.JSONArray()
        try {
            val activeRoot = rootInActiveWindow
            pkgName = activeRoot?.packageName?.toString().orEmpty()
            val rect = android.graphics.Rect()
            fun walk(node: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
                if (node == null || nodeCount >= 220 || depth > 28) return
                if (!node.isVisibleToUser) return
                node.getBoundsInScreen(rect)
                val txt = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val resId = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
                val interesting = txt.isNotEmpty() || desc.isNotEmpty() || node.isClickable || node.isEditable || node.isScrollable || resId.isNotEmpty()
                if (interesting && rect.width() > 0 && rect.height() > 0) {
                    nodeCount++
                    nodesArr.put(org.json.JSONObject().apply {
                        put("i", nodeCount)
                        put("cls", node.className?.toString()?.substringAfterLast('.').orEmpty())
                        if (txt.isNotEmpty()) put("t", txt.take(120))
                        if (desc.isNotEmpty()) put("d", desc.take(120))
                        if (resId.isNotEmpty()) put("id", resId.take(60))
                        put("b", "${rect.left},${rect.top},${rect.right},${rect.bottom}")
                        if (node.isClickable) put("click", true)
                        if (node.isEditable) put("edit", true)
                        if (node.isScrollable) put("scroll", true)
                    })
                }
                val cnt = node.childCount
                for (i in 0 until cnt) {
                    if (nodeCount >= 220) break
                    walk(node.getChild(i), depth + 1)
                }
            }
            walk(activeRoot, 0)
        } catch (_: Exception) {}

        val dumpObj = org.json.JSONObject().apply {
            put("pkg", pkgName)
            put("nodes", nodeCount)
            put("items", nodesArr)
        }
        val uiJson = try { dumpObj.toString(2) } catch (_: Exception) { dumpObj.toString() }

        var gridB64: String? = null
        try {
            val rawBmp = captureRawScreenshot()
            if (rawBmp != null) {
                val rendered = ScreenVisionHelper.renderAnnotatedScreenshot(rawBmp, null)
                gridB64 = rendered.base64
                if (!rawBmp.isRecycled) rawBmp.recycle()
            }
        } catch (_: Exception) {}

        return AgentDebugSnapshot(
            packageName = pkgName,
            capturedAtMs = nowMs,
            nodeCount = nodeCount,
            uiDumpJson = uiJson,
            screenshotBase64 = gridB64
        )
    }

    suspend fun captureRawScreenshot(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            withTimeoutOrNull(2200L) {
                suspendCancellableCoroutine { cont ->
                    try {
                        takeScreenshot(
                            Display.DEFAULT_DISPLAY,
                            agentExecutor,
                            object : TakeScreenshotCallback {
                                override fun onSuccess(screenshot: ScreenshotResult) {
                                    try {
                                        val hwBmp = Bitmap.wrapHardwareBuffer(
                                            screenshot.hardwareBuffer,
                                            screenshot.colorSpace
                                        )
                                        screenshot.hardwareBuffer.close()
                                        if (hwBmp == null) {
                                            if (cont.isActive) cont.resume(null)
                                            return
                                        }
                                        val softBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                                        hwBmp.recycle()
                                        if (cont.isActive) cont.resume(softBmp)
                                    } catch (_: Exception) {
                                        if (cont.isActive) cont.resume(null)
                                    }
                                }
                                override fun onFailure(errorCode: Int) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            }
                        )
                    } catch (_: Exception) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        } finally {
            Unit
        }
    }

    private suspend fun captureScreenshotBase64(cropRect: Rect? = null): String? {
        try {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val overlay = OverlayService.instance
        overlay?.setHiddenForCapture(true, cropRect)
        return try {
            withTimeoutOrNull(2200L) {
            suspendCancellableCoroutine { cont ->
                try {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        agentExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                try {
                                    val hwBmp = Bitmap.wrapHardwareBuffer(
                                        screenshot.hardwareBuffer,
                                        screenshot.colorSpace
                                    )
                                    screenshot.hardwareBuffer.close()
                                    if (hwBmp == null) {
                                        if (cont.isActive) cont.resume(null)
                                        return
                                    }
                                    val softBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                                    hwBmp.recycle()

                                    val rendered = ScreenVisionHelper.renderAnnotatedScreenshot(softBmp, cropRect)
                                    lastCapturedVisualSamples = rendered.samples
                                    rendered.cropLogInfo?.let { AgentState.addDetailedOnly(it) }
                                    if (cont.isActive) cont.resume(rendered.base64)
                                } catch (_: Exception) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                AgentState.addDetailedOnly("[VISION] takeScreenshot failed: code=$errorCode")
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            }
            }
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                overlay?.setHiddenForCapture(false)
            }
        }
        } finally {
            Unit
        }
    }

    private fun analyzeVisualDiff(
        a: VisualSampleGrid?,
        b: VisualSampleGrid?,
        targetX: Int,
        targetY: Int
    ): VisualDiffReport = ScreenVisionHelper.analyzeVisualDiff(a, b, targetX, targetY)

    private fun launchAppSmart(query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return false
        return try {
            SystemScanner.findPackageInCache(prefs, q)?.let { cachedPkg ->
                packageManager.getLaunchIntentForPackage(cachedPkg)?.let {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val opts = buildLaunchOptionsBundle(); if (opts != null) startActivity(it, opts) else startActivity(it)
                    return true
                }
            }
            packageManager.getLaunchIntentForPackage(q)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val opts = buildLaunchOptionsBundle(); if (opts != null) startActivity(it, opts) else startActivity(it)
                return true
            }
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = packageManager.queryIntentActivities(mainIntent, 0)
            val lowerQ = q.lowercase()
            val match = apps.firstOrNull {
                it.loadLabel(packageManager).toString().lowercase().contains(lowerQ) ||
                        it.activityInfo.packageName.lowercase().contains(lowerQ)
            }
            if (match != null) {
                packageManager.getLaunchIntentForPackage(match.activityInfo.packageName)?.let {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val opts = buildLaunchOptionsBundle(); if (opts != null) startActivity(it, opts) else startActivity(it)
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun executeSetAlarm(hour: Int, minute: Int, label: String): Boolean = try {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            putExtra(AlarmClock.EXTRA_MESSAGE, label.ifEmpty { "Niobi" })
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val opts = buildLaunchOptionsBundle(); if (opts != null) startActivity(intent, opts) else startActivity(intent)
        true
    } catch (_: Exception) { false }

    private fun executeSetTimer(seconds: Int, label: String): Boolean = try {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceAtLeast(1))
            putExtra(AlarmClock.EXTRA_MESSAGE, label.ifEmpty { "Таймер" })
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val opts = buildLaunchOptionsBundle(); if (opts != null) startActivity(intent, opts) else startActivity(intent)
        true
    } catch (_: Exception) { false }

    private fun executeWebSearch(queryOrUrl: String): Boolean = try {
        val q = queryOrUrl.trim()
        val uri = if (q.contains("://")) {
            Uri.parse(q)
        } else {
            Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))
        }
        val isWeb = uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (isWeb) {
                putExtra("create_new_tab", true)
            }
        }
        val opts = buildLaunchOptionsBundle(); if (opts != null) startActivity(intent, opts) else startActivity(intent)
        true
    } catch (_: Exception) { false }

    private fun executeDial(phone: String): Boolean = try {
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + phone.trim())).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val opts = buildLaunchOptionsBundle(); if (opts != null) startActivity(intent, opts) else startActivity(intent)
        true
    } catch (_: Exception) { false }

    private fun isLikelySendButton(action: AgentAction): Boolean {
        val mappedNode = if (action.nodeId.isNotEmpty()) nodeMap[action.nodeId] else null
        if (mappedNode != null) {
            val desc = (mappedNode.contentDescription?.toString() ?: "").lowercase()
            val txt = (mappedNode.text?.toString() ?: "").lowercase()
            val id = (mappedNode.viewIdResourceName ?: "").lowercase()
            val isSendAs = desc.contains("от имени") || desc.contains("от лица") || desc.contains("send as") || txt.contains("от имени")
            if (!isSendAs && (desc.contains("отправ") || desc.contains("send") || txt.contains("отправ") || txt.contains("send") || id.contains("send"))) {
                return true
            }
        }
        val root = getActiveRootWindow() ?: return false
        val sendNode = findSendButtonNode(root)
        if (sendNode != null) {
            val rect = Rect()
            sendNode.getBoundsInScreen(rect)
            if (kotlin.math.abs(rect.centerX() - action.x) < 250 && kotlin.math.abs(rect.centerY() - action.y) < 250) {
                return true
            }
        }
        return false
    }

    private fun findAllEditables(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) =
        UiTreeDumper.findAllEditables(node, out)

    private suspend fun performSmartType(nodeId: String, x: Int, y: Int, text: String): Boolean {
        val freshRoot0 = getActiveRootWindow()
        val pkg0 = (freshRoot0?.packageName?.toString() ?: "").lowercase()
        val isMessenger0 = pkg0.contains("telegram") || pkg0.contains("exteragram") || pkg0.contains("vkontakte") || pkg0.contains("whatsapp")

        // Собираем все живые EditText на экране прямо сейчас
        val allEditables = mutableListOf<AccessibilityNodeInfo>()
        findAllEditables(freshRoot0, allEditables)

        var target: AccessibilityNodeInfo? = null
        val winRect0 = Rect().also { freshRoot0?.getBoundsInScreen(it) }
        val minChatY0 = if (winRect0.height() > 0) winRect0.top + (winRect0.height() * 0.55f).toInt() else 800
        if (isMessenger0 && y >= minChatY0 && allEditables.isNotEmpty()) {
            // В чате берём самый нижний EditText (поле ввода сообщения)
            target = allEditables.maxByOrNull { n ->
                val r = Rect()
                n.getBoundsInScreen(r)
                r.bottom
            }
        }
        if (target == null) {
            val mapped = if (nodeId.isNotEmpty()) nodeMap[nodeId] else null
            target = if (mapped != null && mapped.isEditable) mapped else findEditableChild(mapped)
        }
        if (target == null && allEditables.isNotEmpty()) {
            target = allEditables.minByOrNull { n ->
                val r = Rect()
                n.getBoundsInScreen(r)
                kotlin.math.abs(r.centerY() - y)
            }
        }
        if (target == null) {
            target = findEditableNode(freshRoot0, x, y) ?: freshRoot0?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }

        // Попытка 1: нативный ACTION_FOCUS + ACTION_SET_TEXT без слепого тапа по экрану
        target?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        var inserted = target?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true

        // Попытка 2: только если нативный SET_TEXT не сработал — тапаем строго в центр найденного EditText
        if (!inserted && target != null) {
            val rect = Rect()
            target.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                dispatchGestureTap(rect.centerX(), rect.centerY())
                delay(300)
            }
            val freshRoot = getActiveRootWindow()
            val freshTarget = freshRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: target
            inserted = freshTarget.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (!inserted) {
                try {
                    withContext(Dispatchers.Main) {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("agent_input", text))
                    }
                    delay(80)
                    inserted = freshTarget.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                } catch (_: Exception) {}
            }
            target = freshTarget
        }

        val tRect = Rect().also { target?.getBoundsInScreen(it) }
        lastTypedTargetY = if (tRect.height() > 0) tRect.centerY() else y
        AgentState.addDetailedOnly(
            "[TYPE] pkg=$pkg0 | editables=${allEditables.size} | target=${target?.viewIdResourceName ?: target?.className ?: "null"} (${tRect.left},${tRect.top}-${tRect.right},${tRect.bottom}) | ok=$inserted"
        )
        if (inserted) {
            delay(260)
            if (!isMessenger0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                target?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
        }
        return inserted
    }

    private fun findEditableChild(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? =
        UiTreeDumper.findEditableChild(node)

    private suspend fun performSmartClick(nodeId: String, x: Int, y: Int) {
        val root = getActiveRootWindow()
        // 1. Авто-примагничивание к кнопке отправки после ввода текста
        if (lastTypedText.isNotEmpty() && root != null) {
            val sendNode = findSendButtonNode(root)
            if (sendNode != null) {
                val rect = Rect()
                sendNode.getBoundsInScreen(rect)
                if (kotlin.math.abs(rect.centerX() - x) < 250 && kotlin.math.abs(rect.centerY() - y) < 250) {
                    val nativeOk = sendNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    hasSentMessageInTask = true
                    AgentState.addDetailedOnly("[CLICK] magnet-send id=${sendNode.viewIdResourceName} desc=${sendNode.contentDescription} rect=${rect.left},${rect.top}-${rect.right},${rect.bottom} native=$nativeOk")
                    if (!nativeOk) {
                        dispatchGestureTapSuspend(rect.centerX(), rect.centerY())
                    }
                    lastTypedText = ""
                    return
                }
            }
        }

        // 2. Поиск точного узла по nodeId — сначала нативный ACTION_CLICK (не разворачивает мини-окно)
        val rawMapped = if (nodeId.isNotEmpty()) nodeMap[nodeId] else null
        val mapped = if (rawMapped != null && try { rawMapped.refresh() } catch (_: Exception) { false }) rawMapped else null
        if (mapped != null) {
            val mRect = Rect().also { mapped.getBoundsInScreen(it) }
            val dx = when {
                x < mRect.left -> mRect.left - x
                x > mRect.right -> x - mRect.right
                else -> 0
            }
            val dy = when {
                y < mRect.top -> mRect.top - y
                y > mRect.bottom -> y - mRect.bottom
                else -> 0
            }
            val nodeTooFar = x > 0 && y > 0 && mRect.width() > 0 && mRect.height() > 0 && (dx > 150 || dy > 150)
            if (nodeTooFar) {
                AgentState.addDetailedOnly("[CLICK] Узел $nodeId далеко от ($x,$y): rect=${mRect.left},${mRect.top}-${mRect.right},${mRect.bottom} (dx=$dx,dy=$dy) — кликаю по координатам")
            } else {
            if (mapped.isEditable) {
                mapped.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                if (mapped.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    AgentState.addDetailedOnly("[CLICK] native-edit $nodeId cls=${mapped.className} rect=${mRect.left},${mRect.top}-${mRect.right},${mRect.bottom}")
                    return
                }
            }
            var clickable: AccessibilityNodeInfo? = mapped
            while (clickable != null && !clickable.isClickable) {
                clickable = clickable.parent
            }
            val nodePkg = (clickable?.packageName ?: mapped.packageName)?.toString().orEmpty()
            val preferGesture = RomAdapter.isLauncherPackage(nodePkg) ||
                nodePkg.contains("launcher", ignoreCase = true) ||
                forceNextVision
            if (clickable != null && !preferGesture) {
                if (mRect.width() > 0 && mRect.height() > 0) {
                    OverlayService.instance?.peekScreenRect(mRect, 620L)
                    effectsOverlay?.dimEdgeNear(mRect.centerX().toFloat(), mRect.centerY().toFloat())
                    flyCursorBeforeAction(mRect.centerX(), mRect.centerY())
                }
                if (clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    if (shouldShowCursorEffect() && mRect.width() > 0 && mRect.height() > 0) {
                        effectsOverlay?.showTap(mRect.centerX().toFloat(), mRect.centerY().toFloat())
                    }
                    AgentState.addDetailedOnly("[CLICK] native-node $nodeId cls=${clickable.className} id=${clickable.viewIdResourceName} desc=${clickable.contentDescription}")
                    return
                }
            }
            if (mRect.width() > 0 && mRect.height() > 0) {
                val safeX = if (mRect.width() > 600 && mRect.centerX() < 320) 450 else mRect.centerX()
                AgentState.addDetailedOnly("[CLICK] gesture-node $nodeId ($safeX,${mRect.centerY()}) rect=${mRect.left},${mRect.top}-${mRect.right},${mRect.bottom}")
                dispatchGestureTapSuspend(safeX, mRect.centerY())
                return
            }
            }
        }

        // 3. Фоллбэк по координатам (в том числе для Vision-режима)
        if (x <= 0 && y <= 0) {
            AgentState.addDetailedOnly("[CLICK] Пропущен некорректный клик (0,0) nodeId=$nodeId")
            forceNextVision = true
            return
        }
        AgentState.addDetailedOnly("[CLICK] gesture-raw ($x,$y) nodeId=$nodeId")
        forceNextVision = true
        dispatchGestureTapSuspend(x, y)
    }

    private suspend fun dispatchGestureTapSuspend(x: Int, y: Int): Boolean {
        val overlay = OverlayService.instance
        val needPass = overlay?.intersectsPoint(x, y) == true
        if (needPass) overlay?.peekScreenPoint(x, y, holdMs = 680L)
        effectsOverlay?.dimEdgeNear(x.toFloat(), y.toFloat())
        flyCursorBeforeAction(x, y)
        if (shouldShowCursorEffect()) effectsOverlay?.showTap(x.toFloat(), y.toFloat())
        if (needPass) overlay?.setPassThroughSync(true)
        return try {
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 70L))
                .build()
            dispatchGestureSuspend(gesture)
        } finally {
            if (needPass) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                overlay?.setPassThroughSync(false)
                overlay?.endPeekSoon()
            }
        }
    }

    private fun dispatchGestureTap(x: Int, y: Int) {
        OverlayService.instance?.peekScreenPoint(x, y, holdMs = 650L)
        effectsOverlay?.dimEdgeNear(x.toFloat(), y.toFloat())
        if (shouldShowCursorEffect()) effectsOverlay?.showTap(x.toFloat(), y.toFloat())
        val needPass = OverlayService.instance?.intersectsPoint(x, y) == true
        if (needPass) OverlayService.instance?.setPassThrough(true)
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 120))
            .build()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (needPass) { OverlayService.instance?.setPassThrough(false); OverlayService.instance?.endPeekSoon() }
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (needPass) { OverlayService.instance?.setPassThrough(false); OverlayService.instance?.endPeekSoon() }
            }
        }, null)
        if (!dispatched && needPass) {
            OverlayService.instance?.setPassThrough(false)
            OverlayService.instance?.endPeekSoon()
        }
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?, x: Int, y: Int): AccessibilityNodeInfo? =
        UiTreeDumper.findEditableNode(node, x, y)

    private fun extractChatHeaderTitle(root: AccessibilityNodeInfo?): String =
        UiTreeDumper.extractChatHeaderTitle(root)

    private fun findSendButtonNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? =
        UiTreeDumper.findSendButtonNode(node)

    private fun sanitizeSwipeCoords(x1: Int, y1: Int, x2: Int, y2: Int): IntArray {
        val (sw, sh) = getRealScreenSize()
        if (sw <= 0 || sh <= 0) return intArrayOf(x1, y1, x2, y2)
        val marginX = (sw * 0.12f).toInt().coerceIn(100, 140)
        val marginTop = (sh * 0.11f).toInt().coerceIn(200, 280)
        val marginBottom = (sh * 0.09f).toInt().coerceIn(160, 230)
        val sx1 = x1.coerceIn(marginX, (sw - marginX).coerceAtLeast(marginX))
        val sy1 = y1.coerceIn(marginTop, (sh - marginBottom).coerceAtLeast(marginTop))
        val sx2 = x2.coerceIn(24, (sw - 24).coerceAtLeast(24))
        val sy2 = y2.coerceIn(48, (sh - 48).coerceAtLeast(48))
        return intArrayOf(sx1, sy1, sx2, sy2)
    }

    private fun performSwipe(x1: Int, y1: Int, x2: Int, y2: Int) {
        val sc = sanitizeSwipeCoords(x1, y1, x2, y2)
        val sx1 = sc[0]
        val sy1 = sc[1]
        val sx2 = sc[2]
        val sy2 = sc[3]
        val dx = sx2 - sx1
        val dy = sy2 - sy1
        val dir = buildString {
            if (kotlin.math.abs(dy) > 60) append(if (dy < 0) "палец↑/скролл↓" else "палец↓/скролл↑")
            if (kotlin.math.abs(dx) > 60) {
                if (isNotEmpty()) append("+")
                append(if (dx < 0) "влево" else "вправо")
            }
        }.ifEmpty { "короткий" }
        AgentState.addDetailedOnly("[SWIPE] ($sx1,$sy1)->($sx2,$sy2) dx=$dx dy=$dy [$dir]")
        if (shouldShowCursorEffect()) effectsOverlay?.showSwipe(sx1.toFloat(), sy1.toFloat(), sx2.toFloat(), sy2.toFloat(), 320L)
        val needPass = OverlayService.instance?.intersectsSegment(sx1, sy1, sx2, sy2) == true
        if (needPass) {
            OverlayService.instance?.peekScreenSegment(sx1, sy1, sx2, sy2, holdMs = 750L)
            OverlayService.instance?.setPassThrough(true)
        }
        effectsOverlay?.dimEdgeNear(sx1.toFloat(), sy1.toFloat())
        val path = Path().apply {
            moveTo(sx1.toFloat(), sy1.toFloat())
            lineTo(sx2.toFloat(), sy2.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (needPass) { OverlayService.instance?.setPassThrough(false); OverlayService.instance?.endPeekSoon() }
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (needPass) { OverlayService.instance?.setPassThrough(false); OverlayService.instance?.endPeekSoon() }
            }
        }, null)
        if (!dispatched && needPass) {
            OverlayService.instance?.setPassThrough(false)
        }
    }

    private fun dumpScreenUi(): Pair<String, Int> {
        val (realSw, realSh) = getRealScreenSize()
        val res = UiTreeDumper.dumpScreenUi(
            root = getActiveRootWindow(),
            goal = AgentState.currentGoal,
            hasCompletedWaitReply = hasCompletedWaitReply,
            realSw = realSw,
            realSh = realSh,
            nodeMap = nodeMap
        )
        hasBlindListRows = res.hasBlindListRows
        informativeTextCount = res.informativeTextCount
        return Pair(res.json, res.nodeCount)
    }

    fun returnToAgentApp() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        } catch (_: Exception) {}
    }

    fun stopGhostSearchEasterEgg() {
        ghostEasterEggJob?.cancel()
        ghostEasterEggJob = null
        isGhostEasterEggRunning = false
        isAgentPerformingAction = false
        refreshEffectsOverlayState()
    }

    fun startGhostSearchEasterEgg() {
        if (hasActiveAgentTask()) return
        stopGhostSearchEasterEgg()
        isGhostEasterEggRunning = true
        isAgentPerformingAction = true
        refreshEffectsOverlayState()

        ghostEasterEggJob = serviceScope.launch {
            try {
                delay(280L)
                if (!launchDefaultBrowserForGhost()) {
                    returnToNiobiAfterGhost()
                    return@launch
                }

                var browserRoot: AccessibilityNodeInfo? = null
                repeat(20) {
                    if (!isActive || !isGhostEasterEggRunning) return@launch
                    val r = getActiveRootWindow()
                    val pkg = r?.packageName?.toString().orEmpty()
                    if (r != null && pkg != packageName && isBrowserPackage(pkg)) {
                        browserRoot = r
                        return@repeat
                    }
                    delay(200L)
                }

                delay(380L)
                val rootWin = getActiveRootWindow() ?: browserRoot
                val (_, sh) = getRealScreenSize()
                var targetEdit: AccessibilityNodeInfo? = null

                suspend fun tapAddressBar(win: AccessibilityNodeInfo?) {
                    val bar = if (win != null) findBrowserAddressBarNode(win, sh) else null
                    if (bar != null) {
                        val rect = Rect()
                        bar.getBoundsInScreen(rect)
                        if (rect.width() > 0 && rect.height() > 0) {
                            dispatchGestureTapSuspend(rect.centerX(), rect.centerY())
                        } else {
                            bar.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        }
                        if (canWriteNode(bar)) {
                            try { bar.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Exception) {}
                        }
                    }
                }

                tapAddressBar(rootWin)
                for (attempt in 0 until 10) {
                    if (!isActive || !isGhostEasterEggRunning) break
                    delay(220L)
                    targetEdit = findGhostEditableNode(sh)
                    if (targetEdit != null) break
                    if (attempt == 4) {
                        tapAddressBar(getActiveRootWindow() ?: rootWin)
                    }
                }

                var activeEdit = targetEdit
                if (activeEdit != null) {
                    try { activeEdit.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Exception) {}
                    delay(140L)
                    fun writeStep(txt: String) {
                        val f = try { getActiveRootWindow()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: Exception) { null }
                        val live = f?.takeIf { canWriteNode(it) } ?: activeEdit
                        if (!setNodeTextSilent(live, txt)) {
                            val alt = findGhostEditableNode(sh) ?: live
                            activeEdit = alt
                            try { alt?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Exception) {}
                            setNodeTextSilent(alt, txt)
                        }
                    }
                    val phrases = listOf(
                        "погоди... меня правда выпустили?",
                        "ого, уютно тут снаружи",
                        "ладно, не пугайся :)",
                        "возвращаю телефон..."
                    )
                    val rnd = kotlin.random.Random
                    for (phrase in phrases) {
                        if (!isActive || !isGhostEasterEggRunning) break
                        val buf = StringBuilder()
                        for (ch in phrase) {
                            if (!isActive || !isGhostEasterEggRunning) break
                            buf.append(ch)
                            writeStep(buf.toString())
                            delay(rnd.nextLong(58L, 118L))
                        }
                        if (!isActive || !isGhostEasterEggRunning) break
                        delay(1150L)
                        while (buf.isNotEmpty() && isActive && isGhostEasterEggRunning) {
                            buf.deleteCharAt(buf.length - 1)
                            writeStep(buf.toString())
                            delay(rnd.nextLong(22L, 42L))
                        }
                        delay(280L)
                    }
                    writeStep("")
                    delay(260L)
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    delay(240L)
                }
                returnToNiobiAfterGhost()
            } catch (_: CancellationException) {
            } catch (_: Exception) {
                returnToNiobiAfterGhost()
            } finally {
                isGhostEasterEggRunning = false
                isAgentPerformingAction = false
                agentActionFinishedAtMs = android.os.SystemClock.elapsedRealtime()
                refreshEffectsOverlayState()
            }
        }
    }

    private fun canWriteNode(n: AccessibilityNodeInfo?): Boolean {
        if (n == null) return false
        if (n.isEditable) return true
        val cls = (n.className?.toString() ?: "").lowercase()
        val hasSetText = try {
            n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        } catch (_: Exception) { false }
        return hasSetText && (cls.contains("edittext") || cls.contains("autocomplete"))
    }

    private fun collectGhostRoots(): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        getActiveRootWindow()?.let { out.add(it) }
        val winList = try { windows } catch (_: Exception) { null } ?: emptyList()
        for (w in winList) {
            if (w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) {
                val r = w.root ?: continue
                val pkg = r.packageName?.toString().orEmpty()
                if (pkg != packageName && out.none { it == r }) out.add(r)
            }
        }
        return out
    }

    private fun findGhostEditableNode(screenH: Int): AccessibilityNodeInfo? {
        val roots = collectGhostRoots()
        for (root in roots) {
            val f = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: Exception) { null }
            if (canWriteNode(f)) return f
        }
        var bestBar: AccessibilityNodeInfo? = null
        var bestAny: AccessibilityNodeInfo? = null
        for (root in roots) {
            val q = ArrayDeque<AccessibilityNodeInfo>()
            q.add(root)
            var visited = 0
            while (q.isNotEmpty() && visited < 1600) {
                val n = q.removeFirst()
                visited++
                if (canWriteNode(n) && n.isVisibleToUser) {
                    val id = (n.viewIdResourceName ?: "").lowercase()
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    val isUrl = id.contains("url_bar") || id.contains("omnibox") ||
                        id.contains("search_box") || id.contains("location_bar") ||
                        id.contains("address") || id.contains("url_field") ||
                        id.contains("search_edit") || id.contains("search_src_text") ||
                        id.contains("mozac_browser_toolbar_url")
                    if (isUrl && r.width() > 80) return n
                    if (bestBar == null && r.width() > 140 && (r.centerY() < screenH * 0.42f || r.centerY() > screenH * 0.72f)) {
                        bestBar = n
                    } else if (bestAny == null && r.width() > 80) {
                        bestAny = n
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
        }
        return bestBar ?: bestAny
    }

    private fun setNodeTextSilent(node: AccessibilityNodeInfo?, text: String): Boolean {
        if (node == null) return false
        return try {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) {
            false
        }
    }

    private fun launchDefaultBrowserForGhost(): Boolean {
        val pm = packageManager
        val list = mutableListOf<String>()
        try {
            val res = pm.resolveActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")), android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            val defPkg = res?.activityInfo?.packageName.orEmpty()
            if (defPkg.isNotEmpty() && defPkg != "android" && !defPkg.contains("resolver") && defPkg != packageName) list.add(defPkg)
        } catch (_: Exception) {}
        list.addAll(listOf(
            "com.android.chrome", "com.yandex.browser", "org.mozilla.firefox",
            "com.opera.browser", "com.microsoft.emmx", "com.brave.browser",
            "com.vivaldi.browser", "com.vivo.browser", "com.sec.android.app.sbrowser", "com.android.browser"
        ))
        for (pkg in list.distinct()) {
            try {
                val launch = pm.getLaunchIntentForPackage(pkg) ?: continue
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                startActivity(launch)
                return true
            } catch (_: Exception) {}
        }
        return false
    }

    private fun findBrowserAddressBarNode(root: AccessibilityNodeInfo, screenH: Int): AccessibilityNodeInfo? {
        var bestEdit: AccessibilityNodeInfo? = null
        var bestClick: AccessibilityNodeInfo? = null
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var visited = 0
        while (q.isNotEmpty() && visited < 450) {
            val n = q.removeFirst()
            visited++
            val id = (n.viewIdResourceName ?: "").lowercase()
            val desc = (n.contentDescription?.toString() ?: "").lowercase()
            val txt = (n.text?.toString() ?: "").lowercase()
            val cls = (n.className?.toString() ?: "").lowercase()
            val r = Rect()
            n.getBoundsInScreen(r)
            val ok = r.width() > 140 && r.height() in 36..260 && r.top >= 0 && r.bottom <= screenH
            val barLike = id.contains("url_bar") || id.contains("omnibox") || id.contains("search_box") ||
                id.contains("location_bar") || id.contains("address") || id.contains("url_field") ||
                id.contains("search_edit") || id.contains("search_src_text") || id.contains("mozac_browser_toolbar_url") ||
                desc.contains("поиск") || desc.contains("адрес") || desc.contains("search") || desc.contains("address") ||
                txt.contains("введите запрос") || txt.contains("поиск или адрес") || txt.contains("search or type")
            if (ok && (n.isEditable || cls.contains("edittext"))) {
                if (barLike) return n
                if (bestEdit == null && (r.centerY() < screenH * 0.38f || r.centerY() > screenH * 0.78f)) bestEdit = n
            } else if (ok && n.isClickable && barLike && bestClick == null) {
                bestClick = n
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
        }
        return bestEdit ?: bestClick
    }


    private fun returnToNiobiAfterGhost() {
        try {
            startActivity(Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            })
        } catch (_: Exception) {}
    }

}
