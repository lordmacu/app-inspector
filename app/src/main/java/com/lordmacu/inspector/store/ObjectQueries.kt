package com.lordmacu.inspector.store

import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue

/** [src] 0 traza, 1 gancho; [role] como en [ObjRef]. [label]: "← retorno de Steps.parse". */
data class Occurrence(val ts: Long, val src: Int, val seq: Long, val role: Int, val label: String)

data class ObjectSummary(val classSig: String, val hash: Int, val count: Long, val firstTs: Long, val lastTs: Long, val screens: List<String>)

/** Seguir un objeto por toda la sesión. Llamar antes a `store.ensureIndexed`: aquí solo se lee `obj_refs`. */
object ObjectQueries {
    /** Tope de apariciones que recorre [summary] (el conteo es exacto por debajo). */
    const val SUMMARY_CAP = 50_000
    const val FIRST_RETURN_CAP = 5_000

    private class Raw(val ts: Long, val src: Int, val seq: Long, val role: Int)

    /** Candidatos (sin filtrar por clase) con ts > [afterTs], por (ts, src, seq, role); incluye todos los empates del último ts. */
    private fun raw(store: SessionStore, sid: Long, hash: Int, afterTs: Long, limit: Int): List<Raw> {
        val db = store.readableDatabase
        fun side(src: Int, upTo: Long?, n: Int): List<Raw> {
            val table = if (src == 0) "events" else "hooks"
            val sql = "SELECT e.ts, r.seq, r.role FROM obj_refs r JOIN $table e ON e.session_id=r.session_id AND e.seq=r.seq " +
                "WHERE r.session_id=? AND r.hash=? AND r.src=$src AND e.ts>?" + (if (upTo != null) " AND e.ts<=$upTo" else "") +
                " ORDER BY e.ts, r.seq, r.role" + (if (n > 0) " LIMIT $n" else "")
            return db.rawQuery(sql, arrayOf("$sid", "$hash", "$afterTs")).use { c ->
                buildList { while (c.moveToNext()) add(Raw(c.getLong(0), src, c.getLong(1), c.getInt(2))) }
            }
        }
        val cmp = compareBy<Raw>({ it.ts }, { it.src }, { it.seq }, { it.role })
        val first = (side(0, null, limit) + side(1, null, limit)).sortedWith(cmp).take(limit)
        if (first.size < limit) return first
        // Un lote completo: se completan los empates del último ts (si no, la página siguiente los perdería).
        val last = first.last().ts
        return (side(0, last, 0) + side(1, last, 0)).sortedWith(cmp)
    }

    private fun short(full: String) = full.substringBeforeLast('.').substringAfterLast('.') + "." + full.substringAfterLast('.')

    fun occurrences(
        store: SessionStore, sessionId: Long, hash: Int, classSig: String?, afterTs: Long, limit: Int, names: NameResolver,
        preMethods: Map<Long, AgentMessage.MethodDef>? = null, preHookDefs: Map<Int, AgentMessage.HookDef>? = null,
    ): List<Occurrence> {
        val db = store.readableDatabase
        val methods by lazy { preMethods ?: store.methods(sessionId) }
        val hookDefs by lazy { preHookDefs ?: store.hookDefs(sessionId) }
        fun payload(table: String, seq: Long) =
            db.rawQuery("SELECT payload FROM $table WHERE session_id=? AND seq=?", arrayOf("$sessionId", "$seq")).use { if (it.moveToFirst()) it.getBlob(0) else null }
        fun matches(v: WireValue?) = when (v) {
            is WireValue.Obj -> v.hash == hash && (classSig == null || v.classSig == classSig)
            is WireValue.Arr -> v.hash == hash && (classSig == null || v.classSig == classSig)
            else -> false
        }
        val out = ArrayList<Occurrence>()
        var cursor = afterTs
        while (out.size < limit) {
            val batch = raw(store, sessionId, hash, cursor, limit - out.size)
            if (batch.isEmpty()) break
            cursor = batch.last().ts
            for (r in batch) {
                val label: String? = if (r.src == 0) {
                    val kk = db.rawQuery("SELECT kind, key FROM events WHERE session_id=? AND seq=?", arrayOf("$sessionId", "${r.seq}"))
                        .use { if (it.moveToFirst()) it.getInt(0) to it.getLong(1) else null } ?: continue
                    val blob = payload("events", r.seq) ?: continue
                    val m = methods[kk.second]?.let { short(names.method(it)) } ?: ("0x" + java.lang.Long.toHexString(kk.second))
                    if (kk.first == SessionStore.KIND_ENTER) {
                        if (matches(ValueCodec.decodeList(blob).getOrNull(r.role))) "→ arg${r.role} de $m" else null
                    } else if (matches(ValueCodec.decode(blob))) "← retorno de $m" else null
                } else {
                    val hookId = db.rawQuery("SELECT hook_id FROM hooks WHERE session_id=? AND seq=?", arrayOf("$sessionId", "${r.seq}"))
                        .use { if (it.moveToFirst()) it.getInt(0) else null } ?: continue
                    val d = hookDefs[hookId]
                    val name = if (d == null) "gancho #$hookId" else "${d.category}: ${d.name}"
                    // classSig no se puede comprobar en `this` de un gancho (solo hay objId): se acepta.
                    if (r.role == ObjectIndex.ROLE_THIS) "◆ this de $name"
                    else payload("hooks", r.seq)?.let { if (matches(ValueCodec.decodeList(it).getOrNull(r.role))) "◆ valor${r.role} de $name" else null }
                }
                if (label != null) out.add(Occurrence(r.ts, r.src, r.seq, r.role, label))
            }
        }
        return out
    }

    fun summary(store: SessionStore, sessionId: Long, hash: Int, classSig: String?, names: NameResolver): ObjectSummary {
        val all = ArrayList<Occurrence>()
        var after = Long.MIN_VALUE
        val methods = store.methods(sessionId)
        val hookDefs = store.hookDefs(sessionId)
        while (all.size < SUMMARY_CAP) {
            val page = occurrences(store, sessionId, hash, classSig, after, 1_000, names, methods, hookDefs)
            if (page.isEmpty()) break
            all += page; after = page.last().ts
        }
        val sig = classSig ?: firstClassOf(store, sessionId, hash, all.firstOrNull { it.src == 0 }) ?: ""
        val spans = if (all.isEmpty()) emptyList() else store.screens(sessionId, 1_000).filter { it.kind != ScreenKind.NAV && it.kind != ScreenKind.A11Y }
        val ts = all.map { it.ts }  // ya viene ordenado
        val screens = spans.filter { s ->
            val i = ts.binarySearch(s.startTs).let { if (it < 0) -it - 1 else it }  // primer ts >= start (ts repetidos: no importa cuál)
            (i until ts.size).firstOrNull { ts[it] >= s.startTs }?.let { ts[it] <= (s.endTs ?: Long.MAX_VALUE) } == true
        }.map { names.dotted(it.name) }.distinct()
        return ObjectSummary(sig, hash, all.size.toLong(), all.firstOrNull()?.ts ?: 0, all.lastOrNull()?.ts ?: 0, screens)
    }

    /** Clase del objeto vista en su primera aparición de traza. */
    private fun firstClassOf(store: SessionStore, sid: Long, hash: Int, o: Occurrence?): String? {
        o ?: return null
        val c = store.readableDatabase.rawQuery("SELECT kind, payload FROM events WHERE session_id=? AND seq=?", arrayOf("$sid", "${o.seq}"))
            .use { if (it.moveToFirst()) it.getInt(0) to it.getBlob(1) else null } ?: return null
        val v = if (c.first == SessionStore.KIND_ENTER) ValueCodec.decodeList(c.second).getOrNull(o.role) else ValueCodec.decode(c.second)
        return (v as? WireValue.Obj)?.takeIf { it.hash == hash }?.classSig ?: (v as? WireValue.Arr)?.takeIf { it.hash == hash }?.classSig
    }

    /**
     * Primer retorno con objeto de `Clase.método` (nombre real o crudo: [names] ya traduce con el mapping). Recorre la
     * traza en orden de `seq` por bloques; no carga nada que no sea de ese método.
     */
    fun firstReturnOf(store: SessionStore, sessionId: Long, realMethod: String, names: NameResolver, cap: Int = FIRST_RETURN_CAP): WireValue.Obj? {
        val keys = store.methods(sessionId).values.filter {
            names.method(it) == realMethod || (it.classSig.removePrefix("L").removeSuffix(";").replace('/', '.') + "." + it.name) == realMethod
        }.map { it.key }.take(200)
        if (keys.isEmpty()) return null
        val db = store.readableDatabase
        var after = 0L
        var scanned = 0
        while (scanned < cap) {  // tope: un método que devuelve null miles de veces no recorre toda la sesión
            val seqs = db.rawQuery(
                "SELECT seq FROM events WHERE session_id=? AND seq>? AND kind=${SessionStore.KIND_EXIT} AND threw=0 AND key IN (${keys.joinToString(",")}) ORDER BY seq LIMIT 50",
                arrayOf("$sessionId", "$after"),
            ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
            if (seqs.isEmpty()) return null
            for (s in seqs) {
                val blob = db.rawQuery("SELECT payload FROM events WHERE session_id=? AND seq=?", arrayOf("$sessionId", "$s"))
                    .use { if (it.moveToFirst()) it.getBlob(0) else null } ?: continue
                (ValueCodec.decode(blob) as? WireValue.Obj)?.let { return it }
            }
            after = seqs.last(); scanned += seqs.size
        }
        throw FirstReturnCapException(scanned)
    }
}

/** [ObjectQueries.firstReturnOf] revisó el tope de retornos sin hallar un objeto (distinto de "no hay retornos"). */
class FirstReturnCapException(val scanned: Int) : RuntimeException("se revisaron $scanned retornos sin objeto")
