package com.lordmacu.inspector.capture

/** Qué objetos capturar de un método (nombres reales) y con qué topes; [CapturePlanner] lo pasa a líneas `capture`. */
data class CaptureConfig(
    val realClass: String, val realMethod: String, val realSig: String? = null /* null = todas las sobrecargas */,
    val depth: Int = 3, val copyThis: Boolean = true, val copyArgs: Boolean = true, val copyRet: Boolean = true,
    val perSec: Int = 20, val burst: Int = 50, val nodes: Int = 128, val bytes: Int = 16384, val ms: Int = 2,
    val on: Boolean = true,
) {
    /** Mensaje en español si no se puede capturar nada con esta configuración. */
    fun error(): String? = if (!copyThis && !copyArgs && !copyRet) "Elegí al menos this, argumentos o retorno" else null

    /** Los topes dentro de los rangos de la gramática (spec 8b.1). */
    fun clamped() = copy(
        depth = depth.coerceIn(1, 8), perSec = perSec.coerceIn(1, 1000), burst = burst.coerceIn(1, 1000),
        nodes = nodes.coerceIn(1, 1024), bytes = bytes.coerceIn(1, 60_000), ms = ms.coerceIn(1, 20),
    )

    /** Nombre del gancho: `cap.<ClaseCorta>.<método>`, solo con los caracteres que admite la gramática. */
    fun hookName(): String =
        "cap." + (realClass.substringAfterLast('.') + "." + realMethod).replace(Regex("[^A-Za-z0-9_.]"), "_")

    /** Línea para la clase/método/firma (ya ofuscados o reales) dados; `*` si [sig] es null. */
    fun line(classSig: String, method: String, sig: String?): String {
        val c = clamped()
        val entry = listOfNotNull("this*${c.depth}".takeIf { copyThis }, "args*${c.depth}".takeIf { copyArgs }).joinToString(",")
        val ret = if (copyRet) "ret*${c.depth}" else ""
        val opts = "nodos=${c.nodes},campos=64,elems=32,bytes=${c.bytes},ms=${c.ms},porSeg=${c.perSec},rafaga=${c.burst}" + if (on) "" else ",off"
        return "$classSig|$method|${sig ?: "*"}|capture|${hookName()}|$entry|$ret|$opts"
    }

    /** Línea con los nombres reales (sin mapping). */
    fun defaultLine() = line("L" + realClass.replace('.', '/') + ";", realMethod, realSig)
}
