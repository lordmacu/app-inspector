package com.lordmacu.inspector.query

enum class GrantKind(val label: String) { CALL("llamar"), INTERVENE("intervenir") }

/** Solicitudes de la PC pendientes de confirmar en el teléfono: una por app+tipo, vencen a los [ttlMs]; repetir la renueva. */
class PendingGrants(private val now: () -> Long = System::currentTimeMillis, private val ttlMs: Long = 120_000) {
    private val expires = HashMap<Pair<String, GrantKind>, Long>()

    @Synchronized fun request(pkg: String, kind: GrantKind) { expires[pkg to kind] = now() + ttlMs }

    @Synchronized fun isPending(pkg: String, kind: GrantKind): Boolean {
        val e = expires[pkg to kind] ?: return false
        if (e <= now()) { expires.remove(pkg to kind); return false }
        return true
    }

    /** Consume la solicitud: true solo si existía y no había vencido. */
    @Synchronized fun take(pkg: String, kind: GrantKind): Boolean = isPending(pkg, kind) && expires.remove(pkg to kind) != null

    @Synchronized fun reject(pkg: String, kind: GrantKind) { expires.remove(pkg to kind) }
}

/**
 * Permisos por app: encender y apagar se aplican siempre de inmediato, también desde la PC (decisión del dueño). La ruta de
 * solicitud pendiente con aviso en el teléfono ([confirm], [notify]) queda sin uso desde [set]; se conserva el receptor del aviso.
 */
class GrantGate(
    private val grants: PendingGrants,
    private val apply: suspend (String, GrantKind, Boolean) -> Unit,
    private val notify: (String, GrantKind) -> Boolean,
) {
    enum class Outcome { APPLIED, PENDING, NO_NOTIFICATIONS }

    @Suppress("UNUSED_PARAMETER")
    suspend fun set(pkg: String, kind: GrantKind, on: Boolean, fromPc: Boolean): Outcome {
        grants.reject(pkg, kind); apply(pkg, kind, on); return Outcome.APPLIED
    }

    /** El usuario pulsó Permitir: activa si la solicitud sigue vigente. */
    suspend fun confirm(pkg: String, kind: GrantKind): Boolean {
        if (!grants.take(pkg, kind)) return false
        apply(pkg, kind, true); return true
    }

    fun reject(pkg: String, kind: GrantKind) = grants.reject(pkg, kind)
    fun isPending(pkg: String, kind: GrantKind) = grants.isPending(pkg, kind)
}
