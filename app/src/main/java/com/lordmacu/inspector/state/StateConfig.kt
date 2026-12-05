package com.lordmacu.inspector.state

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Especificación nativa: `modulo+0xOFF` o `0xDIRECCION`. */
object NativeSpec {
    private val RE = Regex("^(?:(0x)|([A-Za-z0-9_.+-]{1,128})[+]0x)([0-9a-fA-F]{1,16})$")

    /** (módulo ("" = dirección absoluta), valor) o null si es inválida. */
    fun parse(spec: String): Pair<String, Long>? {
        val m = RE.matchEntire(spec) ?: return null
        return (if (m.groupValues[1].isNotEmpty()) "" else m.groupValues[2]) to m.groupValues[3].toULong(16).toLong()
    }

    /** `LibX.so+0x0010` -> `LibX.so+0x10`; `0x00007f12` -> `0x7f12`; inválida -> null. */
    fun key(spec: String): String? = parse(spec)?.let { (m, v) -> (if (m.isEmpty()) "" else "$m+") + "0x" + v.toULong().toString(16) }
}

/**
 * Una vigilancia: [kind] `field` ("com.x.Sesion.token" o "com.x.Sesion.*"), `return` (el valor que devuelve un método,
 * [target] = "paquete.Clase.método@return" y [sig] la firma JNI opcional para desambiguar sobrecargas), `hw` (watchpoint
 * de hardware) o `poll` (sondeo de región); en las nativas [target] es la clave normalizada de [NativeSpec], [len] los
 * bytes y [periodMs] el periodo del sondeo.
 */
data class StateWatch(
    val target: String, val initial: Boolean = false, val kind: String = "field", val len: Int = 0, val periodMs: Int = 0, val sig: String = "", val full: Boolean = false,
) {
    val native: Boolean get() = kind == "hw" || kind == "poll"
    val isReturn: Boolean get() = kind == "return"
    val key: String get() = target
    val realClass: String get() = if (native || isReturn) "" else target.substringBeforeLast('.')
    val field: String get() = if (native || isReturn) "" else target.substringAfterLast('.')

    /** Para `return`: "paquete.Clase.método@return" → clase y método reales (sin el sufijo). */
    val returnBase: String get() = target.removeSuffix("@return")
    val returnClass: String get() = returnBase.substringBeforeLast('.')
    val returnMethod: String get() = returnBase.substringAfterLast('.')

    fun error(): String? = when {
        kind == "hw" && len !in setOf(1, 2, 4, 8) -> "Un watchpoint de hardware vigila 1, 2, 4 u 8 bytes"
        kind == "poll" && len !in 1..4096 -> "El sondeo vigila de 1 a 4096 bytes"
        kind == "poll" && periodMs !in 20..60000 -> "El periodo del sondeo va de 20 a 60000 ms"
        kind == "hw" && periodMs != 0 -> "Un watchpoint de hardware no lleva periodo"
        native && NativeSpec.key(target) != target -> "Escribe modulo.so+0xOFFSET o 0xDIRECCION"
        native -> null
        isReturn -> returnError()
        !target.contains('.') || realClass.length > 4000 || !realClass.split('.').all(::validJvmName) ->
            "Escribe Clase.campo o Clase.* (nombre completo, p. ej. com.app.Sesion.token)"
        field != "*" && (!validJvmName(field) || field.toByteArray().size > 256) ->
            "Campo inválido: hasta 256 bytes, sin ; [ / < > | ni espacios (p. ej. com.app.Sesion.token)"
        else -> null
    }

    private fun returnError(): String? = when {
        !target.endsWith("@return") || !returnBase.contains('.') -> "Escribe Clase.método@return (nombre completo, p. ej. com.app.Repo.cargar@return)"
        returnClass.isEmpty() || returnClass.length > 4000 || !returnClass.split('.').all(::validJvmName) ->
            "Escribe Clase.método@return (nombre completo, p. ej. com.app.Repo.cargar@return)"
        !validJvmName(returnMethod) || returnMethod.toByteArray().size > 256 ->
            "Método inválido: hasta 256 bytes, sin ; [ / < > | ni espacios"
        sig.isNotEmpty() && com.lordmacu.inspector.mapping.HookLine.params(sig) == null ->
            "Firma JNI inválida (p. ej. (I)Ljava/lang/String;)"
        else -> null
    }

    companion object {
        /** Las mismas reglas que el agente (statewire.cpp): nombre no calificado de la JVM, sin `|` (cfg) ni espacios o controles. */
        fun validJvmName(n: String) = n.isNotEmpty() && n.none { it <= ' ' || it == '\u007f' || it in ".;[/<>|" }
    }
}

/** [frameworks]: vigilar los contenedores estándar (StateFlow/LiveData/Compose); apagado por defecto. */
data class StateConfig(val watches: List<StateWatch> = emptyList(), val frameworks: Boolean = false)

/** Vigilancias por app: un archivo `state-<pkg>.txt`, una por línea (`field\t<target>\t<initial>`). */
object StateConfigStore {
    const val MAX = 32

    private fun file(dir: File, pkg: String) = File(dir, "state-" + pkg.replace(Regex("[^A-Za-z0-9_.]"), "_") + ".txt")

    fun load(dir: File, pkg: String): StateConfig {
        val f = file(dir, pkg).takeIf { it.isFile } ?: return StateConfig()
        val lines = f.readLines()
        return StateConfig(lines.mapNotNull { parse(it) }.associateBy { it.key }.values.take(MAX), lines.any { it == "frameworks\ttrue" })
    }

    /** Guarda como mucho [MAX] (sin repetir, gana la última); devuelve cuántas quedaron fuera por el tope. */
    @Synchronized
    fun save(dir: File, pkg: String, c: StateConfig): Int {
        dir.mkdirs()
        val uniq = c.watches.associateBy { it.key }.values.toList()
        val f = file(dir, pkg); val tmp = File.createTempFile(f.name, ".tmp", dir)
        try {
            tmp.writeText((if (c.frameworks) "frameworks\ttrue\n" else "") + uniq.take(MAX).joinToString("") {
                if (it.native) "native\t${esc(it.target)}\t${it.len}\t${it.kind}\t${it.periodMs}\n"
                else if (it.isReturn) "return\t${esc(it.target)}\t${esc(it.sig)}\n"
                else "field\t${esc(it.target)}\t${it.initial}\t${it.full}\n"
            })
            try { Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        } finally { tmp.delete() }  // tras un move correcto ya no existe; si algo lanzó, no se filtra
        return (uniq.size - MAX).coerceAtLeast(0)
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    private fun unesc(s: String): String {
        val sb = StringBuilder(); var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                sb.append(when (s[i + 1]) { 't' -> '\t'; 'n' -> '\n'; 'r' -> '\r'; else -> s[i + 1] }); i += 2
            } else { sb.append(ch); i++ }
        }
        return sb.toString()
    }

    private fun parse(line: String): StateWatch? {
        val p = line.split('\t')
        if (p.size == 5 && p[0] == "native") {
            val len = p[2].toIntOrNull() ?: return null; val ms = p[4].toIntOrNull() ?: return null
            if (p[3] != "hw" && p[3] != "poll") return null
            return StateWatch(unesc(p[1]), kind = p[3], len = len, periodMs = ms)
        }
        if (p.size == 3 && p[0] == "return") return StateWatch(unesc(p[1]), kind = "return", sig = unesc(p[2]))
        if (p[0] != "field" || p.size !in 3..4) return null
        val initial = p[2].toBooleanStrictOrNull() ?: return null // línea dañada: se salta
        val full = if (p.size == 4) (p[3].toBooleanStrictOrNull() ?: return null) else false // líneas viejas (3 campos): sin --full
        return StateWatch(unesc(p[1]), initial, full = full)
    }
}
