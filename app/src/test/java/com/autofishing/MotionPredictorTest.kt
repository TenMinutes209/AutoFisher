package com.autofishing

import com.autofishing.tracking.MotionPredictor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionPredictorTest {
    private val p = TestSupport.params()

    @Test
    fun estimatesConstantVelocityInPxPerSec() {
        val m = MotionPredictor(p)
        val bounds = Pair(300.0, 820.0)
        var x = 400.0
        var t = 1.00
        // 6 frames at 40ms, +12px per frame -> 300 px/s
        m.update(t, x, 0.9, bounds)
        for (i in 0 until 5) {
            t += 0.04; x += 12.0
            val tag = m.update(t, x, 0.9, bounds)
            assertEquals("", tag)
        }
        assertEquals(300.0, m.v, 15.0)
        assertTrue(m.vConf > 0.5)
        assertEquals(x, m.lastX!!, 1e-6)
        // prediction 60ms ahead
        val (pred, conf) = m.predict(t + 0.06, bounds)
        assertEquals(x + 300.0 * 0.06, pred, 1.5)
        assertTrue(conf > 0.5)
    }

    @Test
    fun reflectionAtBarEdges() {
        val m = MotionPredictor(p)
        val bounds = Pair(300.0, 820.0)
        // moving right at 500 px/s from 800, 60 ms ahead would pass 820 -> reflected back inside
        m.update(1.00, 790.0, 0.9, bounds)
        m.update(1.04, 810.0, 0.9, bounds)
        val (pred, _) = m.predict(1.04 + 0.06, bounds)
        assertTrue("predicted within bounds: $pred", pred >= 300.0 && pred <= 820.0)
        // 810 + 500*0.06 = 840 -> reflect around 820 -> 800
        assertEquals(800.0, pred, 3.0)
    }

    @Test
    fun positionResetClearsSamples() {
        val m = MotionPredictor(p)
        val bounds = Pair(300.0, 820.0)
        m.update(1.00, 400.0, 0.9, bounds)
        m.update(1.04, 420.0, 0.9, bounds)
        assertTrue(m.vConf > 0.0)
        val tag = m.update(1.08, 700.0, 0.9, bounds)
        assertEquals("position_reset", tag)
        assertEquals(0.0, m.v, 1e-6)
        assertEquals(1, m.samplesSizeForTest(maxAge = 1.0))
    }

    @Test
    fun nonMonotonicTimestampIgnored() {
        val m = MotionPredictor(p)
        val bounds = Pair(300.0, 820.0)
        m.update(1.00, 400.0, 0.9, bounds)
        assertEquals("non_monotonic", m.update(0.98, 410.0, 0.9, bounds))
    }

    @Test
    fun retainSamplesSinceAndZeroVelocity() {
        val m = MotionPredictor(p)
        val bounds = Pair(300.0, 820.0)
        m.update(1.00, 400.0, 0.9, bounds)
        m.update(1.04, 412.0, 0.9, bounds)
        m.update(1.08, 424.0, 0.9, bounds)
        assertTrue(m.v > 0)
        m.retainSamplesSince(1.07)
        m.zeroVelocity()
        assertEquals(0.0, m.v, 1e-9)
        assertEquals(0.0, m.vConf, 1e-9)
        assertEquals(1, m.samplesSizeForTest(maxAge = 1.0))
    }

    @Test
    fun reversalTagDropsOldDirection() {
        val m = MotionPredictor(p)
        val bounds = Pair(300.0, 820.0)
        m.update(1.00, 700.0, 0.9, bounds)
        m.update(1.04, 719.0, 0.9, bounds)
        m.update(1.08, 738.0, 0.9, bounds)
        assertTrue(m.v > 250.0)
        val tag = m.update(1.12, 700.0, 0.9, bounds)
        assertEquals("reversal", tag)
        assertEquals(1, m.reversals)
        assertNotNull(m.lastX)
    }
}
