package com.autofishing

import com.autofishing.automation.FishingStateMachine
import com.autofishing.automation.ReelRoundManager
import com.autofishing.vision.FrameObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelRoundManagerTest {
    private val p = TestSupport.params()

    private fun frame(t: Double, x: Double, yl: Int = 500, yr: Int = 650, flash: Double = 0.0,
                      floatFound: Boolean = true, conf: Double = 0.9, yellowOk: Boolean = true): com.autofishing.automation.ReelFrame =
        com.autofishing.automation.ReelFrame(
            t = t, bar = true, barLeft = 292, barRight = 821,
            floatFound = floatFound, floatX = x, floatConf = conf,
            yellowOk = yellowOk, yl = yl, yr = yr, yconf = 0.9,
            flash = flash, effectText = false
        )

    @Test
    fun clicksOncePerRoundAndRearmsOnFeedbackPlusFreshMotion() {
        val rm = ReelRoundManager(p, 1080, 2400)
        rm.latencyTotalS = 0.060
        rm.virtualClicks = true
        val actions = ArrayList<com.autofishing.automation.ReelAction>()
        var t = 1.0
        var x = 350.0
        val v = 300.0
        // approach & enter zone [500, 650]
        repeat(40) {
            x += v * 0.04
            t += 0.04
            actions.addAll(rm.onFrame(frame(t, x)))
        }
        assertEquals("exactly one click in round 1", 1, actions.size)
        assertEquals(1, actions[0].round)
        assertTrue("clicked with prediction inside zone", actions[0].predX >= 500 && actions[0].predX <= 650)
        val firstClickT = actions[0].t

        // float stays inside zone for many frames: no duplicate click
        repeat(15) {
            x += v * 0.04
            t += 0.04
            actions.addAll(rm.onFrame(frame(t, x)))
        }
        assertEquals("no duplicate click while same round pending", 1, actions.size)
        assertTrue(rm.round.clickPending)

        // success feedback (white flash) -> new round begins (same yellow zone!)
        t += 0.04
        actions.addAll(rm.onFrame(frame(t, 420.0, flash = 0.45)))
        assertTrue(rm.feedbackSeen)
        assertEquals(1, rm.round.successCount)

        // fresh motion after feedback: float moves again into same zone
        var x2 = 430.0
        repeat(45) {
            x2 += 320.0 * 0.04
            t += 0.04
            actions.addAll(rm.onFrame(frame(t, x2)))
        }
        assertEquals("second round clicked once (same zone supported)", 2, actions.size)
        assertEquals(2, actions[1].round)
        assertTrue(actions[1].t > firstClickT + 0.5)
    }

    @Test
    fun shortYellowZoneStillClicksAndTooNarrowIsRejected() {
        // width 16 px (>= yellowMinWidthPx=10) must still be recognized and clicked
        val rm = ReelRoundManager(p, 1080, 2400)
        rm.virtualClicks = true
        val actions = ArrayList<com.autofishing.automation.ReelAction>()
        var t = 1.0
        var x = 420.0
        repeat(60) {
            x += 320.0 * 0.04
            t += 0.04
            actions.addAll(rm.onFrame(frame(t, x, yl = 516, yr = 532)))
        }
        assertEquals("narrow yellow zone must still produce one click", 1, actions.size)
        assertTrue("prediction inside narrow zone: ${actions[0].predX}",
            actions[0].predX >= 516.0 && actions[0].predX <= 532.0)

        // below the minimum accepted width (8 px < 10 px) must not click
        val rm2 = ReelRoundManager(p, 1080, 2400)
        rm2.virtualClicks = true
        val actions2 = ArrayList<com.autofishing.automation.ReelAction>()
        var t2 = 1.0
        var x2 = 420.0
        repeat(60) {
            x2 += 320.0 * 0.04
            t2 += 0.04
            actions2.addAll(rm2.onFrame(frame(t2, x2, yl = 516, yr = 524)))
        }
        assertEquals("zone narrower than yellowMinWidthPx is rejected", 0, actions2.size)
    }

    @Test
    fun stationaryInsideZoneClicksOnceAndNeverRepeats() {
        val rm = ReelRoundManager(p, 1080, 2400)
        rm.virtualClicks = true
        var t = 1.0
        val actions = ArrayList<com.autofishing.automation.ReelAction>()
        // start inside zone, stationary: stationaryHold path requires 40ms hold
        repeat(30) {
            t += 0.04
            actions.addAll(rm.onFrame(frame(t, 570.0)))
        }
        assertEquals(1, actions.size)
    }

    @Test
    fun endGameReportsUnconfirmedRound() {
        val rm = ReelRoundManager(p, 1080, 2400)
        rm.virtualClicks = true
        var t = 1.0
        var x = 330.0
        var clicked = 0
        for (i in 0 until 60) {
            x += 320.0 * 0.04; t += 0.04
            clicked += rm.onFrame(frame(t, x)).size
            if (clicked > 0) break
        }
        assertEquals(1, clicked)
        assertTrue(rm.round.clickPending)
        rm.endGame()
        val unconf = rm.events.count { it.kind == "round_unconfirmed" }
        assertEquals(1, unconf)
        assertEquals(1, rm.round.unconfirmedCount)
    }

    @Test
    fun dynamicMarginIsBoundedForNarrowZones() {
        // narrow zone 30px: margin must stay small enough to leave a non-empty hit interval
        val m = ReelRoundManager.dynamicMargin(30.0, 450.0, 20.0, 1.0, p)
        assertTrue(m >= 0.0)
        assertTrue(2 * m < 30.0)
        val m2 = ReelRoundManager.dynamicMargin(200.0, 0.0, 12.0, 1.0, p)
        assertTrue(m2 >= 14.0)
    }

    @Test
    fun sameZoneConsecutiveWithoutFeedbackInVirtualModeDoesNotRepeat() {
        val rm = ReelRoundManager(p, 1080, 2400)
        rm.virtualClicks = true // virtual mode disables no-feedback retry, matching Python
        var t = 1.0
        var x = 340.0
        val actions = ArrayList<com.autofishing.automation.ReelAction>()
        repeat(70) {
            x += 300.0 * 0.04; t += 0.04
            actions.addAll(rm.onFrame(frame(t, x)))
        }
        assertEquals("clickPending must not auto-retry in virtual mode", 1, actions.size)
        assertTrue(rm.round.clickPending)
        assertFalse(rm.feedbackSeen)
    }

    @Test
    fun fsmPausedAndObserveOnlyGatesClicks() {
        val p = TestSupport.params()
        val fsm = FishingStateMachine(p, 1080, 2400)
        fsm.observeOnly = true
        var t = 0.0
        val clicks = ArrayList<com.autofishing.automation.ClickAction>()
        fun obs(btn: String = "green", prompt: Boolean = false) = FrameObservation(
            t = t, btnState = btn, btnConf = 0.9f, prompt = prompt, promptConf = if (prompt) 0.9f else 0f, medV = 220f
        )
        // RECOVERING needs 3 confirm frames then IDLE needs 3 more before casting
        repeat(8) { t += 0.1; clicks.addAll(fsm.onFrame(obs())) }
        assertTrue(fsm.clickLog.isNotEmpty())
        fsm.pause(t, "test")
        val n = clicks.size
        repeat(4) { t += 0.1; clicks.addAll(fsm.onFrame(obs())) }
        assertEquals(n, clicks.size)
        assertEquals("PAUSED", fsm.state)
    }
}
