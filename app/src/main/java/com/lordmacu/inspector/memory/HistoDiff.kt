package com.lordmacu.inspector.memory

import com.lordmacu.inspector.ui.bubble.Growth

object HistoDiff {
    /** Cambios de [new] respecto a [old] por clase, de más a menos bytes; las clases sin cambio no salen. */
    fun diff(old: HeapHisto, new: HeapHisto): List<Growth> {
        val o = old.rows.associateBy { it.classSig }
        val n = new.rows.associateBy { it.classSig }
        val out = ArrayList<Growth>()
        for (sig in o.keys + n.keys) {
            val a = o[sig]; val b = n[sig]
            val g = Growth(sig, (b?.count ?: 0) - (a?.count ?: 0), (b?.bytes ?: 0) - (a?.bytes ?: 0), a == null)
            if (g.dCount != 0L || g.dBytes != 0L) out += g
        }
        return out.sortedByDescending { it.dBytes }
    }
}
