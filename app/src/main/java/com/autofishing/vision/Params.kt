package com.autofishing.vision

import org.json.JSONObject

/**
 * Wrapper around assets/config/params.json (identical values to the Python reference
 * tools/afvision.py default_params()).  JSONObject path lookups are done once per
 * frame for hot values, so accessors are cheap but not free: cache them in detectors.
 */
class Params(val json: JSONObject) {

    fun obj(path: String): JSONObject {
        var cur: JSONObject = json
        for (part in path.split('.')) {
            cur = cur.getJSONObject(part)
        }
        return cur
    }

    fun d(path: String, def: Double): Double {
        val parts = path.split('.')
        var cur: JSONObject = json
        for (i in 0 until parts.size - 1) {
            val n = cur.optJSONObject(parts[i]) ?: return def
            cur = n
        }
        return if (cur.has(parts.last())) cur.getDouble(parts.last()) else def
    }

    fun i(path: String, def: Int): Int = d(path, def.toDouble()).toInt()

    fun i(path: String): Int = obj(path.substringBeforeLast('.')).getInt(path.substringAfterLast('.'))

    fun f(path: String): Float = d(path, 0.0).toFloat()

    /** hsv range as (hMin,hMax,sMin,sMax,vMin,vMax) with defaults 0/179/0/255/0/255 */
    fun range(path: String): IntArray {
        val o = obj(path)
        return intArrayOf(
            o.optInt("hMin", 0), o.optInt("hMax", 179),
            o.optInt("sMin", 0), o.optInt("sMax", 255),
            o.optInt("vMin", 0), o.optInt("vMax", 255)
        )
    }

    fun has(path: String): Boolean = try {
        obj(path); true
    } catch (e: Exception) {
        false
    }

    companion object {
        fun fromAssets(assets: android.content.res.AssetManager, name: String = "config/params.json"): Params {
            val text = assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
            return Params(JSONObject(text))
        }
    }
}
