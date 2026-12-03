package com.goldenminute.catalyst

import com.goldenminute.catalyst.service.ReelsDoomscrollDetector
import com.goldenminute.catalyst.service.SmartTrackerService
import org.junit.Assert.*
import org.junit.Test

class ReelsDoomscrollDetectorTest {

    private fun newDetector(): ReelsDoomscrollDetector {
        return ReelsDoomscrollDetector(isSameReelFn = SmartTrackerService::isSameReel)
    }

    @Test
    fun enteringReels_doesNotTriggerImmediately() {
        val detector = newDetector()
        val t0 = 1_000_000L
        detector.onEnterReels(t0, "author:@creator1|cool video")

        assertFalse(detector.shouldSchedulePostSwipeEvaluation(t0 + 500L))
        assertFalse(detector.evaluateAlertTrigger(t0 + 500L, "author:@creator1|cool video").shouldTrigger)
    }

    @Test
    fun rapidSwipesBeforeTimeThreshold_doNotTrigger() {
        val detector = newDetector()
        val t0 = 1_000_000L
        detector.onEnterReels(t0, "author:@c1|first")

        detector.onReelSwiped(t0 + 5_000L, "author:@c2|second")
        detector.onReelSwiped(t0 + 10_000L, "author:@c3|third")
        detector.onReelSwiped(t0 + 15_000L, "author:@c4|fourth")

        assertFalse(detector.shouldSchedulePostSwipeEvaluation(t0 + 15_500L))
        assertFalse(detector.evaluateAlertTrigger(t0 + 15_500L, "author:@c4|fourth").shouldTrigger)
    }

    @Test
    fun longWatchWithoutEnoughSwipes_doesNotTrigger() {
        val detector = newDetector()
        val t0 = 1_000_000L
        detector.onEnterReels(t0, "author:@c1|first")
        detector.onReelSwiped(t0 + 20_000L, "author:@c2|second")

        // 60 seconds passed, but only 1 swipe (below initialMinSwipes = 3)
        assertFalse(detector.shouldSchedulePostSwipeEvaluation(t0 + 60_000L))
        assertFalse(detector.evaluateAlertTrigger(t0 + 60_000L, "author:@c2|second").shouldTrigger)
    }

    @Test
    fun continuousScrollingAndTimeThreshold_triggersAlert() {
        val detector = newDetector()
        val t0 = 1_000_000L
        detector.onEnterReels(t0, "author:@c1|first")

        detector.onReelSwiped(t0 + 15_000L, "author:@c2|second")
        detector.onReelSwiped(t0 + 30_000L, "author:@c3|third")
        detector.onReelSwiped(t0 + 46_000L, "author:@c4|fourth")

        assertTrue(detector.shouldSchedulePostSwipeEvaluation(t0 + 46_500L))
        val eval = detector.evaluateAlertTrigger(t0 + 46_500L, "author:@c4|fourth")
        assertTrue(eval.shouldTrigger)
    }

    @Test
    fun intentionalChoice_suppressesOnlyCurrentVideoAndResumesAfterSwiping() {
        val detector = newDetector()
        val t0 = 1_000_000L
        detector.onEnterReels(t0, "author:@c1|first")
        detector.onReelSwiped(t0 + 15_000L, "author:@c2|second")
        detector.onReelSwiped(t0 + 30_000L, "author:@c3|third")
        detector.onReelSwiped(t0 + 46_000L, "author:@c4|fourth")

        assertTrue(detector.evaluateAlertTrigger(t0 + 46_500L, "author:@c4|fourth").shouldTrigger)
        detector.onAlertTriggered("author:@c4|fourth")
        detector.onIntentionalSelected("author:@c4|fourth")
        detector.onDialogDismissed(t0 + 48_000L)

        // Staying on the same video never re-triggers (even after a long time)
        assertFalse(detector.shouldSchedulePostSwipeEvaluation(t0 + 120_000L))
        assertFalse(detector.evaluateAlertTrigger(t0 + 120_000L, "author:@c4|fourth").shouldTrigger)

        // Swiping past the intentional video unlocks, resets post-intentional window,
        // and does NOT fire immediately on the very next swipe
        detector.onReelSwiped(t0 + 60_000L, "author:@c5|fifth")
        assertFalse(detector.evaluateAlertTrigger(t0 + 60_500L, "author:@c5|fifth").shouldTrigger)

        // Scrolling back to the previously marked intentional video stays suppressed
        assertFalse(detector.evaluateAlertTrigger(t0 + 95_000L, "author:@c4|fourth").shouldTrigger)

        // Continuing to scroll new videos past the post-intentional threshold triggers again
        // (no 15-minute cooldown blocking it!)
        detector.onReelSwiped(t0 + 92_000L, "author:@c6|sixth")
        assertTrue(detector.shouldSchedulePostSwipeEvaluation(t0 + 92_500L))
        assertTrue(detector.evaluateAlertTrigger(t0 + 92_500L, "author:@c6|sixth").shouldTrigger)
    }

    @Test
    fun doomscrollingAcknowledged_appliesGracePeriodThenReAlertsOnContinuedScrolling() {
        val detector = newDetector()
        val t0 = 1_000_000L
        detector.onEnterReels(t0, "author:@c1|first")
        detector.onReelSwiped(t0 + 15_000L, "author:@c2|second")
        detector.onReelSwiped(t0 + 30_000L, "author:@c3|third")
        detector.onReelSwiped(t0 + 46_000L, "author:@c4|fourth")

        assertTrue(detector.evaluateAlertTrigger(t0 + 46_500L, "author:@c4|fourth").shouldTrigger)
        detector.onAlertTriggered("author:@c4|fourth")
        detector.onDoomscrollingAcknowledged()
        val dismissTime = t0 + 50_000L
        detector.onDialogDismissed(dismissTime)

        // Immediate swipe during grace period must NOT trigger
        detector.onReelSwiped(dismissTime + 5_000L, "author:@c5|fifth")
        detector.onReelSwiped(dismissTime + 15_000L, "author:@c6|sixth")
        assertFalse(detector.shouldSchedulePostSwipeEvaluation(dismissTime + 15_500L))
        assertFalse(detector.evaluateAlertTrigger(dismissTime + 15_500L, "author:@c6|sixth").shouldTrigger)

        // After 60s grace period has elapsed + continued swipe -> re-alerts!
        detector.onReelSwiped(dismissTime + 62_000L, "author:@c7|seventh")
        assertTrue(detector.shouldSchedulePostSwipeEvaluation(dismissTime + 62_500L))
        assertTrue(detector.evaluateAlertTrigger(dismissTime + 62_500L, "author:@c7|seventh").shouldTrigger)
    }

    @Test
    fun leavingReels_resetsSessionCleanly() {
        val detector = newDetector()
        val t0 = 1_000_000L
        detector.onEnterReels(t0, "author:@c1|first")
        detector.onReelSwiped(t0 + 20_000L, "author:@c2|second")
        detector.onReelSwiped(t0 + 40_000L, "author:@c3|third")

        detector.onLeaveReels()
        assertFalse(detector.inReelsSession)
        assertEquals(0L, detector.getElapsedReelsSessionMs(t0 + 50_000L))

        // Re-entering Reels starts a fresh session
        detector.onEnterReels(t0 + 60_000L, "author:@c4|fourth")
        detector.onReelSwiped(t0 + 62_000L, "author:@c5|fifth")
        assertFalse(detector.evaluateAlertTrigger(t0 + 62_500L, "author:@c5|fifth").shouldTrigger)
    }
}
