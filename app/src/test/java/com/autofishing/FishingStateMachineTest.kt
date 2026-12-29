package com.autofishing

import com.autofishing.automation.FishingStateMachine
import com.autofishing.automation.ReelRoundManager
import com.autofishing.automation.States
import com.autofishing.tracking.MotionPredictor
import com.autofishing.vision.FrameObservation
import com.autofishing.vision.YellowResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FishingStateMachineTest {
    private val p = TestSupport.params()

    private fun obs(t: Double, btn: String = "unknown", btnConf: Float = 0f, prompt: Boolean = false,
                    promptConf: Float = 0f, item: Boolean = false, itemConf: Float = 0f,
                    fish: Boolean = false, fishConf: Float = 0f, bar: Boolean = false,
                    floatFound: Boolean = false, floatX: Float = 0f, floatConf: Float = 0f,
                    yl: Int = 0, yr: Int = 0, yellowOk: Boolean = false, yconf: Float = 0f,
                    flash: Float = 0f, medV: Float = 220f): FrameObservation = FrameObservation(
        t = t, btnState = btn, btnConf = btnConf, prompt = prompt, promptConf = promptConf,
        bar = bar, barLeft = 292, barRight = 821,
        floatFound = floatFound, floatX = floatX, floatConf = floatConf,
        yellowOk = yellowOk, yl = yl, yr = yr, yconf = yconf,
        flash = flash, itemReward = item, itemConf = itemConf, fishReward = fish, fishConf = fishConf,
        dim = medV < 95f, medV = medV
    )

    @Test
    fun idleToItemRewardAndBackToIdle() {
        val fsm = FishingStateMachine(p, 1080, 2400)
        var t = 0.0
        val clicks = ArrayList<com.autofishing.automation.ClickAction>()
        fun feed(o: FrameObservation) { t = o.t; clicks.addAll(fsm.onFrame(o)) }
        // INITIALIZING -> CALIBRATING -> RECOVERING -> IDLE needs green confirm frames in RECOVERING then IDLE
        repeat(4) { t += 0.1; feed(obs(t, btn = "green", btnConf = 0.6f)) }
        assertEquals(States.IDLE, fsm.state)
        repeat(4) { t += 0.1; feed(obs(t, btn = "green", btnConf = 0.6f)) }
        assertEquals(States.CASTING, fsm.state)
        val cast = clicks.last()
        assertEquals("rod", cast.kind); assertEquals(541, cast.x); assertEquals(2044, cast.y)

        t += 0.1; feed(obs(t, btn = "grey", btnConf = 0.6f))
        assertEquals(States.WAITING_FOR_BITE, fsm.state)

        t += 0.5; feed(obs(t, btn = "purple", btnConf = 0.6f, prompt = true, promptConf = 0.9f))
        assertEquals(States.BITE_DETECTED, fsm.state)
        t += 0.04; feed(obs(t, btn = "purple", btnConf = 0.6f, prompt = true, promptConf = 0.9f))
        assertEquals(States.HOOKING, fsm.state)
        assertEquals("hook", clicks.last().kind)

        // item reward: the HOOKING frame switches state, then 2 confirm frames -> reward_close
        t += 0.3; feed(obs(t, btn = "purple", item = true, itemConf = 0.8f, medV = 80f))
        assertEquals(States.ITEM_REWARD, fsm.state)
        t += 0.1; feed(obs(t, btn = "purple", item = true, itemConf = 0.8f, medV = 80f))
        t += 0.1; feed(obs(t, btn = "purple", item = true, itemConf = 0.8f, medV = 80f))
        assertEquals(States.SETTLING, fsm.state)
        val close = clicks.last()
        assertEquals("reward_close", close.kind); assertEquals(778, close.x); assertEquals(2136, close.y)
        assertEquals(1, fsm.stats.itemRewards); assertEquals(1, fsm.stats.rewardCloses)

        // settling: 2 green frames -> IDLE
        t += 0.3; feed(obs(t, btn = "green", btnConf = 0.6f))
        t += 0.1; feed(obs(t, btn = "green", btnConf = 0.6f))
        assertEquals(States.IDLE, fsm.state)
    }

    @Test
    fun hookBranchFishRewardPath() {
        val fsm = FishingStateMachine(p, 1080, 2400)
        var t = 0.0
        fun feed(o: FrameObservation) { t = o.t; fsm.onFrame(o) }
        repeat(4) { t += 0.1; feed(obs(t, btn = "green", btnConf = 0.6f)) }
        repeat(4) { t += 0.1; feed(obs(t, btn = "green", btnConf = 0.6f)) }
        t += 0.1; feed(obs(t, btn = "grey", btnConf = 0.6f))
        t += 0.5; feed(obs(t, btn = "purple", btnConf = 0.6f, prompt = true, promptConf = 0.9f))
        t += 0.04; feed(obs(t, btn = "purple", btnConf = 0.6f, prompt = true, promptConf = 0.9f))
        // direct fish reward branch after hook
        t += 0.4; feed(obs(t, btn = "purple", fish = true, fishConf = 0.8f, medV = 80f))
        assertEquals(States.FISH_REWARD, fsm.state)
        assertEquals(1, fsm.stats.fishRewards)
        t += 0.1; feed(obs(t, btn = "purple", fish = true, fishConf = 0.8f, medV = 80f))
        t += 0.1; feed(obs(t, btn = "purple", fish = true, fishConf = 0.8f, medV = 80f))
        assertEquals(States.SETTLING, fsm.state)
        assertEquals(1, fsm.stats.rewardCloses)
    }

    @Test
    fun reelGameBranchEndsInUnconfirmed() {
        val fsm = FishingStateMachine(p, 1080, 2400)
        fsm.virtualClicks = true
        var t = 0.0
        fun feed(o: FrameObservation) { t = o.t; fsm.onFrame(o) }
        repeat(4) { t += 0.1; feed(obs(t, btn = "green", btnConf = 0.6f)) }
        repeat(4) { t += 0.1; feed(obs(t, btn = "green", btnConf = 0.6f)) }
        t += 0.1; feed(obs(t, btn = "grey", btnConf = 0.6f))
        t += 0.5; feed(obs(t, btn = "purple", btnConf = 0.6f, prompt = true, promptConf = 0.9f))
        t += 0.04; feed(obs(t, btn = "purple", btnConf = 0.6f, prompt = true, promptConf = 0.9f))
        // HOOKING -> REELING requires bar && purple
        var x = 330.0
        repeat(40) {
            t += 0.04; x += 300.0 * 0.04
            feed(obs(t, btn = "purple", btnConf = 0.6f, bar = true, floatFound = true,
                floatX = x.toFloat(), floatConf = 0.9f, yellowOk = true, yl = 500, yr = 650, yconf = 0.9f))
        }
        assertEquals("one reel click per round", 1, fsm.stats.reelClicks)
        // the click frame enters WAITING_FOR_REEL_FEEDBACK, then feedback (bar gone) does not
        // change the state; after bar vanishes and reappears armed it returns to REELING.
        assertEquals(States.WAITING_FOR_REEL_FEEDBACK, fsm.state)
        // fish reward overlay appears -> unconfirmed round counted and state FISH_REWARD
        t += 0.1; feed(obs(t, btn = "purple", fish = true, fishConf = 0.8f, medV = 80f))
        assertEquals(States.FISH_REWARD, fsm.state)
        assertEquals(1, fsm.stats.reelUnconfirmed)
    }

    @Test
    fun paramsMatchPythonDefaults() {
        val p = TestSupport.params()
        assertEquals(1080, p.i("reference.width"))
        assertEquals(2400, p.i("reference.height"))
        assertEquals(60.0, p.d("click.defaultLatencyMs", -1.0), 1e-9)
        assertEquals(0.5009, p.d("layout.buttonCenterX", -1.0), 1e-9)
        assertEquals(0.8517, p.d("layout.buttonCenterY", -1.0), 1e-9)
        assertEquals(0.7292, p.d("layout.barTop", -1.0), 1e-9)
        assertEquals(0.7475, p.d("layout.barBottom", -1.0), 1e-9)
        assertEquals(5, p.i("defaultTargetMultiplier", -1))
        val g = p.range("hsv.greenButton")
        assertEquals(35, g[0]); assertEquals(90, g[1]); assertEquals(110, g[2]); assertEquals(90, g[4])
        // MotionPredictor constructor defaults from params
        val mp = MotionPredictor(p)
        assertNotNull(mp)
    }

    @Test
    fun yellowResultFields() {
        val y = YellowResult(100, 300, 200, 200, 0.9f, true, emptyList())
        assertEquals(200, y.center)
        assertEquals(200, y.width)
    }
}
