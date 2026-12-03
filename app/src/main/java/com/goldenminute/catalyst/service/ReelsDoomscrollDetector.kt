package com.goldenminute.catalyst.service

/**
 * Pure-Kotlin state machine governing Instagram Reels doomscrolling detection,
 * threshold gating (continuous swipes + time), per-video intentional suppression,
 * and post-acknowledgment grace periods.
 */
class ReelsDoomscrollDetector(
    private val isSameReelFn: (String, String) -> Boolean,
    val initialMinTimeMs: Long = DEFAULT_INITIAL_MIN_TIME_MS,
    val initialMinSwipes: Int = DEFAULT_INITIAL_MIN_SWIPES,
    val postIntentionalMinTimeMs: Long = DEFAULT_POST_INTENTIONAL_MIN_TIME_MS,
    val postIntentionalMinSwipes: Int = DEFAULT_POST_INTENTIONAL_MIN_SWIPES,
    val postDoomscrollGraceMs: Long = DEFAULT_POST_DOOMSCROLL_GRACE_MS,
    val postDoomscrollMinSwipes: Int = DEFAULT_POST_DOOMSCROLL_MIN_SWIPES,
    val postDismissGraceMs: Long = DEFAULT_POST_DISMISS_GRACE_MS,
    val postDismissMinSwipes: Int = DEFAULT_POST_DISMISS_MIN_SWIPES
) {
    companion object {
        const val DEFAULT_INITIAL_MIN_TIME_MS = 45_000L
        const val DEFAULT_INITIAL_MIN_SWIPES = 3
        const val DEFAULT_POST_INTENTIONAL_MIN_TIME_MS = 30_000L
        const val DEFAULT_POST_INTENTIONAL_MIN_SWIPES = 2
        const val DEFAULT_POST_DOOMSCROLL_GRACE_MS = 60_000L
        const val DEFAULT_POST_DOOMSCROLL_MIN_SWIPES = 2
        const val DEFAULT_POST_DISMISS_GRACE_MS = 15_000L
        const val DEFAULT_POST_DISMISS_MIN_SWIPES = 1
        private const val MAX_REEL_HISTORY = 100
    }

    enum class Phase {
        IDLE,
        INITIAL,
        POST_INTENTIONAL,
        POST_DOOMSCROLL,
        POST_DISMISS
    }

    data class EvaluationResult(
        val shouldTrigger: Boolean,
        val reason: String
    )

    var inReelsSession: Boolean = false
        private set

    var sessionStartTimeMs: Long = 0L
        private set

    var phaseStartTimeMs: Long = 0L
        private set

    var phase: Phase = Phase.IDLE
        private set

    var totalReelsSwipes: Long = 0L
        private set

    var swipesInCurrentPhase: Int = 0
        private set

    var currentReelSignature: String = ""
        private set

    // Single-video intentional lock
    var intentionalLockActive: Boolean = false
        private set

    var intentionalLockedReelSignature: String = ""
        private set

    var intentionalLockCounter: Long = 0L
        private set

    // Last alerted state (prevents duplicate alerts on the exact same video)
    var lastAlertedCounter: Long = -1L
        private set

    var lastAlertedSignature: String = ""
        private set

    // Post-dialog grace timestamps
    var graceUntilMs: Long = 0L
        private set

    private var acknowledgedInCurrentDialog: Boolean = false

    val shownReelSignatures: MutableSet<String> = java.util.Collections.synchronizedSet(LinkedHashSet())
    val inspiredReelSignatures: MutableSet<String> = java.util.Collections.synchronizedSet(LinkedHashSet())

    @Synchronized
    fun onEnterReels(nowMs: Long, initialReelSig: String = "") {
        if (!inReelsSession) {
            inReelsSession = true
            sessionStartTimeMs = nowMs
            phaseStartTimeMs = nowMs
            phase = Phase.INITIAL
            totalReelsSwipes = 0L
            swipesInCurrentPhase = 0
            graceUntilMs = 0L
            acknowledgedInCurrentDialog = false
        }
        if (initialReelSig.isNotEmpty()) {
            currentReelSignature = initialReelSig
        }
    }

    @Synchronized
    fun onLeaveReels() {
        inReelsSession = false
        sessionStartTimeMs = 0L
        phaseStartTimeMs = 0L
        phase = Phase.IDLE
        totalReelsSwipes = 0L
        swipesInCurrentPhase = 0
        currentReelSignature = ""
        intentionalLockActive = false
        intentionalLockedReelSignature = ""
        intentionalLockCounter = 0L
        lastAlertedCounter = -1L
        lastAlertedSignature = ""
        graceUntilMs = 0L
        acknowledgedInCurrentDialog = false
    }

    @Synchronized
    fun clearAllSessionHistory() {
        onLeaveReels()
        shownReelSignatures.clear()
        inspiredReelSignatures.clear()
    }

    @Synchronized
    fun updateLiveReelSignature(sig: String) {
        if (sig.isNotEmpty()) {
            currentReelSignature = sig
        }
    }

    @Synchronized
    fun onReelSwiped(nowMs: Long, newReelSig: String = "") {
        if (!inReelsSession) {
            onEnterReels(nowMs, newReelSig)
            return
        }

        // If locked onto an intentional video and the live signature still matches it,
        // ignore spurious bounce/micro-scroll events.
        if (intentionalLockActive &&
            newReelSig.isNotEmpty() &&
            intentionalLockedReelSignature.isNotEmpty() &&
            isSameReelFn(newReelSig, intentionalLockedReelSignature)
        ) {
            return
        }

        totalReelsSwipes++

        if (intentionalLockActive) {
            // User swiped past the video marked "I'm Being Intentional":
            // clear the single-video lock and start a fresh post-intentional window.
            intentionalLockActive = false
            intentionalLockedReelSignature = ""
            phase = Phase.POST_INTENTIONAL
            phaseStartTimeMs = nowMs
            swipesInCurrentPhase = 1
        } else {
            swipesInCurrentPhase++
        }

        if (newReelSig.isNotEmpty()) {
            currentReelSignature = newReelSig
        }
    }

    /**
     * Fast pre-check before scheduling the post-swipe settle delay.
     * Note: If intentionalLockActive is true, we allow scheduling so the post-settle
     * check can inspect the new reel's live signature and unlock if the user moved on.
     */
    @Synchronized
    fun shouldSchedulePostSwipeEvaluation(nowMs: Long): Boolean {
        if (!inReelsSession) return false
        if (intentionalLockActive) {
            // Only evaluate if a swipe past the locked counter occurred
            return totalReelsSwipes > intentionalLockCounter
        }
        return when (phase) {
            Phase.IDLE -> false
            Phase.INITIAL -> {
                val elapsed = nowMs - phaseStartTimeMs
                swipesInCurrentPhase >= initialMinSwipes && elapsed >= initialMinTimeMs
            }
            Phase.POST_INTENTIONAL -> {
                val elapsed = nowMs - phaseStartTimeMs
                swipesInCurrentPhase >= postIntentionalMinSwipes && elapsed >= postIntentionalMinTimeMs
            }
            Phase.POST_DOOMSCROLL -> {
                nowMs >= graceUntilMs && swipesInCurrentPhase >= postDoomscrollMinSwipes
            }
            Phase.POST_DISMISS -> {
                nowMs >= graceUntilMs && swipesInCurrentPhase >= postDismissMinSwipes
            }
        }
    }

    @Synchronized
    fun evaluateAlertTrigger(nowMs: Long, liveReelSig: String = ""): EvaluationResult {
        if (!inReelsSession) {
            return EvaluationResult(false, "Not in Reels session")
        }

        val resolvedSig = liveReelSig.ifEmpty { currentReelSignature }

        // 1. Single-video intentional lock check
        if (intentionalLockActive) {
            val hasSwipedPast = totalReelsSwipes > intentionalLockCounter
            val matchesIntentional = resolvedSig.isNotEmpty() &&
                intentionalLockedReelSignature.isNotEmpty() &&
                isSameReelFn(resolvedSig, intentionalLockedReelSignature)

            if (!hasSwipedPast || matchesIntentional) {
                return EvaluationResult(
                    false,
                    "Still on intentional video (swipedPast=$hasSwipedPast, matches=$matchesIntentional)"
                )
            }

            // Swiped past to a genuinely different video: unlock & enter post-intentional phase
            intentionalLockActive = false
            intentionalLockedReelSignature = ""
            phase = Phase.POST_INTENTIONAL
            phaseStartTimeMs = nowMs
            swipesInCurrentPhase = 1
            return EvaluationResult(false, "Unlocked from intentional video; starting fresh scroll check")
        }

        // 2. Skip any video previously marked intentional in this visit
        if (resolvedSig.isNotEmpty() && inspiredReelSignatures.any { isSameReelFn(it, resolvedSig) }) {
            return EvaluationResult(false, "Reel was previously marked intentional")
        }

        // 3. Prevent duplicate alert on the exact same video
        if (lastAlertedCounter > 0L && totalReelsSwipes == lastAlertedCounter) {
            return EvaluationResult(false, "Already alerted at scroll counter $totalReelsSwipes")
        }
        if (resolvedSig.isNotEmpty() && !resolvedSig.startsWith("reel_")) {
            if (lastAlertedSignature.isNotEmpty() && isSameReelFn(resolvedSig, lastAlertedSignature)) {
                return EvaluationResult(false, "Already alerted for matching reel signature")
            }
            if (shownReelSignatures.any { isSameReelFn(it, resolvedSig) }) {
                return EvaluationResult(false, "Reel already shown previously")
            }
        }

        // 4. Enforce phase thresholds (continuous scrolling + time / grace period)
        val elapsedInPhase = (nowMs - phaseStartTimeMs).coerceAtLeast(0L)
        return when (phase) {
            Phase.IDLE -> EvaluationResult(false, "Idle phase")
            Phase.INITIAL -> {
                if (swipesInCurrentPhase < initialMinSwipes) {
                    EvaluationResult(false, "Need more swipes ($swipesInCurrentPhase/$initialMinSwipes)")
                } else if (elapsedInPhase < initialMinTimeMs) {
                    EvaluationResult(false, "Need more Reels time (${elapsedInPhase}ms/${initialMinTimeMs}ms)")
                } else {
                    EvaluationResult(true, "Initial continuous scroll & time threshold reached")
                }
            }
            Phase.POST_INTENTIONAL -> {
                if (swipesInCurrentPhase < postIntentionalMinSwipes) {
                    EvaluationResult(false, "Post-intentional swipes ($swipesInCurrentPhase/$postIntentionalMinSwipes)")
                } else if (elapsedInPhase < postIntentionalMinTimeMs) {
                    EvaluationResult(false, "Post-intentional time (${elapsedInPhase}ms/${postIntentionalMinTimeMs}ms)")
                } else {
                    EvaluationResult(true, "Resumed continuous scrolling after intentional video")
                }
            }
            Phase.POST_DOOMSCROLL -> {
                if (nowMs < graceUntilMs) {
                    EvaluationResult(false, "In post-doomscroll grace period (${graceUntilMs - nowMs}ms left)")
                } else if (swipesInCurrentPhase < postDoomscrollMinSwipes) {
                    EvaluationResult(false, "Need continued swipes after grace ($swipesInCurrentPhase/$postDoomscrollMinSwipes)")
                } else {
                    EvaluationResult(true, "Continued scrolling past post-doomscroll grace period")
                }
            }
            Phase.POST_DISMISS -> {
                if (nowMs < graceUntilMs) {
                    EvaluationResult(false, "In post-dismiss grace period (${graceUntilMs - nowMs}ms left)")
                } else if (swipesInCurrentPhase < postDismissMinSwipes) {
                    EvaluationResult(false, "Need swipe after dismiss ($swipesInCurrentPhase/$postDismissMinSwipes)")
                } else {
                    EvaluationResult(true, "Continued scrolling after dialog dismissal")
                }
            }
        }
    }

    @Synchronized
    fun onAlertTriggered(reelSig: String) {
        lastAlertedCounter = totalReelsSwipes
        if (reelSig.isNotEmpty()) {
            lastAlertedSignature = reelSig
            currentReelSignature = reelSig
            if (!reelSig.startsWith("reel_")) {
                addBounded(shownReelSignatures, reelSig)
            }
        }
        acknowledgedInCurrentDialog = false
    }

    @Synchronized
    fun onIntentionalSelected(reelSig: String = "") {
        val targetSig = reelSig.ifEmpty { currentReelSignature.ifEmpty { lastAlertedSignature } }
        intentionalLockActive = true
        intentionalLockedReelSignature = targetSig
        intentionalLockCounter = totalReelsSwipes
        acknowledgedInCurrentDialog = false
        graceUntilMs = 0L

        if (targetSig.isNotEmpty() && !targetSig.startsWith("reel_")) {
            addBounded(inspiredReelSignatures, targetSig)
            addBounded(shownReelSignatures, targetSig)
        }
    }

    @Synchronized
    fun onDoomscrollingAcknowledged() {
        acknowledgedInCurrentDialog = true
    }

    @Synchronized
    fun onDialogDismissed(nowMs: Long) {
        if (intentionalLockActive) {
            // Single-video intentional lock already armed; keep it active until user swipes away
            acknowledgedInCurrentDialog = false
            return
        }

        if (acknowledgedInCurrentDialog) {
            phase = Phase.POST_DOOMSCROLL
            graceUntilMs = nowMs + postDoomscrollGraceMs
        } else {
            phase = Phase.POST_DISMISS
            graceUntilMs = nowMs + postDismissGraceMs
        }
        phaseStartTimeMs = nowMs
        swipesInCurrentPhase = 0
        acknowledgedInCurrentDialog = false
    }

    @Synchronized
    fun getElapsedReelsSessionMs(nowMs: Long): Long {
        if (!inReelsSession || sessionStartTimeMs <= 0L) return 0L
        return (nowMs - sessionStartTimeMs).coerceAtLeast(0L)
    }

    private fun addBounded(set: MutableSet<String>, value: String) {
        if (value.isEmpty()) return
        set.add(value)
        if (set.size > MAX_REEL_HISTORY) {
            val iter = set.iterator()
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
    }
}
