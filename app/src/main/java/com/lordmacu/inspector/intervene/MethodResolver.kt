package com.lordmacu.inspector.intervene

import com.lordmacu.inspector.mapping.Deobfuscator

/** Un método visto en la sesión (tabla `methods`), con los nombres que usa el agente. */
data class MethodRow(val classSig: String, val name: String, val sig: String)

/** Lo que el agente necesita: clase, nombre y firma tal como están en el dex. */
data class ResolvedMethod(val classSig: String, val name: String, val sig: String)

object MethodResolver {
    /**
     * [realOrObf] = `com.x.Calculo.doble` (nombre real; sin mapping es el del dex). [sig] explícita gana; sin ella, una sobrecarga
     * ambigua lanza [InterventionException] con los candidatos.
     */
    fun resolve(realOrObf: String, sig: String?, d: Deobfuscator?, seen: List<MethodRow>): ResolvedMethod {
        val dot = realOrObf.lastIndexOf('.')
        if (dot <= 0 || dot == realOrObf.length - 1) throw InterventionException("Escribe el método como paquete.Clase.método")
        val realClass = "L" + realOrObf.substring(0, dot).replace('.', '/') + ";"
        val name = realOrObf.substring(dot + 1)
        // (resuelto, firma real para mostrar)
        var cands: List<Pair<ResolvedMethod, String>> = d?.obfMethods(realClass, name).orEmpty().map { o ->
            ResolvedMethod(o.classSig, o.name, o.sig) to (d!!.realMethod(o.classSig, o.name, o.sig)?.sig ?: o.sig)
        }
        if (cands.isEmpty()) cands = seen.filter { it.classSig == realClass && it.name == name }.map { ResolvedMethod(it.classSig, it.name, it.sig) to it.sig }
        if (sig != null) {
            cands.firstOrNull { it.second == sig || it.first.sig == sig }?.let { return it.first }
            // Sin coincidencia pero con firma explícita: se confía en lo escrito (con el nombre ofuscado si el mapping lo conoce).
            val any = cands.firstOrNull()?.first
            return if (any != null && cands.all { it.first.classSig == any.classSig && it.first.name == any.name }) ResolvedMethod(any.classSig, any.name, sig)
            else ResolvedMethod(realClass, name, sig)
        }
        return when (cands.size) {
            0 -> throw InterventionException("No encontré $realOrObf: pasa --sig (por ejemplo (I)I) o lanza la app con --trace para que se vea el método")
            1 -> cands[0].first
            else -> throw InterventionException("$realOrObf tiene varias sobrecargas, elige una: " + cands.joinToString(" · ") { "${name}${it.second}" })
        }
    }
}
