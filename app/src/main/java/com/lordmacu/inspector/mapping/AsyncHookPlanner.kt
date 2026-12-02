package com.lordmacu.inspector.mapping

/**
 * Ganchos de corrutinas (categoría `async`, fase 6): dinámicos porque R8 renombra kotlinx.coroutines. El agente los arma
 * sin breakpoints y los enciende con la captura (como los fijos de `asynchooks.inc`). El primer valor es el objeto
 * traspasado (`DispatchedTask`/`Runnable`): AsyncPairer empareja `async.co.post` con `async.co.run` por su hash.
 */
object AsyncHookPlanner {
    private const val SCHED = "Lkotlinx/coroutines/scheduling/CoroutineScheduler;"

    val CANDIDATES: List<String> = listOf(
        "Lkotlinx/coroutines/DispatchedTask;|run|()V|async|async.co.run|this|id",
        "$SCHED|dispatch|(Ljava/lang/Runnable;Lkotlinx/coroutines/scheduling/TaskContext;Z)V|async|async.co.post|arg0|",
        "$SCHED|dispatch|(Ljava/lang/Runnable;ZZ)V|async|async.co.post|arg0|", // versiones nuevas de kotlinx.coroutines
        "Lkotlinx/coroutines/android/HandlerContext;|dispatch|(Lkotlin/coroutines/CoroutineContext;Ljava/lang/Runnable;)V|async|async.co.post|arg1|",
    )

    /**
     * Líneas reales siempre (sin renombrar valen tal cual) y, con mapping, su versión ofuscada. Las variantes de un mismo
     * método (dos firmas de `dispatch`) solo se avisan como omitidas si ninguna está en el mapping.
     */
    fun plan(d: Deobfuscator?): Plan {
        val lines = LinkedHashSet<String>(CANDIDATES)
        if (d == null) return Plan(lines.toList(), emptyList())
        val missing = LinkedHashMap<String, String>() // clase.método -> motivo
        val found = HashSet<String>()
        for (c in CANDIDATES) {
            val f = c.split('|')
            val key = "${f[0]}.${f[1]}"
            if (d.isRemoved(f[0])) { missing.putIfAbsent(key, "${f[4]}: ${f[0]} quitada por R8"); continue }
            if (d.obfClass(f[0]) == null) { found += key; continue } // clase fuera del mapping: vale la línea real
            val m = d.obfMethod(f[0], f[1], f[2])
            if (m != null) { lines.add(listOf(m.classSig, m.name, m.sig, f[3], f[4], f[5], f[6]).joinToString("|")); found += key; continue }
            missing.putIfAbsent(key, if (d.isInlined(f[0], f[1], f[2])) "${f[4]}: ${f[0]}.${f[1]} inlineado por R8"
                else "${f[4]}: ${f[0]}.${f[1]} no está en el mapping")
        }
        return Plan(lines.toList(), missing.filterKeys { it !in found }.values.toList())
    }
}
