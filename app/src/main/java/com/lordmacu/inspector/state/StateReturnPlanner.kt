package com.lordmacu.inspector.state

import com.lordmacu.inspector.mapping.Deobfuscator

/** Resultado de planear una vigilancia `return`: [line] la línea de gancho `stateret`, o null con [reason]. */
data class ReturnPlan(val line: String?, val reason: String? = null)

/**
 * Traduce una vigilancia del valor que devuelve un método (`watch Clase.método@return`) a una línea de gancho
 * `stateret`: `Lclase;|método|firma|stateret|<id real>||ret`. La clase, el método y la firma se traducen con el mapping;
 * el nombre del gancho es el id real de la vigilancia (`paquete.Clase.método@return`), que el Inspector muestra tal cual.
 * Sin [w].sig se resuelve por el mapping si el método tiene una sola sobrecarga; con varias (o sin mapping) hace falta `--sig`.
 */
object StateReturnPlanner {
    fun plan(w: StateWatch, d: Deobfuscator?): ReturnPlan {
        w.error()?.let { return ReturnPlan(null, it) }
        val real = "L" + w.returnClass.replace('.', '/') + ";"
        val method = w.returnMethod
        val name = w.target  // id real de la vigilancia: paquete.Clase.método@return
        fun line(cls: String, m: String, sig: String) = ReturnPlan("$cls|$m|$sig|stateret|$name||ret")

        if (w.sig.isNotEmpty()) {
            // Firma dada: tradúcela si la clase está en el mapping; si no, nombres reales.
            val o = d?.obfMethod(real, method, w.sig)
            if (o != null) return line(o.classSig, o.name, o.sig)
            if (d?.obfClass(real) == null) return line(real, method, w.sig)  // clase no renombrada: línea real
            return ReturnPlan(null, "El método ${w.returnClass}.$method${w.sig} no está en el mapping")
        }
        // Sin firma: el mapping debe resolver una única sobrecarga.
        val obfClass = d?.obfClass(real)
            ?: return ReturnPlan(null, "Da la firma con --sig (p. ej. (I)Ljava/lang/String;): sin mapping no se conoce la firma de $method")
        // distinct(): R8 escribe un método con cuerpo inlineado en varias líneas de rango iguales (misma clase/nombre/firma);
        // son la misma sobrecarga, no varias. Solo firmas realmente distintas piden --sig.
        val ms = d.obfMethods(real, method).distinct()
        return when (ms.size) {
            1 -> line(ms[0].classSig, ms[0].name, ms[0].sig)
            0 -> ReturnPlan(null, "Método no encontrado en el mapping: ${w.returnClass}.$method (¿lo define una superclase o lo quitó R8?)")
            else -> ReturnPlan(null, "Método sobrecargado: da --sig <firma> (${ms.joinToString { it.sig }})")
        }
    }
}
