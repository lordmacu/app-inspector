package com.lordmacu.inspector.api

import com.lordmacu.inspector.wire.InputValue

/** Convierte los argumentos JSON a los `ivalue` que pide la firma del método elegido. Errores en español. */
object ArgParser {
    private val HANDLE = Regex("^#[0-9]{1,18}$")
    private val AT_HASH = Regex("^[A-Za-z0-9_.$\\[;/]{1,300}@[0-9a-fA-F]{1,8}$")
    private val TEXT_LIKE = setOf("Ljava/lang/String;", "Ljava/lang/CharSequence;", "Ljava/lang/Object;", "Ljava/io/Serializable;", "Ljava/lang/Comparable;")

    /** `#12` o `Clase@1a2b`: una referencia a un objeto de la app, no un texto. */
    fun isHandleRef(s: String) = HANDLE.matches(s) || AT_HASH.matches(s)

    /** Tipos de los parámetros de una firma `(IJ[Ljava/lang/String;)V`. */
    fun params(sig: String): List<String> {
        if (!sig.startsWith("(")) throw ApiException("Firma inválida: $sig")
        val out = ArrayList<String>()
        var i = 1
        while (i < sig.length && sig[i] != ')') {
            val start = i
            while (i < sig.length && sig[i] == '[') i++
            if (i >= sig.length) throw ApiException("Firma inválida: $sig")
            if (sig[i] == 'L') { i = sig.indexOf(';', i); if (i < 0) throw ApiException("Firma inválida: $sig") }
            i++
            out += sig.substring(start, minOf(i, sig.length))
        }
        if (i >= sig.length) throw ApiException("Firma inválida: $sig")
        return out
    }

    fun typeName(t: String): String = when (t) {
        "I" -> "int"
        "J" -> "long"
        "S" -> "short"
        "B" -> "byte"
        "C" -> "char"
        "Z" -> "boolean"
        "F" -> "float"
        "D" -> "double"
        else -> if (t.startsWith("L")) t.drop(1).removeSuffix(";").replace('/', '.') else t
    }

    private fun isRef(t: String) = t.startsWith("L") || t.startsWith("[")

    /** 0 = no cabe; mayor = encaje más exacto (lo usa [OverloadPicker] para desempatar). */
    fun score(type: String, v: JsonValue): Int = when (v) {
        is JsonValue.JInt -> when (type) {
            "I" -> if (v.v in Int.MIN_VALUE..Int.MAX_VALUE) 5 else 0
            "J" -> 4
            "S" -> if (v.v in Short.MIN_VALUE..Short.MAX_VALUE) 3 else 0
            "B" -> if (v.v in Byte.MIN_VALUE..Byte.MAX_VALUE) 3 else 0
            "D", "F" -> 1
            "Ljava/lang/Integer;" -> if (v.v in Int.MIN_VALUE..Int.MAX_VALUE) 2 else 0
            "Ljava/lang/Long;" -> 2
            "Ljava/lang/Short;" -> if (v.v in Short.MIN_VALUE..Short.MAX_VALUE) 2 else 0
            "Ljava/lang/Byte;" -> if (v.v in Byte.MIN_VALUE..Byte.MAX_VALUE) 2 else 0
            "Ljava/lang/Object;", "Ljava/lang/Number;" -> 1
            else -> 0
        }
        is JsonValue.JDec -> when (type) {
            "D" -> 5
            "F" -> 4
            "Ljava/lang/Double;", "Ljava/lang/Float;" -> 2
            "Ljava/lang/Object;", "Ljava/lang/Number;" -> 1
            else -> 0
        }
        is JsonValue.JBool -> when (type) {
            "Z" -> 5
            "Ljava/lang/Boolean;" -> 2
            "Ljava/lang/Object;" -> 1
            else -> 0
        }
        JsonValue.JNull -> if (isRef(type)) 2 else 0
        is JsonValue.JRef -> if (isRef(type)) (if (type == "Ljava/lang/String;") 1 else 4) else 0
        is JsonValue.JBytes -> arrayScore(type, "[B")
        is JsonValue.JInts -> arrayScore(type, "[I")
        is JsonValue.JLongs -> arrayScore(type, "[J")
        is JsonValue.JStrings -> arrayScore(type, "[Ljava/lang/String;")
        is JsonValue.JStr -> when {
            isHandleRef(v.v) && isRef(type) -> if (type in TEXT_LIKE) 1 else 3
            type == "Ljava/lang/String;" -> 5
            type == "C" -> if (v.v.length == 1) 3 else 0
            type == "Ljava/lang/Character;" -> if (v.v.length == 1) 2 else 0
            type in TEXT_LIKE -> 1
            else -> 0
        }
    }

    private fun arrayScore(type: String, want: String) = if (type == want) 5 else 0

    /** `resolveHandle` recibe `#n` o `Clase@hash` y devuelve el handle del agente. */
    suspend fun convert(sig: String, args: List<JsonValue>, resolveHandle: suspend (String) -> Long): List<InputValue> {
        val ps = params(sig)
        if (ps.size != args.size) throw ApiException("Ese método pide ${ps.size} argumento(s) y llegaron ${args.size}")
        return ps.mapIndexed { i, t -> one(i + 1, t, args[i], resolveHandle) }
    }

    private fun show(v: JsonValue) = when (v) {
        is JsonValue.JInt -> v.v.toString()
        is JsonValue.JDec -> v.v.toString()
        is JsonValue.JBool -> v.v.toString()
        is JsonValue.JStr -> "\"" + v.v.take(40) + "\""
        JsonValue.JNull -> "null"
        is JsonValue.JRef -> "{ref:" + v.v + "}"
        is JsonValue.JBytes -> "byte[${v.v.size}]"
        is JsonValue.JInts -> "int[${v.v.size}]"
        is JsonValue.JLongs -> "long[${v.v.size}]"
        is JsonValue.JStrings -> "String[${v.v.size}]"
    }

    private suspend fun one(n: Int, t: String, v: JsonValue, resolve: suspend (String) -> Long): InputValue {
        if (v is JsonValue.JRef) {
            if (score(t, v) == 0) throw ApiException("El argumento $n debe ser de tipo ${typeName(t)} y llegó un objeto ${show(v)}")
            return InputValue.Handle(resolve(v.v))
        }
        if (v is JsonValue.JStr && isHandleRef(v.v) && isRef(t) && t !in TEXT_LIKE) return InputValue.Handle(resolve(v.v))
        if (score(t, v) == 0) {
            if (v is JsonValue.JStr && isRef(t)) {
                throw ApiException("El argumento $n debe ser un objeto de tipo ${typeName(t)}: usa #n (handle) o Clase@hash; llegó ${show(v)}")
            }
            throw ApiException("El argumento $n debe ser de tipo ${typeName(t)} y llegó ${show(v)}")
        }
        return when (v) {
            is JsonValue.JInt -> when (t) {
                "I" -> InputValue.I(v.v.toInt())
                "J" -> InputValue.J(v.v)
                "S" -> InputValue.S(v.v.toShort())
                "B" -> InputValue.B(v.v.toByte())
                "D" -> InputValue.D(v.v.toDouble())
                "F" -> InputValue.F(v.v.toFloat())
                "Ljava/lang/Integer;" -> InputValue.Boxed(t, InputValue.I(v.v.toInt()))
                "Ljava/lang/Long;" -> InputValue.Boxed(t, InputValue.J(v.v))
                "Ljava/lang/Short;" -> InputValue.Boxed(t, InputValue.S(v.v.toShort()))
                "Ljava/lang/Byte;" -> InputValue.Boxed(t, InputValue.B(v.v.toByte()))
                else -> if (v.v in Int.MIN_VALUE..Int.MAX_VALUE) InputValue.Boxed("Ljava/lang/Integer;", InputValue.I(v.v.toInt()))
                else InputValue.Boxed("Ljava/lang/Long;", InputValue.J(v.v))
            }
            is JsonValue.JDec -> when (t) {
                "D" -> InputValue.D(v.v)
                "F" -> InputValue.F(v.v.toFloat())
                "Ljava/lang/Float;" -> InputValue.Boxed(t, InputValue.F(v.v.toFloat()))
                else -> InputValue.Boxed("Ljava/lang/Double;", InputValue.D(v.v))
            }
            is JsonValue.JBool -> if (t == "Z") InputValue.Z(v.v) else InputValue.Boxed("Ljava/lang/Boolean;", InputValue.Z(v.v))
            JsonValue.JNull -> InputValue.Null
            is JsonValue.JRef -> throw IllegalStateException()
            is JsonValue.JBytes -> InputValue.Bytes(v.v)
            is JsonValue.JInts -> InputValue.Ints(v.v)
            is JsonValue.JLongs -> InputValue.Longs(v.v)
            is JsonValue.JStrings -> InputValue.Strings(v.v)
            is JsonValue.JStr -> when (t) {
                "C" -> InputValue.C(v.v[0])
                "Ljava/lang/Character;" -> InputValue.Boxed(t, InputValue.C(v.v[0]))
                else -> InputValue.Str(v.v)
            }
        }
    }
}
