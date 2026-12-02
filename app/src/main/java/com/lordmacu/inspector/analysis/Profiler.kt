package com.lordmacu.inspector.analysis

import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.util.Json
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.Locale

object Profiler {
    const val PAGE = 20_000

    /**
     * Árbol de llamadas de la sesión leyendo los eventos por páginas de [PAGE] (fuera del hilo principal), todo o
     * [seqRange] y/o solo el hilo [tid]. [mainTid] limita los marcos largos (para tirones) al hilo principal.
     */
    suspend fun forSession(
        store: SessionStore, sessionId: Long, seqRange: LongRange? = null, tid: Int? = null, mainTid: Int? = null,
        isCancelled: () -> Boolean = { false }, progress: (Float) -> Unit = {},
    ): Profile = withContext(Dispatchers.IO) {
        val b = CallTreeBuilder(mainTid = mainTid)
        val total = store.maxSeq(sessionId, "events").coerceAtLeast(1)
        var after = (seqRange?.first ?: 1L) - 1
        val last = seqRange?.last ?: Long.MAX_VALUE
        loop@ while (true) {
            if (isCancelled()) throw CancellationException("perfil cancelado")
            val page = store.events(sessionId, after, PAGE)
            if (page.isEmpty()) break
            for (e in page) {
                if (e.seq > last) break@loop
                val m = e.message
                if (tid == null || (m is AgentMessage.Enter && m.tid == tid) || (m is AgentMessage.Exit && m.tid == tid)) b.feed(e.seq, m)
            }
            after = page.last().seq
            progress((after.toFloat() / total).coerceIn(0f, 1f))
            yield()
        }
        b.finish()
    }
}

/** JSON de `profile` y `jank`: acotado (top de métodos, 3 niveles, pocos hijos por nodo y pocos hilos). */
object ProfileJson {
    const val MAX_THREADS = 8
    const val MAX_CHILDREN = 10
    const val MAX_JANKS = 200
    private const val DEPTH = 3

    private fun ms(ns: Long) = String.format(Locale.ROOT, "%.2f", ns / 1e6)

    fun warning(p: Profile): String? = listOfNotNull(
        "El árbol se recortó: hay demasiados métodos distintos y lo nuevo va junto en «otros»".takeIf { p.othersNode != null },
        "Faltan ${p.framesDropped} marcos largos para localizar tirones".takeIf { p.framesDropped > 0 },
    ).joinToString(". ").ifEmpty { null }

    fun profile(
        p: Profile, methods: Map<Long, AgentMessage.MethodDef>, threads: Map<Int, String>, names: NameResolver, top: Int, warning: String?,
        appPkg: String? = null, appOnly: Boolean = false,
    ): ByteArray {
        fun name(k: Long) = methods[k]?.let { names.method(it) } ?: "#$k"
        val kids = p.nodes.filter { it.parent >= 0 && it.id != p.othersNode }.groupBy { it.parent }
        fun node(n: CallNode, level: Int): String {
            val ch = if (level >= DEPTH) emptyList() else (kids[n.id] ?: emptyList()).sortedByDescending { it.totalNs }.take(MAX_CHILDREN)
            return "{\"method\":${Json.quote(name(n.key))},\"calls\":${n.calls},\"totalMs\":${ms(n.totalNs)},\"selfMs\":${ms(n.selfNs)}," +
                "\"open\":${n.open},\"children\":[${ch.joinToString(",") { node(it, level + 1) }}]}"
        }
        val roots = p.nodes.filter { it.parent < 0 && it.id != p.othersNode }.groupBy { it.tid }
        val th = roots.entries.sortedByDescending { e -> e.value.sumOf { it.totalNs } }.take(MAX_THREADS).joinToString(",") { (tid, rs) ->
            "{\"tid\":$tid,\"name\":${Json.quote(threads[tid] ?: "")},\"roots\":[${rs.sortedByDescending { it.totalNs }.take(MAX_CHILDREN).joinToString(",") { node(it, 1) }}]}"
        }
        // Heurística: asume applicationId == paquete del código (sufijo debug, namespace distinto o módulos de librería quedan fuera).
        // Con R8 y sin mapping el código de la app sigue ofuscado: no cuenta como app y `--app` devuelve vacío.
        val appKeys: Set<Long> = if (appPkg == null) emptySet() else p.methods.keys.filter { name(it).startsWith("$appPkg.") }.toSet()
        fun isApp(k: Long) = k in appKeys
        // el código de la app primero (el ruido de librerías ofuscadas lo taparía); dentro de cada grupo, por tiempo propio
        val topRows = p.methods.values.filter { !appOnly || isApp(it.key) }.sortedWith(compareByDescending<MethodStat> { isApp(it.key) }.thenByDescending { it.selfNs })
            .take(top).joinToString(",") {
            "{\"method\":${Json.quote(name(it.key))},\"app\":${isApp(it.key)},\"calls\":${it.calls},\"totalMs\":${ms(it.totalNs)},\"selfMs\":${ms(it.selfNs)},\"maxMs\":${ms(it.maxNs)}}"
        }
        return "{\"warning\":${warning?.let { Json.quote(it) } ?: "null"},\"methods\":[$topRows],\"threads\":[$th]}".toByteArray()
    }

    fun jank(mainTid: Int, janks: List<Jank>, methods: Map<Long, AgentMessage.MethodDef>, names: NameResolver, warning: String?): ByteArray =
        ("{\"mainTid\":$mainTid,\"warning\":${warning?.let { Json.quote(it) } ?: "null"},\"janks\":[" +
            janks.take(MAX_JANKS).joinToString(",") { j ->
                val r = j.responsibleKey?.let { k -> Json.quote(methods[k]?.let { names.method(it) } ?: "#$k") } ?: "null"
                "{\"startTs\":${j.startTs},\"durMs\":${ms(j.endTs - j.startTs)},\"responsible\":$r,\"source\":${j.source},\"unclosed\":${j.unclosed}}"
            } + "]}").toByteArray()
}
