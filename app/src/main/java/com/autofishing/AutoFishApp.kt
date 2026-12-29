package com.autofishing

import android.app.Application
import org.opencv.android.OpenCVLoader

class AutoFishApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // OpenCV 4.11 Android SDK: loads the bundled native libs from the AAR.
        loaded = try { OpenCVLoader.initLocal() } catch (t: Throwable) { false }
        com.autofishing.core.EngineBus.opencvReady = loaded
        val log = com.autofishing.core.EngineBus.log
            ?: com.autofishing.statistics.BoundedLog(java.io.File(filesDir, "logs")).also {
                com.autofishing.core.EngineBus.log = it
            }
        log.add("APP", "start opencvReady=$loaded")
        if (!loaded) {
            com.autofishing.core.EngineBus.lastError = "OpenCV 初始化失败 (initLocal=false)"
            com.autofishing.core.EngineBus.postMessage("OpenCV 原生库加载失败，无法识别画面")
        }
    }

    companion object {
        @Volatile var loaded: Boolean = false
    }
}
