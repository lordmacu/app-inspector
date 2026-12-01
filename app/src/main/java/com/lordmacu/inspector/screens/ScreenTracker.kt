package com.lordmacu.inspector.screens

import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.WireValue

/**
 * Arma la línea de tiempo de pantallas con los ganchos `screen`. Los tramos se identifican por el objeto
 * (hash de identidad), no por el orden: el `pause` de A que llega después del `resume` de B cierra A y deja B.
 * No es seguro entre hilos: el almacén lo usa dentro de una transacción.
 */
class ScreenTracker(startId: Long = 1) {
    private val names = HashMap<Int, String>()
    private val open = LinkedHashMap<Long, ScreenSpan>()  // por id, en orden de apertura
    private val navStacks = HashMap<Long, MutableList<String>>()  // pila de destinos por objeto Activity (0 = sin Activity)
    private var nextId = startId

    /** Mayor `ts` visto: con él se cierran los tramos abiertos al terminar la sesión. */
    var lastTs = 0L
        private set

    fun onDef(def: AgentMessage.HookDef) { names[def.hookId] = def.name }

    fun current(): List<ScreenSpan> {
        val act = currentActivity()
        val inAct = open.values.filter { act != null && it.parentId == act.id }
        val main = inAct.lastOrNull { it.kind == ScreenKind.NAV } ?: inAct.lastOrNull { it.kind == ScreenKind.FRAGMENT } ?: act
        return listOfNotNull(main, open.values.lastOrNull { it.kind == ScreenKind.DIALOG })
    }

    fun closeAll(ts: Long, traceSeq: Long): List<ScreenChange> {
        val out = open.keys.map { ScreenChange.Close(it, ts, traceSeq) }
        open.clear(); navStacks.clear()
        return out
    }

    fun feed(hook: AgentMessage.Hook, traceSeq: Long): List<ScreenChange> {
        val name = names[hook.hookId] ?: return emptyList()
        if (hook.ts > lastTs) lastTs = hook.ts
        val out = ArrayList<ScreenChange>()
        val v = hook.values
        val (cls, obj) = identity(v.firstOrNull())
        val ts = hook.ts
        fun open(kind: ScreenKind, n: String, o: Long, parent: Long?): ScreenSpan {
            val s = ScreenSpan(nextId++, kind, n, o, parent, ts, null, traceSeq, null)
            open[s.id] = s; out += ScreenChange.Open(s)
            return s
        }
        fun close(s: ScreenSpan) { if (open.remove(s.id) != null) out += ScreenChange.Close(s.id, ts, traceSeq) }
        fun find(kind: ScreenKind, o: Long) = open.values.lastOrNull { it.kind == kind && it.objId == o }
        fun closeChildren(id: Long, kinds: Set<ScreenKind>) {
            for (c in open.values.filter { it.parentId == id && it.kind in kinds }) { closeChildren(c.id, kinds); close(c) }
        }
        val mutable = setOf(ScreenKind.FRAGMENT, ScreenKind.NAV)
        val all = ScreenKind.entries.toSet()
        when (name) {
            "activity.resume" -> if (cls != null && find(ScreenKind.ACTIVITY, obj) == null) {
                val a = open(ScreenKind.ACTIVITY, cls, obj, null)
                // El destino de navegación no se vuelve a anunciar al reanudar: se reabre el de la pila.
                navStacks[obj]?.lastOrNull()?.let { open(ScreenKind.NAV, it, 0, a.id) }
            }
            "activity.pause" -> find(ScreenKind.ACTIVITY, obj)?.let { closeChildren(it.id, mutable); close(it) }
            "activity.destroy" -> find(ScreenKind.ACTIVITY, obj)?.let {
                closeChildren(it.id, all); close(it); navStacks.remove(obj)
            }
            "fragment.resume" -> if (cls != null && find(ScreenKind.FRAGMENT, obj) == null) {
                open(ScreenKind.FRAGMENT, cls, obj, currentActivity()?.id)
            }
            "fragment.pause" -> find(ScreenKind.FRAGMENT, obj)?.let { closeChildren(it.id, all); close(it) }
            "dialog.show" -> if (cls != null && v.getOrNull(1) != WireValue.BoolV(true) && find(ScreenKind.DIALOG, obj) == null) {
                open(ScreenKind.DIALOG, cls, obj, currentActivity()?.id)
            }
            "dialog.dismiss" -> if (v.getOrNull(1) != WireValue.BoolV(false)) find(ScreenKind.DIALOG, obj)?.let { close(it) }
            "window.add" -> if (cls != null && find(ScreenKind.WINDOW, obj) == null) {
                val title = (v.getOrNull(2) as? WireValue.Str)?.text.orEmpty()
                open(ScreenKind.WINDOW, title.ifEmpty { cls }, obj, currentActivity()?.id)
            }
            "window.remove" -> find(ScreenKind.WINDOW, obj)?.let { close(it) }
            "nav.push" -> {
                val act = currentActivity(); val dest = destination(v)
                val stack = navStacks.getOrPut(act?.objId ?: 0) { ArrayList() }
                open.values.lastOrNull { it.kind == ScreenKind.NAV && it.parentId == act?.id }?.let { close(it) }
                stack += dest.first
                open(ScreenKind.NAV, dest.first, dest.second, act?.id)
            }
            "nav.pop" -> {
                val act = currentActivity(); val dest = destination(v)
                val stack = navStacks[act?.objId ?: 0] ?: return out
                val i = stack.lastIndexOf(dest.first)
                if (i >= 0) {
                    stack.removeAt(i)
                    if (i == stack.size) {  // era el de arriba: se cierra y se reabre el anterior
                        open.values.lastOrNull { it.kind == ScreenKind.NAV && it.parentId == act?.id }?.let { close(it) }
                        stack.lastOrNull()?.let { open(ScreenKind.NAV, it, 0, act?.id) }
                    }
                }
            }
        }
        return out
    }

    private fun currentActivity() = open.values.lastOrNull { it.kind == ScreenKind.ACTIVITY }

    /** (clase con puntos, hash) del `this`/vista raíz; clase null si no se pudo leer. */
    private fun identity(v: WireValue?): Pair<String?, Long> = when (v) {
        is WireValue.Obj -> v.classSig.removePrefix("L").removeSuffix(";").replace('/', '.') to v.hash.toLong()
        else -> null to 0L
    }

    /** (nombre, id) de `route`, `id` de un nav.push/pop; sin ruta el nombre es `#id`. */
    private fun destination(v: List<WireValue>): Pair<String, Long> {
        val route = (v.getOrNull(0) as? WireValue.Str)?.text.orEmpty()
        val id = (v.getOrNull(1) as? WireValue.IntV)?.v?.toLong()
        return (route.ifEmpty { id?.let { "#$it" } ?: "?" }) to (id ?: 0L)
    }
}
