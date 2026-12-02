package com.lordmacu.inspector.wire

import org.json.JSONArray
import org.json.JSONObject

/** `sessions.native_libs`: `[{"kind":3,"name":"libcronet_fx.so","path":"…"}]`. */
object NativeLibsJson {
    fun encode(libs: List<NativeLib>): String = JSONArray().also { a ->
        libs.forEach { a.put(JSONObject().put("kind", it.kind).put("name", it.name).put("path", it.path)) }
    }.toString()

    fun decode(json: String?): List<NativeLib> = runCatching {
        val a = JSONArray(json ?: return emptyList())
        List(a.length()) { val o = a.getJSONObject(it); NativeLib(o.getInt("kind"), o.getString("name"), o.getString("path")) }
    }.getOrDefault(emptyList())
}
