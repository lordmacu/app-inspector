package com.lordmacu.inspector.query

import android.content.Context
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.service.InspectorConnection
import com.lordmacu.inspector.service.InspectorService
import com.lordmacu.inspector.store.SessionStores
import com.lordmacu.inspector.ui.inspect.UiSnapshotter
import com.lordmacu.inspector.ui.inspect.UiTree
import com.lordmacu.inspector.util.Json
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream

/** Error con mensaje para el usuario (en español); el servidor lo manda como `err <mensaje>`. */
class QueryException(message: String) : RuntimeException(message)

class QueryHandlers(private val context: Context, private val snapshotter: () -> UiSnapshotter?) {
    private fun service(): InspectorService =
        InspectorConnection.service.value ?: throw QueryException("el servicio del Inspector no está activo: abre la app Inspector")

    fun ui(pkg: String): ByteArray {
        val snap = (snapshotter() ?: throw QueryException("el servicio de accesibilidad no está listo")).take(pkg)
            ?: throw QueryException("la app $pkg no está en pantalla")
        return UiTree.toJson(snap).toByteArray()
    }

    fun screen(pkg: String): ByteArray {
        val svc = service()
        val live = svc.live.value[pkg]
        if (live == null && pkg !in SessionStores.knownPackages(context)) throw QueryException("no hay sesiones de $pkg")
        val store = svc.storeFor(pkg)
        val info = store.sessions().let { all -> if (live != null) all.firstOrNull { it.id == live.sessionId } else all.firstOrNull() }
            ?: throw QueryException("no hay sesiones de $pkg")
        val real: Deobfuscator? = runCatching { svc.mappingFor(pkg, info.versionName) }.getOrNull()
        fun realName(kind: ScreenKind, name: String): String =
            if (real == null || kind == ScreenKind.NAV || kind == ScreenKind.A11Y) name
            else real.realClass("L" + name.replace('.', '/') + ";").removePrefix("L").removeSuffix(";").replace('/', '.')
        fun span(s: com.lordmacu.inspector.screens.ScreenSpan) =
            "\"kind\":${Json.quote(s.kind.name.lowercase())},\"name\":${Json.quote(s.name)},\"realName\":${Json.quote(realName(s.kind, s.name))}"
        val spans = store.screens(info.id, 500)
        val sb = StringBuilder("{\"pkg\":").append(Json.quote(pkg)).append(",\"sessionId\":").append(info.id)
        sb.append(",\"current\":[").append(spans.filter { it.endTs == null }.joinToString(",") { "{${span(it)},\"since\":${it.startTs}}" })
        sb.append("],\"spans\":[").append(spans.takeLast(30).joinToString(",") {
            "{${span(it)},\"start\":${it.startTs},\"end\":${it.endTs ?: "null"}}"
        })
        sb.append("],\"taps\":[").append(store.recentTaps(info.id, 10).joinToString(",") {
            "{\"ts\":${it.ts},\"kind\":${Json.quote(if (it.kind == 2) "longclick" else "click")},\"cls\":${Json.quote(it.cls)}," +
                "\"viewId\":${Json.quote(it.viewId)},\"text\":${Json.quote(it.text)},\"bounds\":${Json.quote(it.bounds)},\"traceSeq\":${it.traceSeq}}"
        }).append("]}")
        return sb.toString().toByteArray()
    }

    fun mappingPut(pkg: String, version: String, input: InputStream, bytes: Long): ByteArray {
        var read = 0L
        val bounded = object : InputStream() {
            override fun read(): Int = if (read >= bytes) -1 else input.read().also { if (it >= 0) read++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (read >= bytes) return -1
                val n = input.read(b, off, minOf(len.toLong(), bytes - read).toInt())
                if (n > 0) read += n
                return n
            }
        }
        val classes = try { service().saveMapping(pkg, version, bounded, QueryProtocol.MAX_MAPPING_BYTES) }
        catch (e: IllegalArgumentException) { throw QueryException("mapping rechazado: ${e.message}") }
        if (read < bytes) throw QueryException("mapping incompleto: llegaron $read de $bytes bytes")
        return "{\"pkg\":${Json.quote(pkg)},\"version\":${Json.quote(version)},\"classes\":$classes}".toByteArray()
    }

    fun launch(pkg: String, trace: Boolean): ByteArray {
        // Solo espera al enlace con el servicio: el arranque de la app sigue en el controlador (estado en `screen`/la burbuja).
        runBlocking {
            withTimeoutOrNull(5_000) { InspectorConnection.launch(context, pkg, trace) }
        }
        return "{\"pkg\":${Json.quote(pkg)},\"trace\":$trace,\"started\":true}".toByteArray()
    }
}
