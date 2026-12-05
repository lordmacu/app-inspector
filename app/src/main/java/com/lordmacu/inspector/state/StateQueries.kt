package com.lordmacu.inspector.state

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.Retrace
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.bubble.wallClockOf
import com.lordmacu.inspector.util.Json
import com.lordmacu.inspector.util.TextCut
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.TextFormat
import com.lordmacu.inspector.wire.WireValue

/** Valor actual e historial de las vigilancias de estado; el valor anterior se reconstruye de los HOOK guardados. */
object StateQueries {
    const val SCAN_MS = 5_000L
    private const val HEX_MAX = 4096

    /** [ts]: hora de pared en ms (null si el `ts` del agente no es de este arranque del dispositivo). */
    data class Event(
        val seq: Long, val ts: Long?, val tid: Int, val id: String, val hookId: Int, val obj: Long, val owner: String?,
        val field: String?, val value: String, val prev: String?, val writer: String, val grouped: Int, val initial: Boolean, val bytes: Boolean = false,
    )

    data class ByteRun(val off: Int, val old: String, val new: String)

    private const val HEXD = "0123456789abcdef"
    private fun hexOf(b: ByteArray, from: Int = 0, to: Int = b.size): String {
        val sb = StringBuilder(maxOf(0, to - from) * 2)
        for (i in from until to) { val v = b[i].toInt() and 0xff; sb.append(HEXD[v ushr 4]).append(HEXD[v and 15]) }
        return sb.toString()
    }
    private fun hex(b: ByteArray, r: IntRange) = hexOf(b, r.first, minOf(r.last + 1, b.size))

    /** Tramos cambiados entre dos lecturas; une los separados por menos de [gap] bytes iguales. Sin lectura previa = sin tramos. */
    fun byteRuns(old: ByteArray?, new: ByteArray, gap: Int = 8): List<ByteRun> {
        if (old == null) return emptyList()
        val n = maxOf(old.size, new.size); val out = ArrayList<IntRange>(); var i = 0
        fun same(k: Int) = k < old.size && k < new.size && old[k] == new[k]
        while (i < n) {
            if (same(i)) { i++; continue }
            var end = i; var j = i + 1
            while (j < n && j - end <= gap) { if (!same(j)) end = j; j++ }
            out += i..end; i = end + 1
        }
        return out.map { r -> ByteRun(r.first, hex(old, r), hex(new, r)) }
    }

    private fun unhex(s: String?): ByteArray? = s?.removeSuffix("…")?.takeIf { it.length % 2 == 0 }?.chunked(2)?.map { it.toIntOrNull(16)?.toByte() ?: return null }?.toByteArray()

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
            val hex = hexOf(v.data, 0, minOf(v.data.size, HEX_MAX))
            if (v.truncated || v.data.size > HEX_MAX) "$hex…" else hex
        } else TextFormat.value(v) { d?.realClass(it) ?: it }

    /** Fila de `state.list`: la lista como `paquete.Clase@hash` (lo que acepta `object`) y, si el agente leyó su campo `size` (un entero suelto entre `this` y el escritor), `List(size=N)` delante. */
    private fun listText(v: WireValue, mid: List<WireValue>, d: Deobfuscator?): String {
        if (v !is WireValue.Obj) return valueText(v, d)
        val size = (mid.firstOrNull { it is WireValue.IntV } as? WireValue.IntV)?.v
        return (if (size != null) "List(size=$size) " else "") + dotted(d?.realClass(v.classSig) ?: v.classSig) + "@" + Integer.toHexString(v.hash)
    }

    /** Filas que `current` leyó del store (para las pruebas: cada poll debe leer solo lo nuevo). */
    @Volatile internal var rowsRead = 0L
    private const val PAGE = 100
    private const val WATCH_BASE = 0x7000  // kStateWireBase del agente: desde aquí, vigilancias de campo y nativas
    private const val NATIVE_BASE = 0x7100  // desde aquí, vigilancias de memoria nativa (valor en bytes)
    private fun isNative(hookId: Int) = hookId >= NATIVE_BASE
    /** Tope de filas (vigilancia, objeto, campo) que una sesión puede tener en la caché de `current`; más = no se guarda (se recalcula). */
    @Volatile internal var maxAcc = 100_000
    private const val SEEN_CHARS = 4 shl 20

    private class Dec(val e: Event, val raw: String?)

    private const val BOOT_SLACK_MS = 600_000L
    private fun bootWallNow() = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()

    private class Ctx(val store: SessionStore, val sid: Long, val d: Deobfuscator?, bootWallMs: Long) {
        val defs = store.hookDefs(sid)
        private val nowWall = System.currentTimeMillis()
        private val nowMono = System.nanoTime()
        /** Una sesión anterior al último arranque del dispositivo trae `ts` de otro CLOCK_MONOTONIC: ningún mapeo sirve. */
        // Holgura de 10 min: un salto del reloj de pared (NTP/manual) tras el arranque no debe contar como "otro arranque".
        private val clockOk = store.startedAt(sid)?.let { it >= bootWallMs - BOOT_SLACK_MS } ?: true
        /**
         * `ts` del agente (CLOCK_MONOTONIC, ns) -> ms de pared con el mismo ancla que las capturas ([wallClockOf]). Sin cota por el
         * inicio de la sesión (0): el backlog de una reconexión y las escrituras de antes de conectar son legítimamente anteriores a ella.
         */
        fun wall(ts: Long): Long? = if (clockOk) wallClockOf(ts, nowWall, nowMono, 0) else null
        private val writers = HashMap<Pair<String, Boolean>, String>()
        private val ids = HashMap<Int, String>()
        fun id(hookId: Int) = ids.getOrPut(hookId) { defs[hookId]?.let { watchId(it, d) } ?: "hook#$hookId" }

        /**
         * Contenedores estándar (ids < 0x7000): varios ganchos (setValue, compareAndSet…) llevan el mismo nombre; se agregan bajo el primer
         * hookId. Campos (0x7000+) y nativas (0x7100+) van por hookId: la misma ubicación con otro largo o modo es otra vigilancia.
         */
        private val canonOf: Map<String, Int> by lazy { containers().sortedBy { it.hookId }.groupBy { id(it.hookId) }.mapValues { it.value.first().hookId } }
        private fun containers() = defs.values.filter { it.category == "state" && it.hookId < WATCH_BASE }
        fun canon(hookId: Int) = if (hookId >= WATCH_BASE) hookId else canonOf[id(hookId)] ?: hookId
        fun hookIds(hookId: Int) = if (hookId >= WATCH_BASE) listOf(hookId) else containers().filter { id(it.hookId) == id(hookId) }.map { it.hookId }

        fun decode(r: com.lordmacu.inspector.store.HookRow): Dec? {
            val h = r.hook
            val v = h.values
            if (v.size < 3) return null
            val grouped = (v.last() as? WireValue.IntV)?.v ?: 0
            val rawWriter = (v[v.size - 2] as? WireValue.Str)?.text.orEmpty()
            val mid = v.subList(1, v.size - 2)
            val rawField = mid.firstNotNullOfOrNull { it as? WireValue.Str }?.text
            val owner = mid.firstNotNullOfOrNull { it as? WireValue.Obj }
            val native = isNative(h.hookId)
            val writer = writers.getOrPut(rawWriter to native) {
                if (rawWriter.isEmpty() || native) rawWriter else Retrace.format(Retrace.fromHook(d, rawWriter, -1, -1)).firstOrNull() ?: rawWriter
            }
            return Dec(
                Event(
                    r.seq, wall(h.ts), h.tid, id(h.hookId), h.hookId, h.objId, owner?.let { dotted(d?.realClass(it.classSig) ?: it.classSig) },
                    rawField?.let { realField(defs[h.hookId], it, d) }, listText(v[0], mid, d), null, writer, grouped, h.phase == 0, native,
                ),
                rawField,
            )
        }
    }

    private class Acc(var last: Event) { var changes = 0L }

    /**
     * Lo ya sumado de `current` por sesión (I5): el store solo agrega filas, así cada llamada lee las nuevas (seq > [top]) y, si la primera
     * pasada (del más nuevo al más viejo) se cortó por el plazo, sigue desde [older] hasta el principio. [d] distinto = se rehace.
     */
    private class Cur(val d: Deobfuscator?) {
        val acc = HashMap<Triple<Int, Long, String?>, Acc>()
        var top = 0L                 // mayor seq sumado
        var older = Long.MAX_VALUE   // lo que falta está por debajo
        var started = false          // ya hubo una primera pasada: lo nuevo se lee hacia adelante desde top
        var done = false             // la pasada hacia atrás llegó al principio
    }
    private val curCache = object : LinkedHashMap<Pair<SessionStore, Long>, Cur>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<SessionStore, Long>, Cur>) = size > 8
    }

    /**
     * Último valor por (vigilancia, objeto, campo), exacto: la primera vez del más nuevo al más viejo; después solo las filas nuevas, en
     * orden (gana la más nueva). Si el plazo corta, `changes` queda como cota inferior (`truncated`) y las llamadas siguientes completan.
     */
    fun currentJson(store: SessionStore, sid: Long, d: Deobfuscator?, deadlineMs: Long = SCAN_MS, page: Int = PAGE, bootWallMs: Long = bootWallNow()): String {
        val key = store to sid
        val old = synchronized(curCache) { curCache[key] }
        // Si se podó la última fila sumada, lo guardado ya no vale.
        val intact = old != null && old.d === d && (!old.started || old.top == 0L || store.hooks(sid, old.top - 1, 1, "state").firstOrNull()?.seq == old.top)
        val c0 = if (intact) old!! else Cur(d).also { synchronized(curCache) { curCache[key] = it } }
        val ctx = Ctx(store, sid, d, bootWallMs)
        val end = System.nanoTime() + deadlineMs * 1_000_000
        val size = minOf(page, 128)
        fun add(c: Cur, r: com.lordmacu.inspector.store.HookRow, newer: Boolean) {
            rowsRead++
            val dec = ctx.decode(r) ?: return
            val a = c.acc.getOrPut(Triple(ctx.canon(dec.e.hookId), dec.e.obj, dec.raw)) { Acc(dec.e) }
            if (newer) a.last = dec.e
            if (!dec.e.initial) a.changes += 1L + dec.e.grouped
        }
        // Lo nuevo desde la última llamada, en orden. Exacto o nada: false si no cupo en medio plazo (se rehace desde el más nuevo).
        fun forward(c: Cur): Boolean {
            val half = System.nanoTime() + deadlineMs * 500_000
            while (true) {
                val rows = store.hooks(sid, c.top, size, "state")
                if (rows.isEmpty()) return true
                for (r in rows) { c.top = r.seq; add(c, r, true) }
                if (System.nanoTime() > half) return false
            }
        }
        val c = synchronized(c0) { if (c0.started && !forward(c0)) Cur(d).also { synchronized(curCache) { curCache[key] = it } } else c0 }
        synchronized(c) {
            c.started = true
            while (!c.done) {  // del más nuevo al más viejo, desde donde quedó
                val rows = store.hooksBefore(sid, c.older, 0, size, "state")
                for (r in rows) { if (c.top == 0L) c.top = r.seq; c.older = r.seq; add(c, r, false) }
                if (rows.size < size) c.done = true
                if (System.nanoTime() > end) break
            }
            val byWatch = c.acc.values.groupBy { ctx.canon(it.last.hookId) }
            val cands = ctx.defs.values.filter { it.category == "state" && ctx.canon(it.hookId) == it.hookId }
            // La misma ubicación nativa re-vigilada (otro largo o modo) deja una definición vieja: solo la más nueva es la actual.
            val newestNative = cands.filter { isNative(it.hookId) }.groupBy { ctx.id(it.hookId) }.mapValues { e -> e.value.maxOf { it.hookId } }
            val watches = cands.filter { !isNative(it.hookId) || newestNative[ctx.id(it.hookId)] == it.hookId }.sortedBy { it.hookId }.joinToString(",") { def ->
                val objs = (byWatch[def.hookId] ?: emptyList()).sortedWith(compareBy({ it.last.obj }, { it.last.field })).joinToString(",") { a ->
                    val e = a.last
                    "{\"obj\":${e.obj},\"owner\":${Json.quote(e.owner)},\"field\":${Json.quote(e.field)},\"value\":${Json.quote(e.value)}," +
                        "\"changes\":${a.changes},\"lastTs\":${e.ts},\"writer\":${Json.quote(e.writer)},\"tid\":${e.tid}}"
                }
                "{\"id\":${Json.quote(ctx.id(def.hookId))},\"hookId\":${def.hookId},\"objects\":[$objs]}"
            }
            if (c.acc.size > maxAcc) synchronized(curCache) { if (curCache[key] === c) curCache.remove(key) }
            return "{\"sessionId\":$sid,\"watches\":[$watches],\"truncated\":${!c.done}}"
        }
    }

    /**
     * Valor anterior de la clave: último evento anterior de ese (gancho, objeto, campo); no hay = null. Sin ventana: va por el
     * índice parcial (gancho, objeto, seq), así que los eventos de otros ganchos u objetos no cuestan ni lo esconden; solo
     * recorre filas del mismo objeto con otro campo (Clase.*), hasta el plazo.
     */
    private fun lookback(ctx: Ctx, hookId: Int, obj: Long, raw: String?, beforeSeq: Long, end: Long): String? {
        // Un nombre puede tener varios hookId (contenedores): gana el más reciente de todos.
        return ctx.hookIds(hookId).mapNotNull { h ->
            var b = beforeSeq
            var found: Pair<Long, String>? = null
            while (found == null) {
                val rows = ctx.store.hooksBefore(ctx.sid, b, 0, 64, "state", h, obj)
                for (r in rows) {
                    b = r.seq
                    val dec = ctx.decode(r) ?: continue
                    if (dec.raw == raw) { found = r.seq to dec.e.value; break }
                }
                if (rows.size < 64 || System.nanoTime() > end) break  // con el plazo vencido: lo encontrado hasta aquí
            }
            found
        }.maxByOrNull { it.first }?.second
    }

    /** ¿Queda por delante de [after] alguna fila de esas vigilancias (y objeto)? Solo mira (sin decodificar). */
    private fun matchingRemains(store: SessionStore, sid: Long, after: Long, hookIds: Set<Int>, obj: Long?): Boolean {
        var c = after
        while (true) {
            val pg = store.hooks(sid, c, 128, "state")
            if (pg.isEmpty()) return false
            if (pg.any { it.hook.hookId in hookIds && (obj == null || it.hook.objId == obj) }) return true
            c = pg.last().seq
        }
    }

    fun historyJson(
        store: SessionStore, sid: Long, d: Deobfuscator?, id: String, obj: Long?, after: Long, limit: Int,
        deadlineMs: Long = SCAN_MS, page: Int = PAGE, bootWallMs: Long = bootWallNow(),
    ): String {
        val ctx = Ctx(store, sid, d, bootWallMs)
        val hookIds = ctx.defs.values.filter { it.category == "state" && ctx.id(it.hookId) == id }.map { it.hookId }.toSet()
        val max = limit.coerceAtLeast(0)
        val end = System.nanoTime() + deadlineMs * 1_000_000
        val rows = ArrayList<Event>()
        val seen = HashMap<Triple<Int, Long, String?>, String>()
        var cursor = after
        var truncated = false
        var cut: String? = null  // por qué se cortó: "limite" (hay más filas) o "tiempo" (plazo, con filas sin leer)
        var next: Long? = null
        scan@ while (hookIds.isNotEmpty()) {
            val pg = store.hooks(sid, cursor, page, "state")
            if (pg.isEmpty()) break
            for (r in pg) {
                if (r.hook.hookId !in hookIds || (obj != null && r.hook.objId != obj)) { cursor = r.seq; continue }
                if (rows.size >= max) { truncated = true; cut = "limite"; next = rows.lastOrNull()?.seq ?: after; break@scan }
                cursor = r.seq
                val dec = ctx.decode(r) ?: continue
                val key = Triple(ctx.canon(dec.e.hookId), dec.e.obj, dec.raw)
                val prev = seen[key] ?: lookback(ctx, dec.e.hookId, dec.e.obj, dec.raw, r.seq, end)
                seen[key] = dec.e.value
                rows += dec.e.copy(prev = prev)
            }
            if (System.nanoTime() > end) { if (matchingRemains(store, sid, cursor, hookIds, obj)) { truncated = true; cut = "tiempo" }; break }
        }
        val body = rows.joinToString(",") { e ->
            "{\"seq\":${e.seq},\"ts\":${e.ts},\"tid\":${e.tid},\"obj\":${e.obj},\"owner\":${Json.quote(e.owner)},\"field\":${Json.quote(e.field)}," +
                "\"prev\":${Json.quote(e.prev)},\"value\":${Json.quote(e.value)},\"grouped\":${e.grouped},\"initial\":${e.initial}," +
                "\"writer\":${Json.quote(e.writer)}" +
                (if (e.bytes) ",\"diff\":[" + byteRuns(unhex(e.prev), unhex(e.value) ?: ByteArray(0)).joinToString(",") {
                    "{\"off\":${it.off},\"old\":\"${it.old}\",\"new\":\"${it.new}\"}" } + "]" else "") + "}"
        }
        return "{\"sessionId\":$sid,\"id\":${Json.quote(id)},\"rows\":[$body],\"next\":${next ?: cursor},\"truncated\":$truncated,\"cut\":${Json.quote(cut)}}"
    }

    private class Hit(val e: Event, val where: String)

    /**
     * Recorre el historial en páginas hacia adelante desde `after` (sin cargar la sesión); `matches` se corta en `limit`, `total` cuenta las del rango escaneado.
     * `first` y `total` valen solo para el rango escaneado (`after`..`scannedTo`); con `truncated` se reanuda con `after = scannedTo`.
     * El anterior sale del último valor visto por clave (acotado a `seenCap` caracteres) o, si falta, de la búsqueda hacia atrás acotada.
     * En filas nativas (bytes) también coincide la codificación hex del UTF-8 del texto.
     */
    fun searchJson(
        store: SessionStore, sid: Long, d: Deobfuscator?, text: String, ignoreCase: Boolean, limit: Int,
        deadlineMs: Long = SCAN_MS, page: Int = PAGE, after: Long = 0, seenCap: Int = SEEN_CHARS, bootWallMs: Long = bootWallNow(),
    ): String {
        val ctx = Ctx(store, sid, d, bootWallMs)
        val max = limit.coerceAtLeast(1)
        val end = System.nanoTime() + deadlineMs * 1_000_000
        val matches = ArrayList<Hit>()
        val first = LinkedHashMap<String, Event>()
        val seen = LinkedHashMap<Triple<Int, Long, String?>, String>()
        var seenChars = 0
        var evicted = false
        val needle = text.toByteArray(Charsets.UTF_8)
        var total = 0
        var cursor = after
        var truncated = false
        fun has(s: String?) = s != null && s.contains(text, ignoreCase)
        // Filas nativas: el valor es hex (recortado); el texto coincide solo con bytes enteros y, como hex literal, solo alineado a byte.
        val hexNeedle = if (text.length % 2 == 0 && text.isNotEmpty() && text.all { it in "0123456789abcdefABCDEF" }) unhex(text) else null
        fun hasHex(s: String?): Boolean {
            if (s == null || text.length % 2 != 0) return false
            var i = s.indexOf(text, 0, true)
            while (i >= 0) { if (i % 2 == 0) return true; i = s.indexOf(text, i + 1, true) }
            return false
        }
        fun inBytes(v: WireValue?, nd: ByteArray?): Boolean {
            if (v !is WireValue.Bytes || nd == null || nd.isEmpty()) return false
            val a = v.data
            for (i in 0..a.size - nd.size) { var k = 0; while (k < nd.size && a[i + k] == nd[k]) k++; if (k == nd.size) return true }
            return false
        }
        scan@ while (true) {
            val pg = store.hooks(sid, cursor, minOf(page, 128), "state")
            if (pg.isEmpty()) break
            for (r in pg) {
                val dec = ctx.decode(r)
                if (dec == null) { cursor = r.seq; continue }
                val e0 = dec.e
                val key = Triple(ctx.canon(e0.hookId), e0.obj, dec.raw)
                val prev = seen.remove(key)?.also { seenChars -= it.length }
                    ?: if (after > 0 || evicted) lookback(ctx, e0.hookId, e0.obj, dec.raw, r.seq, end) else null
                val e = e0.copy(prev = prev)
                seen[key] = e.value
                seenChars += e.value.length
                while (seenChars > seenCap && seen.isNotEmpty()) {
                    val it = seen.entries.iterator(); seenChars -= it.next().value.length; it.remove(); evicted = true
                }
                val where = when {
                    if (e.bytes) inBytes(r.hook.values[0], needle) || inBytes(r.hook.values[0], hexNeedle) else has(e.value) -> "nuevo"
                    // el anterior nativo es el hex mostrado: misma regla que el nuevo (bytes UTF-8 del texto o hex alineado)
                    if (e.bytes) hasHex(e.prev) || inBytes(unhex(e.prev)?.let { WireValue.Bytes(it, false, it.size.toLong()) }, needle) else has(e.prev) -> "anterior"
                    has(e.id) || has(e.owner) || has(e.field) || has(e.writer) -> "nombre"
                    else -> { cursor = r.seq; continue }
                }
                // Una más que limit: el tramo de esta llamada acaba en la última devuelta (after = scannedTo sigue sin perder
                // ninguna; total y first son de ese tramo, así que sumarlos entre llamadas no cuenta dos veces).
                if (matches.size >= max) { truncated = true; break@scan }
                cursor = r.seq
                total++
                if (where == "nuevo") first.putIfAbsent(e.id, e)
                matches += Hit(e, where)
            }
            if (System.nanoTime() > end) { truncated = store.hooks(sid, cursor, 1, "state").isNotEmpty(); break }
        }
        val m = matches.joinToString(",") { h ->
            val e = h.e; val w = h.where
            "{\"seq\":${e.seq},\"ts\":${e.ts},\"id\":${Json.quote(e.id)},\"obj\":${e.obj},\"owner\":${Json.quote(e.owner)},\"field\":${Json.quote(e.field)}," +
                "\"value\":${Json.quote(e.value)},\"prev\":${Json.quote(e.prev)},\"writer\":${Json.quote(e.writer)},\"where\":\"$w\"}"
        }
        val f = first.values.joinToString(",") { e ->
            "{\"id\":${Json.quote(e.id)},\"seq\":${e.seq},\"ts\":${e.ts},\"obj\":${e.obj},\"field\":${Json.quote(e.field)}," +
                "\"value\":${Json.quote(e.value)},\"writer\":${Json.quote(e.writer)},\"where\":\"nuevo\"}"
        }
        return "{\"sessionId\":$sid,\"query\":${Json.quote(text)},\"matches\":[$m],\"first\":[$f],\"total\":$total,\"truncated\":$truncated,\"scannedTo\":$cursor}"
    }

    /**
     * Valor completo guardado del evento de estado [seq], servido por trozos (sin recorte): [offset] byte inicial, [limit]
     * bytes (<=16384). `total` = bytes del valor guardado (con `--full`, hasta el tope del agente). Cadena -> encoding text,
     * byte[] -> hex. `more` = quedan bytes. En text el trozo no parte caracteres UTF-8: `len` puede ser menor que [limit]
     * y el siguiente trozo (desde `offset + len`) trae el carácter entero; con [limit] < 4, un trozo puede pasarse hasta 3 bytes.
     */
    fun valueChunk(store: SessionStore, sid: Long, seq: Long, offset: Int, limit: Int): String {
        val row = store.hooks(sid, seq - 1, 1, "state").firstOrNull()?.takeIf { it.seq == seq }
            ?: return "{\"sessionId\":$sid,\"seq\":$seq,\"error\":${Json.quote("no existe ese evento de estado en la sesión")}}"
        val v = row.hook.values.firstOrNull()
        val bytes: ByteArray; val encoding: String
        when (v) {
            is WireValue.Str -> { bytes = v.text.toByteArray(Charsets.UTF_8); encoding = "text" }
            is WireValue.Bytes -> { bytes = v.data; encoding = "hex" }
            else -> return "{\"sessionId\":$sid,\"seq\":$seq,\"error\":${Json.quote("ese valor no es una cadena ni bytes")}}"
        }
        val total = bytes.size
        val off = offset.coerceIn(0, total)
        var end = minOf(off.toLong() + limit, total.toLong()).toInt()
        if (encoding == "text" && end < total) {
            val cut = TextCut.utf8End(bytes, off, end)
            // sin recorte posible (el trozo es un solo carácter incompleto, limit < 4): se alarga hasta completarlo
            end = if (cut < end) cut else { var e = end; while (e < total && (bytes[e].toInt() and 0xC0) == 0x80) e++; e }
        }
        val slice = bytes.copyOfRange(off, end)
        val chunk = if (encoding == "text") String(slice, Charsets.UTF_8) else hexOf(slice, 0, slice.size)
        return "{\"sessionId\":$sid,\"seq\":$seq,\"total\":$total,\"offset\":$off,\"len\":${slice.size}," +
            "\"encoding\":\"$encoding\",\"chunk\":${Json.quote(chunk)},\"more\":${end < total}}"
    }
}
