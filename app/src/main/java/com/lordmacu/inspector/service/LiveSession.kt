package com.lordmacu.inspector.service

/** DISCONNECTED: se perdió el enlace pero la app y su socket siguen vivos: se puede reconectar. */
enum class SessionState { STARTING, RECORDING, ENDED, FAILED, DISCONNECTED }

/**
 * Estado de una captura de objetos (por nombre de gancho `cap.Clase.método`). [state]: 0 instalada, 1 se armará al cargar su clase,
 * 2 no disponible, 3 inválida, null = aún sin respuesta del agente. [omitted] y [trimmed] son los acumulados del agente; [stored] las guardadas.
 */
data class CaptureLive(val state: Int? = null, val omitted: Long = 0, val trimmed: Long = 0, val stored: Long = 0, val note: String? = null)

/** Estado de una vigilancia de campo en la conexión actual. [note]: "instalada", "se armará al cargar su clase" o el error. */
data class StateLive(val watchId: Int? = null, val note: String? = null)

data class LiveSession(
    val pkg: String,
    val sessionId: Long,
    val eventCount: Long,
    val dropped: Long,
    val capturing: Boolean,
    val state: SessionState = SessionState.RECORDING,
    val error: String? = null,
    /** Aviso para el usuario (p. ej. freno automático); se borra al reanudar a mano. */
    val notice: String? = null,
    /** pid de la app (0 mientras no se conoce). */
    val pid: Int = 0,
    /** Mensajes de tipo desconocido (agente más nuevo) que se saltaron. */
    val unknown: Long = 0,
    /** Eventos de ganchos (red, prefs, SQL…) recibidos: aparte de la traza. */
    val hooks: Long = 0,
    /** Descartes de ganchos (parte `hooks` de DROPPED; el resto es traza). */
    val hookDropped: Long = 0,
    /** Mensajes de ganchos `capp.` (capturas de predicado): se cuentan aparte y no entran en [eventCount] ni en [brakeCount]. */
    val predicateEvents: Long = 0,
    /** Resumen de los ganchos de pantalla pedidos al conectar ("Pantallas: 4 instalados, 2 pendientes…"); null si no hubo. */
    val screenHooks: String? = null,
    /** Bits de AGENT_CAPS de esta conexión (0 = aún no llegó o agente viejo: sin Memoria). */
    val memCaps: Int = 0,
    /** Versión del protocolo que anunció el agente en su HELLO (0 = aún no llegó). */
    val helloVersion: Int = 0,
    /** Bits de intervención de AGENT_CAPS (INTERVENE 4, STEP 8, EARLY_RETURN 16); 0 = sin intervención en esta conexión. */
    val ivCaps: Int = 0,
    /** Librerías nativas de red detectadas por el agente (su tráfico no lo ven los ganchos Java). */
    val nativeLibs: List<com.lordmacu.inspector.wire.NativeLib> = emptyList(),
    /** Capturas de objetos por nombre de gancho: estado, omitidas y recortadas (visibles para el usuario). */
    val captures: Map<String, CaptureLive> = emptyMap(),
    /** Vigilancias de campo por [com.lordmacu.inspector.state.StateWatch.key]. */
    val stateWatches: Map<String, StateLive> = emptyMap(),
    /** Resumen de los contenedores estándar pedidos ("Contenedores: 3 instalados…"); null = interruptor apagado o sin respuesta aún. */
    val stateFrameworks: String? = null,
) {
    /** Lo que muestrea [AutoBrake]: traza + descartes globales; los eventos de capturas de predicado quedan fuera (R6: nunca pausan la sesión). */
    fun brakeCount(): Long = eventCount + dropped
}
