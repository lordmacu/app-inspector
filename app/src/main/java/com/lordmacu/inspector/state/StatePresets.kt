package com.lordmacu.inspector.state

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.Plan

/** Contenedores estándar de estado (StateFlow, LiveData, Compose) como ganchos `state`; se encienden con el interruptor `frameworks` de la app. */
object StatePresets {
    // Se enganchan setValue/compareAndSet y no updateState: así el marco 1 de la pila es el código de la app (`update {}` es inline y llama a compareAndSet desde ella).
    val CANDIDATES: List<String> = listOf(
        "Lkotlinx/coroutines/flow/StateFlowImpl;|setValue|(Ljava/lang/Object;)V|state|state.flow|arg0,this|",
        "Lkotlinx/coroutines/flow/StateFlowImpl;|compareAndSet|(Ljava/lang/Object;Ljava/lang/Object;)Z|state|state.flow|arg1,this|",
        "Landroidx/lifecycle/MutableLiveData;|setValue|(Ljava/lang/Object;)V|state|state.livedata|arg0,this|",
        "Landroidx/lifecycle/MutableLiveData;|postValue|(Ljava/lang/Object;)V|state|state.livedata.post|arg0,this|",
        "Landroidx/compose/runtime/SnapshotMutableStateImpl;|setValue|(Ljava/lang/Object;)V|state|state.compose|arg0,this|",
    )

    // Si R8 inlineó el override de MutableLiveData, el método vive en LiveData (mismo nombre de gancho).
    private val FALLBACK = mapOf(
        "state.livedata" to "Landroidx/lifecycle/LiveData;|setValue|(Ljava/lang/Object;)V|state|state.livedata|arg0,this|",
        "state.livedata.post" to "Landroidx/lifecycle/LiveData;|postValue|(Ljava/lang/Object;)V|state|state.livedata.post|arg0,this|",
    )

    /** Sin mapping, las líneas reales; con él, ofuscadas (clase fuera del mapping = no renombrada = línea real). */
    fun plan(d: Deobfuscator?): Plan {
        // Con mapping, la linea real de una clase renombrada no se emite (nunca cargaria y gastaria un hueco de gancho).
        val lines = LinkedHashSet<String>(if (d == null) CANDIDATES else emptyList())
        val skipped = ArrayList<String>()
        if (d != null) for (c in CANDIDATES) {
            val f = c.split('|')
            val removed = d.isRemoved(f[0])
            val obf = when {
                removed -> hosted(f, d)  // R8$$REMOVED: su método puede seguir hospedado en la clase en que se fusionó (T19)
                d.obfClass(f[0]) == null -> hosted(f, d) ?: c  // fuera del mapping: no renombrada (vale la real) o fusionada (método hospedado)
                else -> translate(f, d) ?: hosted(f, d)
            }
            if (obf != null) { lines.add(obf); continue }
            skipped.add("${f[4]}: " + when {
                removed -> "${f[0]} quitada por R8"
                d.isInlined(f[0], f[1], f[2]) -> "${f[0]}.${f[1]} inlineado por R8"
                else -> "${f[0]}.${f[1]} no está en el mapping"
            })
            val fb = FALLBACK[f[4]]?.split('|') ?: continue
            (if (d.obfClass(fb[0]) == null) (hosted(fb, d) ?: fb.joinToString("|")) else translate(fb, d) ?: hosted(fb, d))?.let { lines.add(it) }
        }
        return Plan(lines.toList(), skipped)
    }

    private fun hosted(f: List<String>, d: Deobfuscator): String? {
        val m = d.obfMethodHosted(f[0], f[1], f[2]) ?: return null
        return listOf(m.classSig, m.name, f[2], f[3], f[4], f[5], f[6]).joinToString("|")
    }

    // shortcut: los pasos son `argN`/`this` sin saltos y la firma no se traduce (solo Object/boolean); traducirla si se agrega un preset con clases propias.
    private fun translate(f: List<String>, d: Deobfuscator): String? {
        val m = d.obfMethod(f[0], f[1], f[2]) ?: return null
        return listOf(m.classSig, m.name, f[2], f[3], f[4], f[5], f[6]).joinToString("|")
    }
}
