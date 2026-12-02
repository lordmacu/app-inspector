package com.lordmacu.inspector.ui.bubble

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.memory.RepoMemorySource
import com.lordmacu.inspector.wire.HeapRef
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.CoroutineScope

/** Pila de objetos abiertos (ruta de migas) observable; [pageObj] = otra página del mismo objeto (arreglos). */
internal class ObjectBrowser {
    private var nav = ObjectNav()
    var current by mutableStateOf<HeapObj?>(null); private set
    var pageObj by mutableStateOf<HeapObj?>(null)
    var path by mutableStateOf(""); private set
    val shown: HeapObj? get() = pageObj ?: current

    fun reset() { nav = ObjectNav(); sync() }
    fun push(o: HeapObj, via: String?) { nav.push(o, via); sync() }
    fun back(): Boolean { if (nav.back() == null) return false; sync(); return true }
    private fun sync() { current = nav.current; pageObj = null; path = nav.pathText }
}

/** Un objeto navegable con sus pedidos (abrir campo, cambiar de página, "Retenido por"). */
internal class ObjectSession(scope: CoroutineScope) {
    val browser = ObjectBrowser()
    val step = Slot<HeapObj>(scope)
    val refs = Slot<List<HeapRef>>(scope)
    var stepVia: String? = null
    /** Aviso y pausa de la carga inicial (estáticos con varias copias, "Ver estado actual"). */
    var notice by mutableStateOf<String?>(null)
    var pauseNs by mutableStateOf(0L)
    var stepPage = false

    fun openField(src: RepoMemorySource, o: HeapObj, index: Int, via: String) {
        stepVia = via; stepPage = false
        step.loader.start { src.openField(o.handle, index) }
    }

    fun openHandle(src: RepoMemorySource, handle: Long, via: String) {
        stepVia = via; stepPage = false
        step.loader.start { src.open(handle) }
    }

    fun page(src: RepoMemorySource, o: HeapObj, from: Int) {
        stepPage = true
        step.loader.start { src.openField(o.handle, null, from) }
    }
}

/** Subvista Objetos: instancias de una clase, o el objeto/estáticos que se abrió desde otra parte. */
@Composable
internal fun MemoryObjectView(env: MemEnv, st: MemoryUiState) {
    val req = st.objReq
    if (req == null) {
        Text("Elige una clase en Clases (Instancias o Estáticos), o abre un objeto desde Texto o Capturas.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
        return
    }
    LaunchedEffect(req) {
        if (st.loadedFor == req) return@LaunchedEffect
        st.loadedFor = req
        when (req) {
            is ObjReq.Instances -> st.inst.loader.start({ it.isEmpty() }) { env.source.instances(req.classSig) }
            is ObjReq.Statics -> st.first.loader.start { env.source.statics(req.classSig).also { r -> st.os.notice = staticsNotice(r.total, r.truncated); st.os.pauseNs = r.pauseNs } }
            is ObjReq.Handle -> st.first.loader.start { env.source.open(req.handle).also { r -> st.os.pauseNs = r.pauseNs } }
            is ObjReq.Obj -> { st.os.pauseNs = req.pauseNs; st.browser.push(req.obj, null) }
        }
    }
    // La carga inicial (estáticos / handle) entra a la pila al llegar.
    LaunchedEffect(st.first.state) {
        (st.first.state as? MemState.Data)?.let { st.browser.push(it.value, null); st.first.state = MemState.Idle }
    }
    if (st.browser.current != null) {
        HeapObjectScreen(env, st.os) {
            // Raíz: con una lista de instancias se vuelve a ella; si no, a Clases.
            if (req is ObjReq.Instances) st.browser.reset() else st.sub = MemSub.CLASES
        }
        return
    }
    Column(Modifier.fillMaxSize()) {
        when (req) {
            is ObjReq.Instances -> {
                Text("Instancias de ${req.classSig.substringAfterLast('.')}", fontSize = 12.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(horizontal = 8.dp))
                StateView(st.inst.state, { st.inst.loader.cancel() }, "No hay instancias vivas de esta clase") { list, info ->
                    info?.let { Notice(it) }
                    LazyColumn(Modifier.fillMaxWidth()) {
                        itemsIndexed(list) { _, o ->
                            ClickRow("${typeName(o.classSig, env.names)}@${Integer.toHexString(o.hash)} · ${formatBytes(o.size)}", { st.browser.push(o, null) })
                        }
                    }
                }
            }
            else -> {
                StateView(st.first.state, { st.first.loader.cancel() }) { _, _ -> }
                TextButton(onClick = { st.sub = MemSub.CLASES }) { Text("← Volver") }
            }
        }
    }
}

private const val FIELD_PAGE = 512

/** Cabecera, campos (tocar uno objeto/arreglo lo abre) y "Retenido por" de un objeto; la usan Objetos, Capturas y "Ver estado actual". */
@Composable
internal fun HeapObjectScreen(env: MemEnv, os: ObjectSession, onExit: () -> Unit) {
    val o = os.browser.shown ?: return
    val names = env.names
    LaunchedEffect(os.step.state) {
        (os.step.state as? MemState.Data)?.let {
            if (os.stepPage) os.browser.pageObj = it.value else os.browser.push(it.value, os.stepVia)
            os.step.state = MemState.Idle
        }
    }
    LaunchedEffect(o.handle) { os.refs.loader.cancel() }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { if (!os.browser.back()) onExit() }) { Text("← Volver") }
            Text(os.browser.path, fontFamily = FontFamily.Monospace, fontSize = 11.sp, maxLines = 2, modifier = Modifier.weight(1f))
        }
        Text(
            if (o.statics) staticsHeader(o, names)
            else "${typeName(o.classSig, names)}@${Integer.toHexString(o.hash)} · ${formatBytes(o.size)}" + (o.arrayLen?.let { " · $it elementos" } ?: ""),
            fontSize = 13.sp, modifier = Modifier.padding(horizontal = 8.dp),
        )
        os.notice?.let { Notice(it) }
        if (os.pauseNs > 0) Notice("pausa de la app: ${(os.pauseNs + 500_000) / 1_000_000} ms")
        if (!o.statics) {
            Row {
                Button(onClick = { os.refs.loader.start({ it.isEmpty() }) { env.source.referrers(o.handle) } }, enabled = os.refs.state != MemState.Loading) { Text("Retenido por") }
            }
            if (os.refs.state != MemState.Idle) {
                Column(Modifier.heightIn(max = 170.dp).verticalScroll(rememberScrollState())) {
                    StateView(os.refs.state, { os.refs.loader.cancel() }, "Nada lo retiene ahora mismo (el recolector podría liberarlo)") { refs, info ->
                        info?.let { Notice(it) }
                        refs.forEach { r ->
                            if (r.handle != 0L) ClickRow(refLine(r, names), { os.openHandle(env.source, r.handle, refLine(r, names).substringBefore(" ·")) }, 11)
                            else Text(refLine(r, names), fontSize = 11.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
                        }
                    }
                }
            }
        }
        StateView(os.step.state, { os.step.loader.cancel() }) { _, _ -> }
        val isArr = o.arrayLen != null && !o.statics
        val size = if (isArr) MemoryLimits.ARRAY_PAGE else FIELD_PAGE
        val hasNext = if (isArr) o.from + size < (o.arrayLen ?: 0) else o.fields.size >= FIELD_PAGE
        if (o.from > 0 || hasNext) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { os.page(env.source, o, maxOf(0, o.from - size)) }, enabled = o.from > 0) { Text("‹ Anterior") }
                Text("${o.from + 1}–${o.from + o.fields.size}" + (o.arrayLen?.let { " de $it" } ?: ""), fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { os.page(env.source, o, o.from + size) }, enabled = hasNext) { Text("Siguiente ›") }
            }
        }
        if (o.fields.isEmpty()) Text(if (o.statics) "Esta clase no declara estáticos." else "Sin campos.", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            itemsIndexed(o.fields) { i, f ->
                val openable = f.value is WireValue.Obj || f.value is WireValue.Arr
                val txt = fieldLine(f, names)
                if (openable) ClickRow(txt, { os.openField(env.source, o, o.from + i, f.name) })
                else Text(txt, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 15.sp, modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp))
            }
        }
    }
}
