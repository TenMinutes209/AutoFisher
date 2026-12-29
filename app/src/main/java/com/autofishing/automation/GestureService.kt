package com.autofishing.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AccessibilityService that performs normal touch gestures (dispatchGesture).
 * Declares canPerformGestures in res/xml/accessibility_service_config.xml.
 * Also tracks the foreground package so the controller can pause when the game leaves
 * the foreground (own overlay / systemui packages are ignored).
 */
class GestureService : AccessibilityService() {

    interface Callback { fun onComplete(ok: Boolean) }

    private val main = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isConnected = true
    }

    override fun onDestroy() {
        isConnected = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {
        // no-op: gestures are stateless taps
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        isConnected = false
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        // Ignore our own overlay/ui so touching the floating panel does not count as leaving the game
        if (pkg != packageName && pkg != "com.android.systemui") {
            currentPackage = pkg
        }
    }

    /**
     * Single tap of [durationMs] at (x, y) in screen pixels. Only one gesture is in
     * flight at a time; a concurrent request is rejected immediately (never queued).
     */
    fun performClick(x: Float, y: Float, durationMs: Long, cb: Callback?): Boolean {
        if (!isConnected) {
            cb?.onComplete(false)
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            cb?.onComplete(false)
            return false
        }
        main.post {
            val dur = durationMs.coerceIn(10, 300)
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, dur))
                .build()
            var done = false
            val result = try {
                dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (!done) { done = true; busy.set(false); cb?.onComplete(true) }
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (!done) { done = true; busy.set(false); cb?.onComplete(false) }
                    }
                }, main)
            } catch (t: Throwable) {
                com.autofishing.core.EngineBus.log?.add("GESTURE", "dispatchGesture threw ${t.javaClass.simpleName}: ${t.message}")
                false
            }
            if (!result) {
                com.autofishing.core.EngineBus.log?.add("GESTURE", "dispatchGesture returned false")
                if (!done) { done = true; busy.set(false); cb?.onComplete(false) }
            } else {
                // Safety: if the system never calls back (rare), release the lock.
                main.postDelayed({
                    if (!done) {
                        done = true; busy.set(false)
                        com.autofishing.core.EngineBus.log?.add("GESTURE", "callback timeout")
                        cb?.onComplete(false)
                    }
                }, dur + 600)
            }
        }
        return true
    }

    companion object {
        @Volatile var instance: GestureService? = null
        @Volatile var isConnected: Boolean = false
        @Volatile var currentPackage: String = ""

        fun isServiceEnabled(ctx: Context): Boolean {
            val expected = ComponentName(ctx, GestureService::class.java).flattenToString()
            val enabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }
}
