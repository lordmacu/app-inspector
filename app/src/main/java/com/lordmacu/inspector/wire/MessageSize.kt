package com.lordmacu.inspector.wire

/**
 * Estimación (por exceso) de la memoria que ocupa un mensaje decodificado en el heap: sirve para acotar por bytes
 * los búferes del Inspector, no para nada exacto.
 */
object MessageSize {
    private const val OBJ = 32L

    fun of(m: AgentMessage): Long = when (m) {
        is AgentMessage.Enter -> OBJ + 48 + m.args.sumOf { of(it) }
        is AgentMessage.Exit -> OBJ + 48 + of(m.value)
        is AgentMessage.MethodDef -> OBJ + str(m.classSig) + str(m.name) + str(m.sig)
        is AgentMessage.ThreadName -> OBJ + str(m.name)
        is AgentMessage.Hello -> OBJ + str(m.processName)
        is AgentMessage.Dropped -> OBJ
        is AgentMessage.HookDef -> OBJ + str(m.category) + str(m.name)
        is AgentMessage.Hook -> OBJ + 48 + m.values.sumOf { of(it) }
        is AgentMessage.HooksResult -> OBJ + m.results.size * OBJ
        is AgentMessage.NativeLibs -> OBJ + m.libs.sumOf { OBJ + str(it.name) + str(it.path) }
        is AgentMessage.AgentCaps -> OBJ
        is AgentMessage.ReplyStatus -> OBJ + str(m.message)
        is AgentMessage.HeapHistoResult -> OBJ + m.rows.sumOf { OBJ + str(it.classSig) }
        is AgentMessage.HeapObject -> OBJ + str(m.classSig) + m.fields.sumOf { OBJ + str(it.name) + str(it.type) + of(it.value) }
        is AgentMessage.HeapRefs -> OBJ + m.refs.sumOf { OBJ + str(it.classSig) + str(it.via) }
        is AgentMessage.AllocStats -> OBJ + m.classes.sumOf { OBJ + str(it.classSig) } +
            m.sites.sumOf { s -> OBJ + str(s.classSig) + s.frames.sumOf { OBJ + str(it.cls) + str(it.method) } }
        is AgentMessage.IvParked -> OBJ + m.frames.sumOf { OBJ + str(it.cls) + str(it.method) + str(it.sig) } + m.locals.sumOf { of(it) }
        is AgentMessage.IvResumed -> OBJ
        is AgentMessage.IvFrame -> OBJ + m.locals.sumOf { of(it) }
        is AgentMessage.IvEvent -> OBJ + str(m.detail)
        is AgentMessage.CallResult -> OBJ + of(m.value) + str(m.excClass) + str(m.excMessage)
        is AgentMessage.Methods -> OBJ + m.methods.sumOf { OBJ + str(it.cls) + str(it.name) + str(it.sig) }
        is AgentMessage.Modules -> OBJ + m.modules.sumOf { OBJ + 16 + str(it.name) + str(it.path) }
        is AgentMessage.NativeHits -> OBJ + m.hits.sumOf { OBJ + 16 + it.ctx.size }
        is AgentMessage.NativeBytes -> OBJ + 16 + m.data.size
        is AgentMessage.HandleBytes -> OBJ + 24 + m.data.size
        is AgentMessage.NativeHookList -> OBJ + m.hooks.sumOf { OBJ + 24 + str(it.desc) + str(it.dump) }
        is AgentMessage.ClassList -> OBJ + m.classes.sumOf { c -> OBJ + str(c.cls) + str(c.superName) + c.interfaces.sumOf { OBJ + str(it) } + c.methods.sumOf { OBJ + str(it.name) + str(it.sig) } }
        is AgentMessage.DexHits -> OBJ + m.hits.sumOf { OBJ + 24 + str(it.region) }
        is AgentMessage.Unknown -> OBJ + m.payload.size
    }

    private fun of(l: IvLocal) = OBJ + str(l.name) + str(l.sig) + of(l.value)

    fun of(v: WireValue): Long = when (v) {
        is WireValue.Str -> OBJ + str(v.text)
        is WireValue.Obj -> OBJ + str(v.classSig)
        is WireValue.Arr -> OBJ + str(v.classSig)
        is WireValue.Boxed -> OBJ + str(v.classSig) + of(v.value)
        is WireValue.Bytes -> OBJ + 16 + v.data.size
        else -> OBJ
    }

    private fun str(s: String) = 40L + 2L * s.length
}
