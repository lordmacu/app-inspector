package com.lordmacu.inspector.ui.bubble

import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.screens.ScreenSpan
import com.lordmacu.inspector.screens.UiMark
import com.lordmacu.inspector.store.HookRow
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue

/**
 * Una fila de la línea de tiempo de Pantallas. [tapNote]: "tras clic en X" (medido: un `ui.click` justo antes) o
 * null = sin clic medido cerca. No se infiere nada de toques de Compose (ver [screenRows]).
 */
internal data class ScreenRow(
    val span: ScreenSpan, val indent: Int, val title: String, val kindLabel: String, val ago: String, val duration: String,
    val tapNote: String?,
) {
    val open get() = span.endTs == null
}

private const val NS_MS = 1_000_000L

/** Ventana de la inferencia "toque → navegación": el cambio ocurre hasta 700 ms después del toque. */
internal const val TAP_NAV_WINDOW_NS = 700 * NS_MS

/** Un clic de Views cuyo listener hace `navigate` dentro de `onClick`: el tramo abre unos ms ANTES de que el gancho `ui.click` quede escrito. */
private const val TAP_LATE_NS = 150 * NS_MS

/** "hace 3 s", "hace 2 min", "hace 1 h". */
internal fun relativeTime(deltaNs: Long): String {
    val s = deltaNs / (1000 * NS_MS)
    return when {
        s < 1 -> "ahora"
        s < 60 -> "hace $s s"
        s < 3600 -> "hace ${s / 60} min"
        else -> "hace ${s / 3600} h"
    }
}

internal fun durationText(ns: Long): String {
    val ms = ns / NS_MS
    return when {
        ms < 1000 -> "$ms ms"
        ms < 60_000 -> "${ms / 1000} s"
        ms < 3_600_000 -> "${ms / 60_000} min"
        else -> "${ms / 3_600_000} h"
    }
}

internal fun kindLabel(k: ScreenKind) = when (k) {
    ScreenKind.ACTIVITY -> "Activity"
    ScreenKind.FRAGMENT -> "Fragment"
    ScreenKind.NAV -> "Ruta"
    ScreenKind.DIALOG -> "Diálogo"
    ScreenKind.WINDOW -> "Ventana"
    ScreenKind.A11Y -> "Accesibilidad"
}

/** Nombre completo mostrado: con mapping, el real; rutas, ventanas y accesibilidad ya vienen legibles. */
internal fun screenFullName(s: ScreenSpan, names: NameResolver): String = when (s.kind) {
    ScreenKind.ACTIVITY, ScreenKind.FRAGMENT, ScreenKind.DIALOG -> names.dotted(s.name)
    else -> s.name
}

internal fun screenTitle(s: ScreenSpan, names: NameResolver): String = screenFullName(s, names).let {
    if (s.kind == ScreenKind.NAV) it else it.substringAfterLast('.')
}

/**
 * Filas en el orden dado, con sangría por nivel de padre (Fragment/Ruta/Diálogo bajo su Activity), "hace N s" desde el inicio y
 * duración. [now] y las marcas de tiempo van en ns del mismo reloj. [clicks] = (ts, listener) de `ui.click` medidos: una Activity,
 * Fragment, diálogo o ruta que abre ≤ 0,7 s después lleva "tras clic en X" (medido). Medido en el emulador (2026-12-01): un
 * toque real en un botón de Compose solo produce TYPE_WINDOW_CONTENT_CHANGED (igual que cualquier animación), sin
 * VIEW_CLICKED ni TOUCH_INTERACTION; no hay señal utilizable, así que NO se infiere "toque → navegación" (sería una conjetura).
 */
internal fun screenRows(
    spans: List<ScreenSpan>, names: NameResolver, now: Long, clicks: List<Pair<Long, String?>> = emptyList(),
): List<ScreenRow> {
    val levels = HashMap<Long, Int>()
    return spans.map { s ->
        val level = s.parentId?.let { levels[it] }?.plus(1) ?: 0
        levels[s.id] = level
        ScreenRow(
            s, level, screenTitle(s, names), kindLabel(s.kind), relativeTime(now - s.startTs),
            s.endTs?.let { durationText(it - s.startTs) } ?: "en curso",
            if (s.kind == ScreenKind.A11Y || s.kind == ScreenKind.WINDOW) null
            else clicks.lastOrNull { isTapBefore(it.first, s.startTs) }?.let { "tras clic en ${it.second ?: "una vista"}" },
        )
    }
}

internal fun isTapBefore(tap: Long, spanStart: Long) = spanStart - tap in -TAP_LATE_NS..TAP_NAV_WINDOW_NS

/** "Ahora: DetalleFragment · ruta detalle/{id} · diálogo AvisoDialog" con lo abierto; sin nada abierto lo dice. */
internal fun nowText(open: List<ScreenSpan>, names: NameResolver): String {
    val o = open.filter { it.endTs == null }
    fun last(k: ScreenKind) = o.lastOrNull { it.kind == k }
    val main = last(ScreenKind.FRAGMENT) ?: last(ScreenKind.ACTIVITY) ?: return "Ahora: sin pantalla abierta"
    return buildString {
        append("Ahora: ").append(screenTitle(main, names))
        last(ScreenKind.NAV)?.let { append(" · ruta ").append(it.name) }
        last(ScreenKind.DIALOG)?.let { append(" · diálogo ").append(screenTitle(it, names)) }
    }
}

/** Un toque de Views con el listener que lo manejó (del gancho `ui.click`), si se pudo correlacionar. */
internal data class TapRow(val mark: UiMark, val listener: String?, val viewHint: String?, val view: Follow? = null)

/**
 * Correlación marca ↔ gancho: la marca de accesibilidad llega DESPUÉS del listener, así que se toma el ÚLTIMO `ui.click`
 * (o `ui.longclick`) con ts <= ts de la marca y a menos de [maxGapNs]; cada gancho se usa una sola vez.
 */
internal fun correlateTaps(
    taps: List<UiMark>, clicks: List<HookRow>, defs: Map<Int, AgentMessage.HookDef>, names: NameResolver,
    maxGapNs: Long = 2_000 * NS_MS,
): List<TapRow> {
    val hooks = clicks.filter { defs[it.hook.hookId]?.name.let { n -> n == "ui.click" || n == "ui.longclick" } }.sortedBy { it.hook.ts }
    val used = HashSet<Long>()
    return taps.map { m ->
        val h = hooks.lastOrNull { it.hook.ts <= m.ts && m.ts - it.hook.ts <= maxGapNs && it.seq !in used }
        if (h == null) {
            TapRow(m, null, null)
        } else {
            used += h.seq
            val v = h.hook.values
            val listener = (v.getOrNull(1) as? WireValue.Obj)?.let { names.cls(it.classSig) }
            val id = (v.getOrNull(2) as? WireValue.IntV)?.v?.takeIf { it != -1 && it != 0 }
            TapRow(m, listener, id?.let { "id 0x" + Integer.toHexString(it) }, (v.getOrNull(0) as? WireValue.Obj)?.let { Follow(it.hash, it.classSig) })
        }
    }
}

/** Lo que leen las pestañas Pantallas e Interfaz de la sesión (acotado: 400 tramos, de los que se muestran 200 sin Ventanas, 20 toques, 100 clics). */
internal class UiData(
    val spans: List<ScreenSpan>, val open: List<ScreenSpan>, val taps: List<UiMark>,
    val clicks: List<HookRow>, val defs: Map<Int, AgentMessage.HookDef>, val now: Long,
) {
    /** Qué cambió respecto a otro sondeo; `now` no cuenta (la lista solo se rehace si hay algo nuevo o pasó mucho tiempo). */
    val signature: List<Any?> by lazy {
        listOf(spans.size, spans.lastOrNull()?.id, spans.lastOrNull()?.endTs, open.map { it.id }, taps.lastOrNull()?.ts, clicks.lastOrNull()?.seq)
    }
}

/** `ui.click`/`ui.longclick` medidos: (instante, clase del listener real o null) para [screenRows]. */
internal fun UiData.clickEvidence(names: NameResolver): List<Pair<Long, String?>> =
    correlateClickHooks(clicks, defs, names)

internal fun correlateClickHooks(clicks: List<HookRow>, defs: Map<Int, AgentMessage.HookDef>, names: NameResolver): List<Pair<Long, String?>> =
    clicks.filter { defs[it.hook.hookId]?.name.let { n -> n == "ui.click" || n == "ui.longclick" } }.map { r ->
        r.hook.ts to (r.hook.values.getOrNull(1) as? WireValue.Obj)?.let { names.cls(it.classSig).substringAfterLast('.') }
    }

/** Id del nodo o, si no tiene, el del ancestro tocable más cercano (con su nodo): el id que realmente "identifica" el botón. */
internal fun effectiveId(s: com.lordmacu.inspector.ui.inspect.UiSnapshot, n: com.lordmacu.inspector.ui.inspect.UiNode):
    Pair<String, com.lordmacu.inspector.ui.inspect.UiNode>? {
    if (!n.viewId.isNullOrEmpty()) return n.viewId to n
    val up = com.lordmacu.inspector.ui.inspect.UiTree.ancestors(s, n.id).asReversed()
    val a = up.firstOrNull { it.clickable && !it.viewId.isNullOrEmpty() } ?: return null
    return a.viewId!! to a
}

/** Lectura bloqueante (hilo IO). `now` = uptime en ns, el reloj de las marcas y del agente. */
internal fun loadUiData(store: com.lordmacu.inspector.store.SessionStore, sessionId: Long): UiData {
    val src = StoreHookSource(store)
    return UiData(
        store.screens(sessionId, 400), store.openScreens(sessionId), store.recentTaps(sessionId, 20),
        src.tail(sessionId, 100, "ui", src.maxSeq(sessionId)), src.defs(sessionId),
        android.os.SystemClock.uptimeMillis() * 1_000_000,
    )
}
