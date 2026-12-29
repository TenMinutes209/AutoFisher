package com.autofishing.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONObject

private val Context.dataStore by preferencesDataStore(name = "autofishing_settings")

enum class PerfMode { HIGH_PERFORMANCE, POWER_SAVING, BALANCED }

/** Persisted user settings (DataStore) + calibration overrides. */
class AppSettings(private val context: Context) {
    companion object {
        val KEY_TARGET_MULT = intPreferencesKey("target_multiplier")
        val KEY_LATENCY_MS = floatPreferencesKey("latency_ms")
        val KEY_PERF_MODE = stringPreferencesKey("perf_mode")
        val KEY_DEBUG = booleanPreferencesKey("debug_overlay")
        val KEY_OBSERVE_ONLY = booleanPreferencesKey("observe_only")
        val KEY_CLICK_DURATION = intPreferencesKey("click_duration_ms")
        val KEY_CALIBRATION = stringPreferencesKey("calibration_json")
        val KEY_GAME_PACKAGE = stringPreferencesKey("game_package")
        val KEY_TARGET_FPS = intPreferencesKey("target_fps")
        val KEY_MULT_CHECK = booleanPreferencesKey("multiplier_check_enabled")
        val KEY_CACHE_LOGS = booleanPreferencesKey("cache_logs_enabled")
    }

    val targetMultiplier: Flow<Int> = context.dataStore.data.map { it[KEY_TARGET_MULT] ?: 5 }
    val latencyMs: Flow<Float> = context.dataStore.data.map { it[KEY_LATENCY_MS] ?: 60f }
    val perfMode: Flow<String> = context.dataStore.data.map { it[KEY_PERF_MODE] ?: PerfMode.BALANCED.name }
    val debugOverlay: Flow<Boolean> = context.dataStore.data.map { it[KEY_DEBUG] ?: false }
    val observeOnly: Flow<Boolean> = context.dataStore.data.map { it[KEY_OBSERVE_ONLY] ?: false }
    val clickDurationMs: Flow<Int> = context.dataStore.data.map { it[KEY_CLICK_DURATION] ?: 40 }
    val calibrationJson: Flow<String?> = context.dataStore.data.map { it[KEY_CALIBRATION] }
    val gamePackage: Flow<String?> = context.dataStore.data.map { it[KEY_GAME_PACKAGE] }
    val targetFps: Flow<Int> = context.dataStore.data.map { it[KEY_TARGET_FPS] ?: 0 }
    val multiplierCheckEnabled: Flow<Boolean> = context.dataStore.data.map { it[KEY_MULT_CHECK] ?: false }
    val cacheLogsEnabled: Flow<Boolean> = context.dataStore.data.map { it[KEY_CACHE_LOGS] ?: true }

    suspend fun setTargetMultiplier(v: Int) = context.dataStore.edit { it[KEY_TARGET_MULT] = v }
    suspend fun setLatencyMs(v: Float) = context.dataStore.edit { it[KEY_LATENCY_MS] = v.coerceIn(0f, 250f) }
    suspend fun setPerfMode(v: PerfMode) = context.dataStore.edit { it[KEY_PERF_MODE] = v.name }
    suspend fun setDebugOverlay(v: Boolean) = context.dataStore.edit { it[KEY_DEBUG] = v }
    suspend fun setObserveOnly(v: Boolean) = context.dataStore.edit { it[KEY_OBSERVE_ONLY] = v }
    suspend fun setClickDurationMs(v: Int) = context.dataStore.edit { it[KEY_CLICK_DURATION] = v.coerceIn(20, 120) }
    suspend fun setCalibrationJson(v: String?) = context.dataStore.edit { if (v == null) it.remove(KEY_CALIBRATION) else it[KEY_CALIBRATION] = v }
    suspend fun setGamePackage(v: String?) = context.dataStore.edit { if (v == null) it.remove(KEY_GAME_PACKAGE) else it[KEY_GAME_PACKAGE] = v }
    suspend fun setTargetFps(v: Int) = context.dataStore.edit { it[KEY_TARGET_FPS] = v.coerceIn(0, 60) }
    suspend fun setMultiplierCheck(v: Boolean) = context.dataStore.edit { it[KEY_MULT_CHECK] = v }
    suspend fun setCacheLogsEnabled(v: Boolean) = context.dataStore.edit { it[KEY_CACHE_LOGS] = v }

    suspend fun snapshot(): JSONObject {
        val prefs = context.dataStore.data.first()
        return JSONObject().apply {
            put("targetMultiplier", prefs[KEY_TARGET_MULT] ?: 5)
            put("latencyMs", (prefs[KEY_LATENCY_MS] ?: 60f).toDouble())
            put("perfMode", prefs[KEY_PERF_MODE] ?: PerfMode.BALANCED.name)
            put("debugOverlay", prefs[KEY_DEBUG] ?: false)
            put("observeOnly", prefs[KEY_OBSERVE_ONLY] ?: false)
            put("clickDurationMs", prefs[KEY_CLICK_DURATION] ?: 40)
            put("targetFps", prefs[KEY_TARGET_FPS] ?: 0)
            put("multiplierCheckEnabled", prefs[KEY_MULT_CHECK] ?: false)
            put("cacheLogsEnabled", prefs[KEY_CACHE_LOGS] ?: true)
            put("gamePackage", prefs[KEY_GAME_PACKAGE] ?: "")
            put("calibration", prefs[KEY_CALIBRATION] ?: "")
        }
    }

    /** Load persisted settings into the process-wide EngineBus (used at capture start). */
    suspend fun syncToBus() {
        val o = snapshot()
        com.autofishing.core.EngineBus.targetMultiplier = o.optInt("targetMultiplier", 5)
        com.autofishing.core.EngineBus.latencyMs = o.optDouble("latencyMs", 60.0).toInt().coerceIn(0, 250)
        com.autofishing.core.EngineBus.perfMode = try {
            PerfMode.valueOf(o.optString("perfMode", PerfMode.BALANCED.name))
        } catch (e: Exception) { PerfMode.BALANCED }
        com.autofishing.core.EngineBus.debugOverlay = o.optBoolean("debugOverlay", false)
        com.autofishing.core.EngineBus.observeOnly = o.optBoolean("observeOnly", false)
        com.autofishing.core.EngineBus.clickDurationMs = o.optInt("clickDurationMs", 40).coerceIn(20, 120)
        com.autofishing.core.EngineBus.targetFps = o.optInt("targetFps", 0).coerceIn(0, 60)
        com.autofishing.core.EngineBus.multiplierCheck = o.optBoolean("multiplierCheckEnabled", false)
        com.autofishing.core.EngineBus.gamePackage = o.optString("gamePackage", "")
        com.autofishing.core.EngineBus.cacheLogsEnabled = o.optBoolean("cacheLogsEnabled", true)
        com.autofishing.core.EngineBus.log?.diskEnabled = com.autofishing.core.EngineBus.cacheLogsEnabled
    }

    /** Calibration JSON string (null if never calibrated). */
    suspend fun calibrationString(): String? = calibrationJson.first()
}
