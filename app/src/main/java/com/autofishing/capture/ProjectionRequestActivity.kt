package com.autofishing.capture

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.autofishing.core.EngineBus

/**
 * Invisible helper activity launched from the floating overlay to request screen
 * capture consent (MediaProjection requires an Activity result) and then start
 * ScreenCaptureService with the returned result data.
 */
class ProjectionRequestActivity : ComponentActivity() {

    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            ScreenCaptureService.start(this, result.resultCode, result.data!!)
        } else {
            EngineBus.postMessage("未授权屏幕采集，无法开始运行")
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            launcher.launch(pm.createScreenCaptureIntent())
        } catch (e: Exception) {
            EngineBus.postMessage("无法发起录屏授权：" + (e.message ?: e.javaClass.simpleName))
            finish()
        }
    }
}
