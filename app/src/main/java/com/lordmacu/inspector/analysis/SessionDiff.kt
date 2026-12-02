package com.lordmacu.inspector.analysis

data class DiffInput(
    val versionName: String, val methodCalls: Map<String, Long>, val screens: Map<String, Int>,
    val endpoints: Map<String, Set<Int>>, val exceptions: Set<String>, val hasMapping: Boolean, val durationNs: Long,
)

data class CallChange(val method: String, val callsA: Long, val callsB: Long)
data class StatusChange(val endpoint: String, val before: Set<Int>, val after: Set<Int>)

data class DiffResult(
    val warning: String?, val methodsOnlyA: List<String>, val methodsOnlyB: List<String>, val classesOnlyA: List<String>,
    val classesOnlyB: List<String>, val callChanges: List<CallChange>, val screensNew: List<String>, val screensMissing: List<String>,
    val endpointsNew: List<String>, val endpointsMissing: List<String>, val statusChanged: List<StatusChange>, val exceptionsNew: List<String>,
    /** Alguna lista se cortó en [SessionDiff.MAX_ITEMS]. */
    val truncated: Boolean = false,
)

/**
 * Diferencias entre dos sesiones de la MISMA app (A = base, B = nueva). Las clases se derivan del nombre del método
 * (todo antes del último punto). Un conteo cambia si la razón máx/mín ≥ [minRatio] Y la diferencia ≥ [minDelta].
 * Con versiones distintas y sin mapping en alguna de las dos, los nombres ofuscados no son comparables: `warning`.
 * Si las duraciones difieren, los conteos de B se escalan a la duración de A antes de comparar (`CallChange` lleva los
 * conteos crudos). Una sesión contra sí misma da todo vacío. Complejidad O(n log n) en el total de claves; cada lista sale como mucho
 * con [MAX_ITEMS] elementos (los cambios de conteo, ordenados por diferencia).
 */
object SessionDiff {
    const val MAX_ITEMS = 2_000
    const val OBFUSCATION_WARNING = "Nombres ofuscados de versiones distintas: la comparación puede no valer"

    fun diff(a: DiffInput, b: DiffInput, minRatio: Double = 2.0, minDelta: Long = 10): DiffResult {
        var cut = false
        fun <T> cap(l: List<T>): List<T> { if (l.size > MAX_ITEMS) cut = true; return l.take(MAX_ITEMS) }
        fun <T : Comparable<T>> onlyIn(x: Set<T>, y: Set<T>) = cap(x.filter { it !in y }.sorted())
        val scale = if (a.durationNs > 0 && b.durationNs > 0) a.durationNs.toDouble() / b.durationNs else 1.0
        val ma = a.methodCalls.keys
        val mb = b.methodCalls.keys
        val ca = ma.mapTo(HashSet()) { it.substringBeforeLast('.') }
        val cb = mb.mapTo(HashSet()) { it.substringBeforeLast('.') }
        val changes = ma.filter { it in mb }.mapNotNull { m ->
            val x = a.methodCalls.getValue(m)
            val y = b.methodCalls.getValue(m)
            val ys = Math.round(y * scale)
            val delta = kotlin.math.abs(ys - x)
            val ratio = maxOf(x, ys).toDouble() / maxOf(minOf(x, ys), 1L)
            if (delta >= minDelta && ratio >= minRatio) CallChange(m, x, y) else null
        }.sortedWith(compareByDescending<CallChange> { kotlin.math.abs(Math.round(it.callsB * scale) - it.callsA) }.thenBy { it.method })
        val changesCapped = cap(changes)
        val ea = a.endpoints.keys
        val eb = b.endpoints.keys
        val status = ea.filter { it in eb && a.endpoints[it] != b.endpoints[it] }.sorted()
            .map { StatusChange(it, a.endpoints.getValue(it), b.endpoints.getValue(it)) }.let { cap(it) }
        val warn = if (a.versionName != b.versionName && !(a.hasMapping && b.hasMapping)) OBFUSCATION_WARNING else null
        val r = DiffResult(
            warn, onlyIn(ma, mb), onlyIn(mb, ma), onlyIn(ca, cb), onlyIn(cb, ca), changesCapped,
            onlyIn(b.screens.keys, a.screens.keys), onlyIn(a.screens.keys, b.screens.keys),
            onlyIn(eb, ea), onlyIn(ea, eb), status, onlyIn(b.exceptions, a.exceptions),
        )
        return if (cut) r.copy(truncated = true) else r
    }
}
