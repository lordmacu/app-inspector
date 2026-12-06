package com.lordmacu.fixture.estado

// Vigilancia del valor de retorno (watch Clase.método@return): `Repo` tiene un método que devuelve String y otro que
// devuelve byte[]. El escenario los llama N veces desde OTRA clase (RetornoScenario) para que el escritor de cada cambio
// sea el llamador real (regla de la Task 1). R8 conserva `Repo` ofuscado (fixture/proguard-rules.pro) y sin inlinear.
class Repo {
    // Devuelve un valor distinto por llamada (ret-0, ret-1, …): así hay N cambios y el último es el valor final.
    fun cargar(i: Int): String {
        val sb = StringBuilder("ret-")
        sb.append(i)
        return sb.toString()
    }

    // byte[] en little-endian con `i`: distinto por llamada; el Inspector lo muestra en hex.
    fun leerBytes(i: Int): ByteArray {
        val b = ByteArray(4)
        for (k in 0 until 4) b[k] = ((i ushr (8 * k)) and 0xff).toByte()
        return b
    }
}

object RetornoScenario {
    @JvmStatic @Volatile var retenidoM: Any? = null
    @JvmStatic @Volatile var retenido: Repo? = null  // retenido para que su etiqueta (objId) no se recicle

    fun correr(n: Int, log: (String) -> Unit) {
        val repo = Repo(); retenido = repo
        var last = ""; var bytes = 0
        repeat(n) { i -> last = repo.cargar(i); bytes += repo.leerBytes(i).size }
        // Carga las clases anotadas de api/Firmada.kt (e2e de `classes --annotated`)
        val fm = com.lordmacu.fixture.api.Firmada(); fm.campo = "c"
        retenidoM = com.lordmacu.fixture.api.Marcada()  // retenida: R8 no la quita y la clase queda cargada
        bytes += fm.firmar("d").length + com.lordmacu.fixture.api.ConKeep().hola().length
        log("estado retorno cargar=$last bytes=$bytes")
        log("estado retorno listo")
    }
}
