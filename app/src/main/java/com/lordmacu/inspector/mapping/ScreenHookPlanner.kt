package com.lordmacu.inspector.mapping

/** [lines] = ganchos a instalar (reales y, con mapping, ofuscados; sin repetir); [skipped] = candidatos sin traducción. */
data class Plan(val lines: List<String>, val skipped: List<String>)

/** Ganchos de androidx (Fragment, Navigation) que dependen de nombres que R8 puede cambiar. */
object ScreenHookPlanner {
    private const val FRAG = "Landroidx/fragment/app/Fragment;"
    private const val NAV = "Landroidx/navigation/NavController\$NavControllerNavigatorState;"
    private const val NAV_STEPS = "arg0.destination:Landroidx/navigation/NavDestination;.route:Ljava/lang/String;," +
        "arg0.destination:Landroidx/navigation/NavDestination;.id:I"

    val CANDIDATES: List<String> = listOf(
        "$FRAG|onResume|()V|screen|fragment.resume|this,this.mTag:Ljava/lang/String;,this.mFragmentId:I|",
        "$FRAG|onPause|()V|screen|fragment.pause|this|",
        "$NAV|push|(Landroidx/navigation/NavBackStackEntry;)V|screen|nav.push|$NAV_STEPS|",
        "$NAV|pop|(Landroidx/navigation/NavBackStackEntry;Z)V|screen|nav.pop|$NAV_STEPS|",
    )

    fun plan(d: Deobfuscator?): Plan {
        val lines = LinkedHashSet<String>(CANDIDATES)
        val skipped = ArrayList<String>()
        if (d != null) for (c in CANDIDATES) {
            val f = c.split('|')
            if (d.isRemoved(f[0])) { skipped.add("${f[4]}: ${f[0]} quitada por R8"); continue }
            if (d.obfClass(f[0]) == null) continue // clase fuera del mapping: no se renombró, vale la línea real
            val obf = translate(f, d)
            if (obf != null) { lines.add(obf); continue }
            if (d.isInlined(f[0], f[1], f[2])) skipped.add("${f[4]}: ${f[0]}.${f[1]} inlineado por R8")
            else skipped.add("${f[4]}: ${f[0]}.${f[1]} no está en el mapping")
            val fb = FALLBACK[f[4]] ?: continue
            val fbf = fb.split('|')
            when {
                // sin renombrar: clase y método reales, pero sus pasos llegan a Fragment, que sí está renombrado
                d.obfClass(fbf[0]) == null -> translate(fbf, d, keepMember = true)?.let { lines.add(it) }
                    ?: skipped.add("${f[4]}: respaldo FragmentStateManager tampoco disponible")
                else -> translate(fbf, d)?.let { lines.add(it) } ?: skipped.add("${f[4]}: respaldo FragmentStateManager tampoco disponible")
            }
        }
        return Plan(lines.toList(), skipped)
    }

    private const val FSM = "Landroidx/fragment/app/FragmentStateManager;"
    private const val FSM_FRAG = "this.mFragment:$FRAG"

    /**
     * Segundo candidato (solo con mapping, si el principal no se pudo traducir): R8 suele inlinear `Fragment.onResume/onPause`
     * (vía `performResume/performPause`) en `FragmentStateManager.resume/pause`; mismos valores, leídos de `mFragment`.
     */
    private val FALLBACK: Map<String, String> = mapOf(
        "fragment.resume" to "$FSM|resume|()V|screen|fragment.resume|$FSM_FRAG,$FSM_FRAG.mTag:Ljava/lang/String;,$FSM_FRAG.mFragmentId:I|",
        "fragment.pause" to "$FSM|pause|()V|screen|fragment.pause|$FSM_FRAG|",
    )

    /**
     * [keepMember]: la clase no está en el mapping (no se renombró): se conservan clase, método y firma; solo se traducen los pasos.
     * shortcut: la firma no se traduce (los respaldos actuales son `()V`); traducirla con el mapping si se agrega uno con
     * parámetros de clases renombradas.
     */
    private fun translate(f: List<String>, d: Deobfuscator, keepMember: Boolean = false): String? {
        val m = if (keepMember) ObfMethod(f[0], f[1], f[2]) else d.obfMethod(f[0], f[1], f[2]) ?: return null
        val params = HookLine.params(f[2]) ?: return null
        val steps = ArrayList<String>()
        if (f[5].isNotEmpty()) for (s in f[5].split(',')) steps.add(step(s, f[0], params, d) ?: return null)
        return listOf(m.classSig, m.name, m.sig, f[3], f[4], steps.joinToString(","), f[6]).joinToString("|")
    }

    private fun step(s: String, cls: String, params: List<String>, d: Deobfuscator): String? {
        val hops = s.split('.')
        if (hops.size == 1) return s
        var owner = if (hops[0] == "this") cls else params[hops[0].removePrefix("arg").toInt()]
        val out = StringBuilder(hops[0])
        for (h in hops.drop(1)) {
            val name = h.substringBefore(':'); val type = h.substringAfter(':')
            if (d.obfClass(owner) == null) out.append('.').append(name).append(':').append(d.obfClass(type) ?: type) // clase sin renombrar
            else { val o = d.obfField(owner, name, type) ?: return null; out.append('.').append(o.name).append(':').append(o.type) }
            owner = type
        }
        return out.toString()
    }
}
