package com.lordmacu.inspector.state

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.Retrace
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.util.Json
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.TextFormat
import com.lordmacu.inspector.wire.WireValue

/** Valor actual e historial de las vigilancias de estado; el valor anterior se reconstruye de los HOOK guardados. */
object StateQueries {
    const val SCAN_MS = 5_000L
    private const val HEX_MAX = 4096

    data class Event(
        val seq: Long, val ts: Long, val tid: Int, val id: String, val hookId: Int, val obj: Long, val owner: String?,
        val field: String?, val value: String, val prev: String?, val writer: String, val grouped: Int, val initial: Boolean,
    )

    private fun dotted(sig: String) = sig.removePrefix("L").removeSuffix(";").replace('/', '.')

    /** `La/b;.f[:s]` -> `clase.real.campo`; cualquier otro nombre (nativo) tal cual. */
    fun watchId(def: AgentMessage.HookDef, d: Deobfuscator?): String {
        val n = def.name
        val i = n.indexOf(";.")
        if (!n.startsWith("L") || i < 0) return n
        val sig = n.substring(0, i + 1)
        val f = n.substring(i + 2).substringBefore(':')
        return dotted(d?.realClass(sig) ?: sig) + "." + (d?.realField(sig, f) ?: f)
    }

    private fun realField(def: AgentMessage.HookDef?, raw: String, d: Deobfuscator?): String {
        val n = def?.name ?: return raw
        val i = n.indexOf(";.")
        if (d == null || !n.startsWith("L") || i < 0) return raw
        return d.realField(n.substring(0, i + 1), raw) ?: raw
    }

    private fun valueText(v: WireValue, d: Deobfuscator?): String =
        if (v is WireValue.Bytes) {
            val hex = v.data.take(HEX_MAX).joinToString("") { "%02x".format(it) }
            if (v.truncated || v.data.size > HEX_MAX) "$hex…" else hex
        } else TextFormat.value(v) { d?.realClass(it) ?: it }

    /** Escaneo de todos los eventos `state` de la sesión en orden; `true` = el plazo cortó antes de terminar. */
    fun events(store: SessionStore, sid: Long, d: Deobfuscator?, deadlineMs: Long = SCAN_MS): Pair<List<Event>, Boolean> {
        val defs = store.hookDefs(sid)
        val end = System.nanoTime() + deadlineMs * 1_000_000
        val last = HashMap<Triple<Int, Long, String?>, String>() // (hook, objeto, campo) -> último valor
        val writers = HashMap<String, String>()
        val ids = HashMap<Int, String>()
        val out = ArrayList<Event>()
        var after = 0L
        while (true) {
            if (System.nanoTime() > end) return out to true
            val page = store.hooks(sid, after, 500, "state")
            if (page.isEmpty()) return out to false
            for (r in page) {
                after = r.seq
                val h = r.hook
                val v = h.values
                if (v.size < 3) continue
                val def = defs[h.hookId]
                val grouped = (v.last() as? WireValue.IntV)?.v ?: 0
                val rawWriter = (v[v.size - 2] as? WireValue.Str)?.text.orEmpty()
                val mid = v.subList(1, v.size - 2)
                val rawField = mid.firstNotNullOfOrNull { it as? WireValue.Str }?.text
                val owner = mid.firstNotNullOfOrNull { it as? WireValue.Obj }
                val value = valueText(v[0], d)
                val prev = last.put(Triple(h.hookId, h.objId, rawField), value)
                val writer = writers.getOrPut(rawWriter) {
                    if (rawWriter.isEmpty()) "" else Retrace.format(Retrace.fromHook(d, rawWriter, -1, -1)).firstOrNull() ?: rawWriter
                }
                val id = ids.getOrPut(h.hookId) { def?.let { watchId(it, d) } ?: "hook#${h.hookId}" }
                out += Event(
                    r.seq, h.ts, h.tid, id, h.hookId, h.objId, owner?.let { dotted(d?.realClass(it.classSig) ?: it.classSig) },
                    rawField?.let { realField(def, it, d) }, value, prev, writer, grouped, h.phase == 0,
                )
            }
        }
    }

    fun currentJson(store: SessionStore, sid: Long, d: Deobfuscator?): String {
        val (evs, truncated) = events(store, sid, d)
        val byWatch = evs.groupBy { it.hookId }
        val watches = store.hookDefs(sid).values.filter { it.category == "state" }.sortedBy { it.hookId }.joinToString(",") { def ->
            val objs = (byWatch[def.hookId] ?: emptyList()).groupBy { Triple(it.obj, it.owner, it.field) }.values.joinToString(",") { g ->
                val e = g.last()
                val changes = g.filter { !it.initial }.sumOf { 1L + it.grouped }
                "{\"obj\":${e.obj},\"owner\":${Json.quote(e.owner)},\"field\":${Json.quote(e.field)},\"value\":${Json.quote(e.value)}," +
                    "\"changes\":$changes,\"lastTs\":${e.ts},\"writer\":${Json.quote(e.writer)},\"tid\":${e.tid}}"
            }
            "{\"id\":${Json.quote(watchId(def, d))},\"hookId\":${def.hookId},\"objects\":[$objs]}"
        }
        return "{\"sessionId\":$sid,\"watches\":[$watches],\"truncated\":$truncated}"
    }

    fun historyJson(store: SessionStore, sid: Long, d: Deobfuscator?, id: String, obj: Long?, after: Long, limit: Int): String {
        val (evs, truncated) = events(store, sid, d)
        val all = evs.filter { it.id == id && (obj == null || it.obj == obj) && it.seq > after }
        val rows = all.take(limit.coerceAtLeast(0))
        val body = rows.joinToString(",") { e ->
            "{\"seq\":${e.seq},\"ts\":${e.ts},\"tid\":${e.tid},\"obj\":${e.obj},\"owner\":${Json.quote(e.owner)},\"field\":${Json.quote(e.field)}," +
                "\"prev\":${Json.quote(e.prev)},\"value\":${Json.quote(e.value)},\"grouped\":${e.grouped},\"initial\":${e.initial}," +
                "\"writer\":${Json.quote(e.writer)}}"
        }
        return "{\"sessionId\":$sid,\"id\":${Json.quote(id)},\"rows\":[$body],\"next\":${rows.lastOrNull()?.seq ?: after},\"truncated\":${truncated || all.size > rows.size}}"
    }
}
