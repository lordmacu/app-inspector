package com.lordmacu.inspector.state

import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.Plan

/** Contenedores estándar de estado (StateFlow, LiveData, Compose) como ganchos `state`; se encienden con el interruptor `frameworks` de la app. */
object StatePresets {
    // updateState (privado) recibe `value =`, compareAndSet y `update {}` aunque R8 inlinee esos dos en la app; el agente toma como
    // escritor el primer marco de otra clase. Sin él, sus dos llamadores públicos; nunca los tres juntos (cada escritura contaría dos veces).
    private const val UPDATE_STATE = "Lkotlinx/coroutines/flow/StateFlowImpl;|updateState|(Ljava/lang/Object;Ljava/lang/Object;)Z|state|state.flow|arg1,this|"
    private val FLOW_PUBLIC = listOf(
        "Lkotlinx/coroutines/flow/StateFlowImpl;|setValue|(Ljava/lang/Object;)V|state|state.flow|arg0,this|",
        "Lkotlinx/coroutines/flow/StateFlowImpl;|compareAndSet|(Ljava/lang/Object;Ljava/lang/Object;)Z|state|state.flow|arg1,this|",
    )

    // Listas de RecyclerView: valor = la lista + `arg0.size:I` (campo `size` de ArrayList por JVMTI/JNI, sin llamar List.size()).
    // ListAdapter delega en AsyncListDiffer: se engancha uno solo de los dos niveles (si no, cada submitList contaría dos veces y el
    // escritor de AsyncListDiffer sería ListAdapter). ListAdapter da al app como escritor; si R8 inlineó sus delegados, AsyncListDiffer.
    private const val LIST = "state.list"
    private const val LIST_STEPS = "arg0,this,arg0.size:I|"
    private val LIST_ADAPTER = listOf(
        "Landroidx/recyclerview/widget/ListAdapter;|submitList|(Ljava/util/List;)V|state|$LIST|$LIST_STEPS",
        "Landroidx/recyclerview/widget/ListAdapter;|submitList|(Ljava/util/List;Ljava/lang/Runnable;)V|state|$LIST|$LIST_STEPS",
    )
    private const val LIST_DIFFER = "Landroidx/recyclerview/widget/AsyncListDiffer;|submitList|(Ljava/util/List;Ljava/lang/Runnable;)V|state|$LIST|$LIST_STEPS"

    val CANDIDATES: List<String> = listOf(
        UPDATE_STATE,
        "Landroidx/lifecycle/MutableLiveData;|setValue|(Ljava/lang/Object;)V|state|state.livedata|arg0,this|",
        "Landroidx/lifecycle/MutableLiveData;|postValue|(Ljava/lang/Object;)V|state|state.livedata.post|arg0,this|",
        "Landroidx/compose/runtime/SnapshotMutableStateImpl;|setValue|(Ljava/lang/Object;)V|state|state.compose|arg0,this|",
        // Holders primitivos (mutableIntStateOf…): su propia clase; `value =` también pasa por estos setters.
        "Landroidx/compose/runtime/SnapshotMutableIntStateImpl;|setIntValue|(I)V|state|state.compose|arg0,this|",
        "Landroidx/compose/runtime/SnapshotMutableLongStateImpl;|setLongValue|(J)V|state|state.compose|arg0,this|",
        "Landroidx/compose/runtime/SnapshotMutableFloatStateImpl;|setFloatValue|(F)V|state|state.compose|arg0,this|",
        "Landroidx/compose/runtime/SnapshotMutableDoubleStateImpl;|setDoubleValue|(D)V|state|state.compose|arg0,this|",
    ) + LIST_ADAPTER

    // Si R8 inlineó el override de MutableLiveData, el método vive en LiveData (mismo nombre de gancho).
    private val FALLBACK = mapOf(
        "state.livedata" to "Landroidx/lifecycle/LiveData;|setValue|(Ljava/lang/Object;)V|state|state.livedata|arg0,this|",
        "state.livedata.post" to "Landroidx/lifecycle/LiveData;|postValue|(Ljava/lang/Object;)V|state|state.livedata.post|arg0,this|",
    )

    /** Sin mapping, las líneas reales; con él, ofuscadas (clase fuera del mapping = no renombrada = línea real). */
    fun plan(d: Deobfuscator?): Plan {
        if (d == null) return Plan(CANDIDATES, emptyList())
        // Con mapping, la linea real de una clase renombrada no se emite (nunca cargaria y gastaria un hueco de gancho).
        val lines = LinkedHashSet<String>(); val skipped = ArrayList<String>()
        for (c in CANDIDATES) {
            val f = c.split('|')
            if (f[4] == LIST) continue  // se resuelve aparte (listPlan)
            resolve(f, d)?.let { lines.add(it); continue }
            if (c == UPDATE_STATE) {  // inlineado o quitado: no se cuenta como omitido, sí lo que falte de sus llamadores
                for (p in FLOW_PUBLIC) { val g = p.split('|'); (resolve(g, d) ?: keptName(g, d))?.let { lines.add(it) } ?: skipped.add(reason(g, d)) }
                continue
            }
            // La clase base antes que suponer el nombre real: con LiveData fusionada, MutableLiveData.postValue ya no existe (no sale en el mapping).
            val fb = FALLBACK[f[4]]?.let { resolve(it.split('|'), d, realIfAbsent = false) }
            if (fb != null) { lines.add(fb); continue }  // la clase base engancha en su lugar: no es un omitido
            keptName(f, d)?.let { lines.add(it); continue }
            skipped.add(reason(f, d))
        }
        listPlan(d, lines, skipped)
        return Plan(lines.toList(), skipped)
    }

    // Las sobrecargas de ListAdapter que existan (R8 quita la que la app no usa); solo si ninguna, AsyncListDiffer (juntos contarían doble).
    private fun listPlan(d: Deobfuscator, lines: MutableCollection<String>, skipped: MutableList<String>) {
        val la = LIST_ADAPTER.map { resolve(it.split('|'), d, realIfAbsent = false) }  // clase ausente del mapping = la app no la usa
        if (la.any { it != null }) { lines.addAll(la.filterNotNull()); return }
        val f = LIST_DIFFER.split('|')
        (resolve(f, d) ?: keptName(f, d))?.let { lines.add(it) } ?: skipped.add(reason(f, d))
    }

    private fun resolve(f: List<String>, d: Deobfuscator, realIfAbsent: Boolean = true): String? = when {
        d.isRemoved(f[0]) -> hosted(f, d)  // R8$$REMOVED: su método puede seguir hospedado en la clase en que se fusionó (T19)
        // fuera del mapping: fusionada (cuerpo hospedado) o no renombrada (vale la real; R8 lista hasta las clases que no renombra)
        d.obfClass(f[0]) == null -> hosted(f, d) ?: f.joinToString("|").takeIf { realIfAbsent }
        else -> translate(f, d) ?: hosted(f, d)
    }

    // Clase renombrada y ninguna línea nombra el método (ni inlineado ni hospedado): R8 lo dejó con su nombre; si no existe, el agente dirá "no encontrado".
    private fun keptName(f: List<String>, d: Deobfuscator): String? =
        d.obfClass(f[0])?.takeIf { !d.isRemoved(f[0]) && !d.mentioned(f[0], f[1], f[2]) }?.let { line(f, it, f[1]) }

    private fun reason(f: List<String>, d: Deobfuscator) = "${f[4]}: " + when {
        d.isRemoved(f[0]) -> "${f[0]} quitada por R8"
        d.mentioned(f[0], f[1], f[2]) -> "${f[0]}.${f[1]} inlineado por R8"  // nombrado sin cuerpo propio ni hospedado: solo como marco inlineado
        else -> "${f[0]}.${f[1]} no está en el mapping"
    }

    private fun hosted(f: List<String>, d: Deobfuscator) = d.obfMethodHosted(f[0], f[1], f[2])?.let { line(f, it.classSig, it.name) }

    // shortcut: los pasos son `argN`/`this` sin saltos y la firma no se traduce (solo Object y primitivos); traducirla si se agrega un preset con clases propias.
    private fun translate(f: List<String>, d: Deobfuscator) = d.obfMethod(f[0], f[1], f[2])?.let { line(f, it.classSig, it.name) }

    private fun line(f: List<String>, cls: String, name: String) = (listOf(cls, name) + f.drop(2)).joinToString("|")
}
