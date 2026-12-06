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

    class Step(val id: Long, val ts: Long, val method: String, val sig: String, val args: List<ObjCopy>, val nested: Boolean) {
        var retId: Long? = null
        var ret: ObjCopy? = null
        val noReturn get() = retId == null
    }

    class Op(val cls: String, val hash: Int, val tid: Int, val algorithm: String?) {
        val steps = ArrayList<Step>()
        var closed = false
        val id get() = steps.first().id
        val endId get() = steps.maxOf { maxOf(it.id, it.retId ?: 0) }
        val open get() = !closed
        /** Empieza a mitad (sin init): su arranque quedó en la página anterior. */
        val partial get() = steps.first().method.let { it !in INIT && it in INPUT }
        /** Datos entrados (pasos no anidados) y salida del cierre; null si no hay bytes. */
        val input: WireValue.Bytes? get() = join(steps.filter { !it.nested && it.method in INPUT }.mapNotNull { inputOf(it) })
        val output: WireValue.Bytes? get() = steps.lastOrNull { it.method in FINAL && !it.nested }?.ret?.root as? WireValue.Bytes
        /** `SecretKeySpec.key` (campo `key` byte[]) hallado en el argumento de init. */
        val key: WireValue.Bytes? get() = steps.firstOrNull { it.method in INIT }?.args?.firstNotNullOfOrNull { a ->
            a.nodes.firstNotNullOfOrNull { n -> n.fields.firstOrNull { it.name == "key" && it.value is WireValue.Bytes }?.value as? WireValue.Bytes }
        }
    }

    class Orphan(val id: Long, val method: String, val reason: String)
    class Result(val ops: List<Op>, val orphans: List<Orphan>, val scannedTo: Long, val truncated: Boolean = false)

    private fun inputOf(s: Step): WireValue.Bytes? {
        val b = s.args.firstOrNull()?.root as? WireValue.Bytes ?: return null
        val off = (s.args.getOrNull(1)?.root as? WireValue.IntV)?.v
        val len = (s.args.getOrNull(2)?.root as? WireValue.IntV)?.v
        if (off == null || len == null || off < 0 || len < 0 || off + len > b.data.size) return b
        return WireValue.Bytes(b.data.copyOfRange(off, off + len), b.truncated, len.toLong())
    }

    private fun join(parts: List<WireValue.Bytes>): WireValue.Bytes? = if (parts.isEmpty()) null else
        WireValue.Bytes(parts.fold(ByteArray(0)) { a, p -> a + p.data }, parts.any { it.truncated }, parts.sumOf { it.totalLen })

    /** Nombre del método a partir del nombre del gancho `cap.Clase.método[_hash]`. */
    fun method(hook: String): String = hook.substringAfterLast('.').replace(Regex("_[0-9a-f]{6}$"), "")

    private fun rootNode(c: ObjCopy) = c.rootNode?.let { c.nodes.getOrNull(it) }

    private fun instanceOf(c: ObjCopy): Pair<String, Int>? = (c.root as? WireValue.Obj)?.let { r -> rootNode(c)?.let { it.classSig to it.hash } ?: (r.classSig to r.hash) }

    private fun str(c: ObjCopy, field: String): String? = (rootNode(c)?.fields?.firstOrNull { it.name == field }?.value as? WireValue.Str)?.text

    /** [caps] ascendentes por id. Un paso sin retorno emparejado queda `noReturn`; un retorno sin entrada o una entrada sin copia `this` van a orphans. */
    fun group(caps: List<Capture>): Result {
        val ops = ArrayList<Op>()
        val orphans = ArrayList<Orphan>()
        val current = HashMap<Pair<String, Int>, Op>()
        val pending = HashMap<Int, ArrayList<Pair<Step, Pair<String, Int>>>>()  // tid -> entradas sin retorno
        for (cap in caps) {
            val r = cap.row
            val m = method(r.name)
            val stack = pending.getOrPut(r.tid) { ArrayList() }
            if (r.phase == 1) {
                val i = stack.indexOfLast { it.first.method == m }
                if (i < 0) { orphans += Orphan(r.id, m, "retorno sin entrada"); continue }
                stack.removeAt(i).first.apply { retId = r.id; ret = cap.copies.firstOrNull { it.step == "ret" } }
                continue
            }
            val self = cap.copies.firstOrNull { it.step == "this" }
            val inst = self?.let(::instanceOf)
            if (self == null || inst == null) {
                orphans += Orphan(r.id, m, "sin copia this")
                stack += Step(r.id, r.ts, m, r.sig, emptyList(), false) to ("" to 0)  // su retorno se empareja y no sale como huérfano
                continue
            }
            val nested = stack.any { it.second == inst }
            val step = Step(r.id, r.ts, m, r.sig, cap.copies.filter { it.step.startsWith("arg") }.sortedBy { it.step.drop(3).toIntOrNull() ?: 0 }, nested)
            stack += step to inst
            var op = current[inst]
            if (op == null || (!nested && (op.closed || (m in INIT && op.steps.isNotEmpty()) || r.ts - op.steps.last().ts > GAP_NS))) {
                op = Op(inst.first, inst.second, r.tid, str(self, "algorithm") ?: str(self, "transformation"))
                current[inst] = op; ops += op
            }
            op.steps += step
            if (m in FINAL && !nested) op.closed = true
        }
        return Result(ops, orphans, caps.maxOfOrNull { it.row.id } ?: 0)
    }
}
