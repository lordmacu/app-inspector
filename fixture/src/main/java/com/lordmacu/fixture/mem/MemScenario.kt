package com.lordmacu.fixture.mem

/** Escenarios de memoria con valores conocidos. [log] recibe las marcas `*-done`; [pausaMs] se acorta en los tests. */
object MemScenario {
    val SCENARIOS = setOf("memory", "memory-leak", "memory-free", "alloc", "alloc-fast", "capture", "capture-burst", "text", "statics")

    fun usuario() = Usuario("ana", Perfil("admin", arrayOf("lectura", "escritura")))

    fun memory(log: (String) -> Unit) {
        synchronized(Cache.INSTANCIA) {
            val e = Cache.INSTANCIA.entradas
            if (e.isEmpty()) { e.add(Entrada("k1", 1)); e.add(Entrada("k2", 2)); e.add(Entrada("k3", 3)) }
        }
        log("memory-done")
    }

    fun leak(log: (String) -> Unit) {
        val total = synchronized(Fuga.RETENIDAS) {
            for (i in 0 until 1000) Fuga.RETENIDAS.add(Fuga(i))
            Fuga.RETENIDAS.size
        }
        log("memory-leak-done total=$total")
    }

    fun free(log: (String) -> Unit, gc: () -> Unit = { gcDoble(200) }) {
        synchronized(Fuga.RETENIDAS) { Fuga.RETENIDAS.clear() }
        gc()
        log("memory-free-done")
    }

    fun alloc(log: (String) -> Unit, durMs: Long = 2000) {
        val ms = Generador.crear(durMs = durMs)
        log("alloc-done ms=$ms")
    }

    /** Sin pausas: mide el costo real del muestreo de asignaciones (la variante `alloc` pasa 2 s durmiendo). */
    fun allocFast(log: (String) -> Unit) {
        val ms = Generador.crear(total = 1_000_000, durMs = 0)
        log("alloc-fast-done ms=$ms")
    }

    /** Devuelve el valor que ve quien llama tras mutar el token. */
    fun capturaUna(sesion: Sesion = Sesion()): String {
        val token = sesion.iniciar(usuario())
        token.valor = "tk-usado"
        return token.valor
    }

    fun capture(log: (String) -> Unit, gc: () -> Unit = { gcDoble(200) }) {
        capturaUna()
        gc()
        log("capture-done")
    }

    fun burst(log: (String) -> Unit) {
        val t0 = System.nanoTime()
        for (i in 0 until 500) capturaUna(Sesion().also { it.siguiente = "tk-b$i" })
        log("capture-burst-done ms=${(System.nanoTime() - t0) / 1_000_000}")
    }

    private fun dominio() = listOf("ejemplo", "test").joinToString(".")

    fun text(log: (String) -> Unit) {
        synchronized(Contacto::class.java) {
            if (Contacto.ACTUAL == null) {
                val correo = "correo-fx@" + dominio()
                Contacto.ACTUAL = Contacto(correo, correo.toByteArray(Charsets.UTF_8))
            }
        }
        log("text-done")
    }

    fun statics(log: (String) -> Unit) {
        log("statics-init modo=${Config.MODO} nivel=${Config.NIVEL}")
        // carga sin inicializar (initialize=false): no corre el <clinit>; forName no se pliega en R8
        val nombre = "com.lordmacu.fixture.mem." + listOf("Config", "Tardia").joinToString("")
        Class.forName(nombre, false, MemScenario::class.java.classLoader)
        log("statics-load ConfigTardia")
        log("statics-done")
    }

    /** Cada escenario en su hilo (los de captura y alloc con el nombre del brief); false si [sc] no es de memoria. */
    fun run(sc: String, log: (String) -> Unit): Boolean {
        val cuerpo: () -> Unit = when (sc) {
            "memory" -> { { memory(log) } }
            "memory-leak" -> { { leak(log) } }
            "memory-free" -> { { free(log) } }
            "alloc" -> { { alloc(log) } }
            "alloc-fast" -> { { allocFast(log) } }
            "capture" -> { { capture(log) } }
            "capture-burst" -> { { burst(log) } }
            "text" -> { { text(log) } }
            "statics" -> { { statics(log) } }
            else -> return false
        }
        val nombre = when (sc) { "alloc", "alloc-fast" -> "fx-alloc"; "capture" -> "fx-capture"; else -> "fx-mem" }
        Thread(cuerpo, nombre).start()
        return true
    }

    private fun gcDoble(esperaMs: Long) {
        repeat(2) { Runtime.getRuntime().gc(); Thread.sleep(esperaMs) }
    }
}
