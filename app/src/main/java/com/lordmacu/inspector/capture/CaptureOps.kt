package com.lordmacu.inspector.capture

import com.lordmacu.inspector.wire.ObjCopy
import com.lordmacu.inspector.wire.WireValue

/**
 * Agrupa por instancia los pasos de una operación crypto (init -> update* -> doFinal) a partir de capturas sueltas. Pura: sin BD ni JSON.
 * La entrada trae `this`/args y el retorno solo `ret`: se emparejan por hilo con una pila.
 */
object CaptureOps {
    const val MAX_STEPS = 50
    const val MAX_ORPHANS = 20
    const val GAP_NS = 2_000_000_000L  // ts en ns; el hash de identidad se reusa tras un GC: más de 2 s entre pasos = otra instancia
    private val INIT = setOf("init", "initSign", "initVerify")
    private val FINAL = setOf("doFinal", "digest", "sign", "verify")
    private val INPUT = setOf("update", "doFinal", "digest", "sign")  // verify recibe la firma, no el dato

    class Step(val id: Long, val ts: Long, val method: String, val sig: String, val args: List<ObjCopy>, val nested: Boolean, val hook: String = "") {
        var op: Op? = null
        var retId: Long? = null
        var ret: ObjCopy? = null
        val noReturn get() = retId == null
    }

    class Op(val cls: String, val hash: Int, val tid: Int, val algorithm: String?, val pageStart: Boolean = false) {
        val steps = ArrayList<Step>()
        var closed = false
        /** Id de la captura del retorno que cerró la operación (el método final volvió y reseteó el receptor). */
        var closeRetId: Long? = null
        /** Hubo entradas (update/doFinal...) sin copia `this` en la ventana: pudieron ser de esta instancia y no se pueden atribuir. */
        var unattributed = false
        val id get() = steps.first().id
        val endId get() = steps.maxOf { maxOf(it.id, it.retId ?: 0) }
        val open get() = !closed
        /**
         * Empieza a mitad: solo para clases que exigen init (Mac, Cipher, Signature...). Un MessageDigest fresco arranca en update/digest sin init
         * y no es parcial.
         */
        val partial get() = steps.first().method.let { m ->
            (m !in INIT && m in INPUT && cls.substringAfterLast('.').substringAfterLast('/').trimEnd(';') in NEEDS_INIT) ||
                // continuación de un digest cortado por el borde de página: su primer paso en esta página es un update y la instancia no tiene
                // pasos anteriores aquí. Un digest fresco que empieza justo ahí también cae (conservador: sin recálculo antes que un mismatch falso).
                (pageStart && m == "update")
        }
        private val inputs get() = steps.filter { !it.nested && it.method in INPUT }.map { inputOf(it) }
        /** Algún paso de entrada no se pudo representar (ByteBuffer, byte suelto sin copia, porción fuera del prefijo capturado, args sin copiar): el recálculo no es fiable. */
        val inputIncomplete get() = unattributed || inputs.any { it === INCOMPLETE }
        /** Datos entrados (pasos no anidados) y salida del cierre; null si no hay bytes. */
        val input: WireValue.Bytes? get() = join(inputs.filter { it !== INCOMPLETE && it != null }.map { it!! })
        val output: WireValue.Bytes? get() = steps.lastOrNull { it.method in FINAL && !it.nested }?.ret?.root as? WireValue.Bytes
        /** `SecretKeySpec.key` (campo `key` byte[]) hallado en el argumento de init. */
        val key: WireValue.Bytes? get() = steps.firstOrNull { it.method in INIT }?.args?.firstNotNullOfOrNull { a ->
            a.nodes.firstNotNullOfOrNull { n -> n.fields.firstOrNull { it.name == "key" && it.value is WireValue.Bytes }?.value as? WireValue.Bytes }
        }
    }

    class Orphan(val id: Long, val method: String, val reason: String)
    class Result(val ops: List<Op>, val orphans: List<Orphan>, val scannedTo: Long, val truncated: Boolean = false,
        /** Instancias (clase, hash) cuya última operación terminó cerrada: en el borde de página, lo que sigue es un digest NUEVO, no una continuación. */
        val closed: Set<Pair<String, Int>> = emptySet())

    private val FAMILIES = listOf("MessageDigest", "Mac", "Cipher", "Signature", "KeyAgreement")
    /** Clase declarante del gancho (`cap.Clase.método[_h]`, nombre corto). */
    private fun hookClass(hook: String) = hook.removePrefix("capp.").removePrefix("cap.").substringBeforeLast('.', "")

    private val NEEDS_INIT = setOf("Mac", "Cipher", "Signature", "KeyAgreement")
    private val INCOMPLETE = WireValue.Bytes(ByteArray(0), true, 0)  // centinela: entrada que no se puede representar

    /** Entrada de un paso decodificada POR FIRMA: null = no aporta datos, INCOMPLETE = aporta datos que no tenemos. */
    private fun inputOf(s: Step): WireValue.Bytes? {
        val params = s.sig.substringAfter('(').substringBefore(')')
        val a0 = s.args.firstOrNull()?.root
        return when (params) {
            "", "[BI" -> null  // doFinal()/digest()/sign() y doFinal(out, off): no reciben datos
            "[B" -> a0 as? WireValue.Bytes ?: INCOMPLETE
            "B" -> (a0 as? WireValue.IntV)?.let { WireValue.Bytes(byteArrayOf(it.v.toByte()), false, 1) } ?: INCOMPLETE
            "[BII", "[BII[B", "[BII[BI" -> {  // Cipher.update/doFinal(in, off, len, out[, outOff]): los args del buffer de salida no son entrada
                val b = a0 as? WireValue.Bytes
                val off = (s.args.getOrNull(1)?.root as? WireValue.IntV)?.v
                val len = (s.args.getOrNull(2)?.root as? WireValue.IntV)?.v
                if (b == null || off == null || len == null || off < 0 || len < 0 || off.toLong() + len > b.data.size) INCOMPLETE
                else WireValue.Bytes(b.data.copyOfRange(off, off + len), b.truncated, len.toLong())
            }
            else -> INCOMPLETE  // update(ByteBuffer) y demás
        }
    }

    private fun join(parts: List<WireValue.Bytes>): WireValue.Bytes? = if (parts.isEmpty()) null else
        WireValue.Bytes(parts.fold(ByteArray(0)) { a, p -> a + p.data }, parts.any { it.truncated }, parts.sumOf { it.totalLen })

    /** Nombre del método a partir del nombre del gancho `cap.Clase.método[_hash]`. */
    fun method(hook: String): String = hook.substringAfterLast('.').replace(Regex("_[0-9a-f]{6}$"), "")

    private fun rootNode(c: ObjCopy) = c.rootNode?.let { c.nodes.getOrNull(it) }

    private fun instanceOf(c: ObjCopy): Pair<String, Int>? = (c.root as? WireValue.Obj)?.let { r -> rootNode(c)?.let { it.classSig to it.hash } ?: (r.classSig to r.hash) }

    private fun str(c: ObjCopy, field: String): String? = (rootNode(c)?.fields?.firstOrNull { it.name == field }?.value as? WireValue.Str)?.text

    /** [caps] ascendentes por id. Un paso sin retorno emparejado queda `noReturn`; un retorno sin entrada o una entrada sin copia `this` van a orphans. */
    fun group(caps: List<Capture>, continued: Boolean = false, closedBefore: Set<Pair<String, Int>> = emptySet()): Result {
        val ops = ArrayList<Op>()
        val orphans = ArrayList<Orphan>()
        val current = HashMap<Pair<String, Int>, Op>()
        val pending = HashMap<Int, ArrayList<Pair<Step, Pair<String, Int>>>>()  // tid -> entradas sin retorno
        class Blind(val id: Long, val family: String?)  // entrada update/doFinal/init sin copia this: id y familia del gancho
        val blind = ArrayList<Blind>()
        for (cap in caps) {
            val r = cap.row
            val m = method(r.name)
            val stack = pending.getOrPut(r.tid) { ArrayList() }
            if (r.phase == 1) {
                val i = stack.indexOfLast { it.first.hook == r.name && it.first.sig == r.sig }  // nombre completo + firma: otra sobrecarga no roba el retorno
                if (i < 0) { orphans += Orphan(r.id, m, "retorno sin entrada"); continue }
                stack.removeAt(i).first.apply {
                    retId = r.id; ret = cap.copies.firstOrNull { it.step == "ret" }
                    if (method in FINAL && !nested) op?.let { it.closed = true; it.closeRetId = r.id }  // la op se cierra al volver el método final, no al entrar
                }
                continue
            }
            val self = cap.copies.firstOrNull { it.step == "this" }
            val inst = self?.let(::instanceOf)
            if (self == null || inst == null) {
                orphans += Orphan(r.id, m, "sin copia this")
                if (m in INPUT || m in INIT) blind += Blind(r.id, hookClass(r.name).takeIf { it in FAMILIES })
                stack += Step(r.id, r.ts, m, r.sig, emptyList(), false, r.name) to ("" to 0)  // su retorno se empareja y no sale como huérfano
                continue
            }
            val nested = stack.any { it.second == inst }
            val step = Step(r.id, r.ts, m, r.sig, cap.copies.filter { it.step.startsWith("arg") }.sortedBy { it.step.drop(3).toIntOrNull() ?: 0 }, nested, r.name)
            stack += step to inst
            var op = current[inst]
            // sin retorno capturado la op nunca se cierra: un paso final sin anidar también separa la operación siguiente
            if (op == null || (!nested && (op.closed || op.steps.any { it.method in FINAL && !it.nested } || (m in INIT && op.steps.isNotEmpty()) || r.ts - op.steps.last().ts > GAP_NS))) {
                op = Op(inst.first, inst.second, r.tid, str(self, "algorithm") ?: str(self, "transformation"), continued && current[inst] == null && inst !in closedBefore)
                current[inst] = op; ops += op
            }
            op.steps += step
            step.op = op
        }
        // Una entrada sin `this` pudo ser de cualquier instancia de una clase compatible (un Cipher no usa un receptor MessageDigest).
        // (a) completitud de la entrada: afecta a la operación si cae entre el cierre de la anterior de la instancia y el cierre de esta;
        // (b) borde de página: solo importa si cae DESPUÉS del último cierre confirmado de la instancia. Se rastrean por separado y por orden.
        // La clase en ejecución NO prueba la familia (SignatureDigest hereda MessageDigest.update): se usa la clase declarante de los ganchos que
        // la propia instancia disparó, que sí es cierta. Solo se excluye si ambas raíces son familias conocidas y distintas (no relacionadas).
        fun compatible(b: Blind, op: Op) = b.family == null || op.steps.any { hookClass(it.hook) !in FAMILIES || hookClass(it.hook) == b.family }
        val byInst = ops.groupBy { it.cls to it.hash }
        for (list in byInst.values) list.forEachIndexed { i, op ->
            // la incertidumbre se arrastra hasta un RESET CONFIRMADO (un cierre con retorno capturado de esta instancia, o un init capturado
            // de esta operación): ni una pausa larga ni el fin de la operación anterior prueban que el receptor se reseteó
            val lo = maxOf(list.take(i).mapNotNull { it.closeRetId }.maxOrNull() ?: 0L, op.steps.firstOrNull { it.method in INIT }?.id ?: 0L)
            val hi = op.closeRetId ?: Long.MAX_VALUE
            if (blind.any { it.id in (lo + 1) until hi && compatible(it, op) }) op.unattributed = true
        }
        val closed = current.filter { (k, op) -> op.closeRetId != null && blind.none { it.id > op.closeRetId!! && compatible(it, op) } }.keys
        return Result(ops, orphans, caps.maxOfOrNull { it.row.id } ?: 0, closed = closed)
    }
}
