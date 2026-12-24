package com.boogie.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicBoolean

enum class AgentSessionPhase {
    IDLE,
    RUNNING,
    PAUSED,
    AWAITING_APPROVAL,
    WAITING_FOR_REPLY,
    STOPPED
}

/**
 * Единая стейт-машина и потокобезопасное состояние жизненного цикла задачи UI-агента.
 * Убирает рассинхрон и гонки флагов между AgentAccessibilityService, OverlayService и MainActivity.
 */
class AgentSession {

    @Volatile var phase: AgentSessionPhase = AgentSessionPhase.IDLE
        private set

    var lastTypedText: String = ""
    var lastTypedTargetY: Int = 0
    var hasSentMessageInTask: Boolean = false
    var blockedPrematureDoneCount: Int = 0
    var lastActionSig: String = ""
    var repeatCount: Int = 0

    var hasBlindListRows: Boolean = false
    var informativeTextCount: Int = 0
    var currentIncomingReply: String = ""
    var hasCompletedWaitReply: Boolean = false
    var agentTargetPackage: String = ""

    @Volatile var goalEditedWhilePaused: Boolean = false
    @Volatile var apiCanceledByPause: Boolean = false
    @Volatile var activeApiJob: Job? = null
    @Volatile var activeApiPauseCancelFlag: AtomicBoolean? = null
    @Volatile var forceNextVision: Boolean = false
    @Volatile var prevStepUiJson: String = ""

    var prevVisualSamples: VisualSampleGrid? = null
    var lastCapturedVisualSamples: VisualSampleGrid? = null
    var visualNoiseFloor: Float = 0f
    var lastVisualDiffPkg: String = ""
    var lastActionTargetX: Int = -1
    var lastActionTargetY: Int = -1
    val recentFailedCoords = LinkedHashSet<String>()
    var consecutiveNoEffectSteps: Int = 0
    var consecutiveGameWaits: Int = 0
    var lastBatchSig: String = ""
    var batchRepeatCount: Int = 0
    var lastExecutedSummary: String = ""
    var lastStepFeedback: String = ""
    var lastStepWasPassiveWait: Boolean = false
    var lastStepWasBlocked: Boolean = false
    var sameUiStreak: Int = 0
    var openedNotificationsInGoal: Boolean = false
    var totalApiRequestsInTask: Int = 0

    @Volatile var lastScreenDumpMs: Long = 0L
    @Volatile var waitUserSkipRequested: Boolean = false
    @Volatile var actionAlreadyWaitedUi: Boolean = false
    @Volatile var uiUpdateSignal: CompletableDeferred<Unit>? = null

    fun transitionTo(next: AgentSessionPhase) {
        phase = next
    }

    fun beginNewTask(incomingReply: String?) {
        currentIncomingReply = incomingReply ?: ""
        hasCompletedWaitReply = !incomingReply.isNullOrBlank()
        if (incomingReply == null) {
            hasSentMessageInTask = false
            blockedPrematureDoneCount = 0
            lastTypedText = ""
            lastTypedTargetY = 0
            agentTargetPackage = ""
            totalApiRequestsInTask = 0
            waitUserSkipRequested = false
            goalEditedWhilePaused = false
            apiCanceledByPause = false
            forceNextVision = false
            prevStepUiJson = ""
            prevVisualSamples = null
            lastCapturedVisualSamples = null
            visualNoiseFloor = 0f
            lastVisualDiffPkg = ""
            lastActionTargetX = -1
            lastActionTargetY = -1
            recentFailedCoords.clear()
            consecutiveNoEffectSteps = 0
            consecutiveGameWaits = 0
            lastBatchSig = ""
            batchRepeatCount = 0
            lastExecutedSummary = ""
            lastStepFeedback = ""
            lastStepWasPassiveWait = false
            lastStepWasBlocked = false
            sameUiStreak = 0
            openedNotificationsInGoal = false
            lastScreenDumpMs = 0L
        }
        phase = AgentSessionPhase.RUNNING
    }

    fun resetLoopCounters() {
        lastActionSig = ""
        repeatCount = 0
        lastBatchSig = ""
        batchRepeatCount = 0
        consecutiveNoEffectSteps = 0
        consecutiveGameWaits = 0
        lastStepFeedback = ""
        lastStepWasPassiveWait = false
        lastStepWasBlocked = false
        sameUiStreak = 0
        prevVisualSamples = null
        lastCapturedVisualSamples = null
        apiCanceledByPause = false
        visualNoiseFloor = 0f
        lastVisualDiffPkg = ""
        lastActionTargetX = -1
        lastActionTargetY = -1
        recentFailedCoords.clear()
    }

    fun onGoalEditedWhilePaused() {
        blockedPrematureDoneCount = 0
        lastActionSig = ""
        repeatCount = 0
        goalEditedWhilePaused = true
        lastTypedText = ""
        forceNextVision = true
        consecutiveNoEffectSteps = 0
        consecutiveGameWaits = 0
        lastBatchSig = ""
        batchRepeatCount = 0
        lastStepFeedback = ""
        lastStepWasPassiveWait = false
        lastStepWasBlocked = false
        sameUiStreak = 0
        waitUserSkipRequested = true
    }

    fun onPackageChanged(activePkg: String) {
        if (activePkg == lastVisualDiffPkg) return
        lastVisualDiffPkg = activePkg
        prevVisualSamples = null
        visualNoiseFloor = 0f
        recentFailedCoords.clear()
        blockedPrematureDoneCount = 0
        consecutiveGameWaits = 0
    }

    fun recordFailedCoord(x: Int, y: Int) {
        if (x < 0 || y < 0) return
        if (recentFailedCoords.size >= 6) {
            recentFailedCoords.iterator().let { it.next(); it.remove() }
        }
        recentFailedCoords.add("($x,$y)")
    }

    fun markPaused() {
        phase = AgentSessionPhase.PAUSED
    }

    fun markResumed() {
        phase = AgentSessionPhase.RUNNING
    }

    fun markAwaitingApproval() {
        phase = AgentSessionPhase.AWAITING_APPROVAL
    }

    fun markWaitingForReply() {
        phase = AgentSessionPhase.WAITING_FOR_REPLY
    }

    fun markStopped() {
        phase = AgentSessionPhase.STOPPED
        uiUpdateSignal?.complete(Unit)
        uiUpdateSignal = null
        activeApiPauseCancelFlag = null
        activeApiJob = null
    }
}
