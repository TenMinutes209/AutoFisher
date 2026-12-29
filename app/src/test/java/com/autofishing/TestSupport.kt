package com.autofishing

import com.autofishing.vision.Params
import org.json.JSONObject
import java.io.File

object TestSupport {
    fun params(): Params {
        val candidates = listOf(
            File("src/main/assets/config/params.json"),
            File("app/src/main/assets/config/params.json")
        )
        val f = candidates.firstOrNull { it.exists() }
            ?: error("params.json not found from ${File(".").absolutePath}")
        return Params(JSONObject(f.readText(Charsets.UTF_8)))
    }

    fun resource(name: String): String =
        TestSupport::class.java.classLoader!!.getResourceAsStream(name)!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
}
