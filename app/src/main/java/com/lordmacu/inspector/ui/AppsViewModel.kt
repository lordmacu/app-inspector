package com.lordmacu.inspector.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lordmacu.inspector.daemon.DaemonClient
import com.lordmacu.inspector.service.ForegroundWatcher
import com.lordmacu.inspector.service.InspectorConnection
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.store.InspectorSettings
import com.lordmacu.inspector.store.SessionInfo
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.store.SessionStoreTooNewException
import com.lordmacu.inspector.store.SessionStores
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AppEntry(val pkg: String, val label: String)

class LoadedSessions(val sessions: Map<String, List<SessionInfo>>, val errors: Map<String, String>)

/** Sesiones por app; una base ilegible no tumba a las demás: su mensaje va a `errors` para mostrarlo en su fila. */
internal fun loadSessionsFor(pkgs: Set<String>, storeFor: (String) -> SessionStore): LoadedSessions {
    val errors = HashMap<String, String>()
    val sessions = pkgs.associateWith { pkg ->
        try {
            storeFor(pkg).sessions()
        } catch (e: SessionStoreTooNewException) {
            errors[pkg] = e.message ?: "base de sesiones más nueva"
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }
    return LoadedSessions(sessions, errors)
}

/** Estado del mapping de R8 de una app para su versión instalada. [classes] null = no hay mapping de esa versión. */
data class MappingState(val version: String, val classes: Int?, val message: String? = null, val ready: Boolean = true)

/** "mapping.txt: 1.2 (3045 clases)" o, sin él, "mapping.txt: ninguno para la versión 1.2". */
internal fun mappingLine(m: MappingState?): String = when {
    m == null -> ""
    !m.ready -> "mapping.txt: servicio no listo"
    m.version == "?" -> "mapping.txt: no se pudo leer la versión instalada"
    m.classes == null -> "mapping.txt: ninguno para la versión ${m.version}"
    m.classes < 0 -> "mapping.txt: ${m.version}"
    else -> "mapping.txt: ${m.version} (${m.classes} ${if (m.classes == 1) "clase" else "clases"})"
}

/** ¿Alguna clase real del mapping empieza por los dos primeros segmentos del paquete de la app (`com.arkiv`)? */
internal fun mappingMatchesPackage(d: com.lordmacu.inspector.mapping.Deobfuscator, pkg: String): Boolean {
    val root = pkg.split('.').take(2).joinToString(".") + "."
    var hit = false
    d.forEachClass { real, _ -> if (real.startsWith(root)) hit = true }
    return hit
}

class AppsViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app.applicationContext
    private val settings = InspectorSettings.getInstance(ctx)
    private val daemon = DaemonClient()

    val apps = MutableStateFlow<List<AppEntry>>(emptyList())
    val enabled: StateFlow<Set<String>> = settings.enabledApps.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())
    val live: StateFlow<Map<String, LiveSession>> =
        InspectorConnection.live.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    val sessions = MutableStateFlow<Map<String, List<SessionInfo>>>(emptyMap())

    /** Apps cuya base de sesiones no se pudo abrir (p. ej. la creó una versión más nueva): mensaje en español. */
    val storeErrors = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Mapping de R8 por app habilitada (de su versión instalada); el mensaje es el último resultado de importar. */
    val mappings = MutableStateFlow<Map<String, MappingState>>(emptyMap())

    private fun versionOf(pkg: String): String =
        runCatching { ctx.packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull() ?: "?"

    private fun loadMappings(pkgs: Set<String>) {
        val svc = InspectorConnection.service.value
        val fresh = pkgs.associateWith { pkg ->
            val v = versionOf(pkg)
            val info = runCatching { svc?.mappingInfo(pkg)?.firstOrNull { it.version == v } }.getOrNull()
            MappingState(v, info?.classes, ready = svc != null)
        }
        // update{}: el sondeo (IO) y la importación (main) escriben a la vez; el mensaje de importar se conserva.
        mappings.update { old -> old + fresh.mapValues { (p, m) -> m.copy(message = old[p]?.message) } }
    }

    private var allLoaded = false
    private var appsSeen = -1

    /** Importa el `mapping.txt` elegido (OpenDocument) para la versión instalada de [pkg]; el archivo se lee por flujo. */
    fun importMapping(pkg: String, uri: android.net.Uri) {
        viewModelScope.launch {
            val v = versionOf(pkg)
            val msg = withContext(Dispatchers.IO) {
                if (v == "?") return@withContext "No se pudo leer la versión instalada de la app: no se importa (se guardaría bajo un nombre inválido)."
                val svc = InspectorConnection.service.value ?: return@withContext "El servicio del Inspector no está listo; reintenta en unos segundos."
                try {
                    val input = ctx.contentResolver.openInputStream(uri) ?: return@withContext "No se pudo abrir el archivo."
                    val n = input.use { svc.saveMapping(pkg, v, it, com.lordmacu.inspector.query.QueryProtocol.MAX_MAPPING_BYTES) }
                    val d = runCatching { svc.mappingFor(pkg, v) }.getOrNull()
                    "Importado para la versión $v: $n clases." +
                        if (d != null && !mappingMatchesPackage(d, pkg)) {
                            " Ninguna clase del mapping empieza por el paquete de $pkg (puede ser normal si el código usa otro paquete): verifica que sea el mapping.txt de la versión $v."
                        } else ""
                } catch (e: IllegalArgumentException) {
                    "El archivo no es un mapping.txt de R8 válido (vacío, sin clases o más grande de lo permitido)."
                } catch (e: OutOfMemoryError) {
                    "El mapping.txt es demasiado grande para analizarlo en este teléfono."
                } catch (e: Exception) {
                    "No se pudo importar el archivo: ${e.message ?: "error de lectura"}."
                }
            }
            withContext(Dispatchers.IO) { loadMappings(setOf(pkg)) }
            mappings.update { it + (pkg to (it[pkg] ?: MappingState(v, null)).copy(message = msg)) }
        }
    }

    /** Apps con "registrar dónde se atrapan las excepciones" (exc=2 del agente). */
    val excDeep = MutableStateFlow<Set<String>>(emptySet())

    /** Apps con una escritura en curso: el sondeo no pisa su casilla. */
    private val excPending = java.util.Collections.synchronizedSet(HashSet<String>())

    fun setExcDeep(pkg: String, on: Boolean) {
        excPending += pkg
        excDeep.value = if (on) excDeep.value + pkg else excDeep.value - pkg
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) { settings.setExcMode(pkg, if (on) 2 else 1) } } finally { excPending -= pkg }
        }
    }

    val allowCall = MutableStateFlow<Set<String>>(emptySet())

    private val allowPending = java.util.Collections.synchronizedSet(HashSet<String>())

    fun setAllowCall(pkg: String, on: Boolean) {
        allowPending += pkg
        allowCall.value = if (on) allowCall.value + pkg else allowCall.value - pkg
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) { settings.setAllowCall(pkg, on) } } finally { allowPending -= pkg }
        }
    }

    /** Apps con el permiso de intervenir (ajuste `intervene:<pkg>`); como [excDeep], con escritura en curso protegida. */
    val interveneOn = MutableStateFlow<Set<String>>(emptySet())
    private val ivPending = java.util.Collections.synchronizedSet(HashSet<String>())

    fun setIntervene(pkg: String, on: Boolean) {
        ivPending += pkg
        interveneOn.value = if (on) interveneOn.value + pkg else interveneOn.value - pkg
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    // Con el servicio vivo, apagarlo también deshace lo activo en la sesión.
                    InspectorConnection.service.value?.setIntervene(pkg, on) ?: settings.setIntervene(pkg, on)
                }
            } finally { ivPending -= pkg }
        }
    }

    /** null = aún no se sabe; true = inspectord respondió a `status`. */
    val daemonOk = MutableStateFlow<Boolean?>(null)
    val overlayGranted = MutableStateFlow(true)
    val accessibilityOn = MutableStateFlow(true)

    init {
        InspectorConnection.bind(ctx)
        viewModelScope.launch { apps.value = withContext(Dispatchers.IO) { loadApps() } }
        refreshPermissions()
    }

    /**
     * Refresco periódico (daemon + sesiones). Lo corre la Activity con `repeatOnLifecycle(STARTED)`: en segundo
     * plano no consulta nada. Las sesiones traen `event_count` de la tabla (sin COUNT(*) sobre los eventos).
     */
    suspend fun pollWhileVisible() {
        while (true) {
            daemonOk.value = withContext(Dispatchers.IO) { daemon.status().isSuccess }
            loadSessions()
            delay(POLL_MS)
        }
    }

    private suspend fun loadSessions() {
        val en = runCatching { settings.enabledApps.first() }.getOrDefault(emptySet())
        val r = withContext(Dispatchers.IO) { loadSessionsFor(en, ::storeFor) }
        sessions.value = r.sessions
        val stored = withContext(Dispatchers.IO) { runCatching { settings.excDeepApps() }.getOrDefault(emptySet()) }
        val keep = synchronized(excPending) { excPending.toSet() }
        excDeep.value = stored.filter { it !in keep }.toSet() + excDeep.value.filter { it in keep }
        val ivStored = withContext(Dispatchers.IO) { runCatching { settings.interveneApps() }.getOrDefault(emptySet()) }
        val ivKeep = synchronized(ivPending) { ivPending.toSet() }
        interveneOn.value = ivStored.filter { it !in ivKeep }.toSet() + interveneOn.value.filter { it in ivKeep }
        storeErrors.value = r.errors
        val allowStored = withContext(Dispatchers.IO) { runCatching { settings.allowCallApps() }.getOrDefault(allowCall.value) }
        val allowKeep = synchronized(allowPending) { allowPending.toSet() }
        allowCall.value = allowStored.filter { it !in allowKeep }.toSet() + allowCall.value.filter { it in allowKeep }
        // Todas las apps listadas una vez (y cada vez que cambia algo del servicio); después solo las habilitadas.
        withContext(Dispatchers.IO) {
            // La lista de apps cambió (instalación/desinstalación): se vuelve a leer el mapping de todas.
            val n = apps.value.size
            if (n != appsSeen) { appsSeen = n; allLoaded = false }
            val all = !allLoaded && n > 0
            loadMappings(if (all) en + apps.value.map { it.pkg } else en)
            if (all && InspectorConnection.service.value != null) allLoaded = true
        }
    }

    /** Reconecta (sin relanzarla) con la app [pkg] cuyo enlace se perdió y que sigue viva. */
    fun reconnect(pkg: String) {
        InspectorConnection.service.value?.reconnect(pkg)
    }

    private fun loadApps(): List<AppEntry> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .map { AppEntry(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
            .filter { it.pkg != ctx.packageName }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
    }

    private fun storeFor(pkg: String): SessionStore = SessionStores.get(ctx, pkg)

    fun refreshSessions() {
        viewModelScope.launch { loadSessions() }
    }

    fun refreshPermissions() {
        overlayGranted.value = Settings.canDrawOverlays(ctx)
        val me = ComponentName(ctx, ForegroundWatcher::class.java)
        val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        accessibilityOn.value = list.split(':').mapNotNull { ComponentName.unflattenFromString(it) }.any { it == me }
    }

    fun setEnabled(pkg: String, on: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { settings.setEnabled(pkg, on) }
            refreshSessions()
        }
    }

    fun launch(pkg: String, fromStart: Boolean) {
        viewModelScope.launch { InspectorConnection.launch(ctx, pkg, fromStart) }
    }

    fun rename(pkg: String, id: Long, name: String) {
        viewModelScope.launch {
            // un error de la BD (bloqueada, disco) no debe tumbar la app
            runCatching { withContext(Dispatchers.IO) { storeFor(pkg).rename(id, name) } }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; android.util.Log.e("AppsViewModel", "rename falló", it) }
            refreshSessions()
        }
    }

    companion object {
        const val POLL_MS = 3_000L
    }

    /** Último resultado de exportar una sesión, por app (texto en español para su fila). */
    val sessionMessage = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Exportación en curso por app ("Exportando…"): bloquea otra y se puede cancelar. */
    val sessionBusy = MutableStateFlow<Map<String, String>>(emptyMap())
    private val sessionJobs = HashMap<String, kotlinx.coroutines.Job>()

    val exportOnClose: StateFlow<Boolean> = settings.exportOnClose.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    fun setExportOnClose(on: Boolean) { viewModelScope.launch(Dispatchers.IO) { settings.setExportOnClose(on) } }

    fun cancelSessionJob(pkg: String) { sessionJobs[pkg]?.cancel() }

    private fun runSessionJob(pkg: String, busy: String, block: suspend () -> String) {
        if (pkg in sessionBusy.value) return
        sessionBusy.update { it + (pkg to busy) }
        sessionMessage.update { it - pkg }
        sessionJobs[pkg] = viewModelScope.launch {
            val msg = try { block() } catch (e: kotlinx.coroutines.CancellationException) { "Operación cancelada." }
            sessionBusy.update { it - pkg }; sessionJobs.remove(pkg)
            sessionMessage.update { it + (pkg to msg) }
            loadSessions()
        }
    }

    fun exportSession(pkg: String, id: Long) = runSessionJob(pkg, "Exportando… $EXPORT_PRIVACY") {
        withContext(Dispatchers.IO) {
            try {
                com.lordmacu.inspector.store.Exporter(ctx).exportToDocuments(pkg, id)
                "Sesión exportada a Documents/AppInspector/$pkg/. $EXPORT_PRIVACY"
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { "No se pudo exportar la sesión (revisa el espacio libre)." }
        }
    }

    fun delete(pkg: String, id: Long) {
        viewModelScope.launch {
            // un error de la BD (bloqueada, disco) no debe tumbar la app
            runCatching { withContext(Dispatchers.IO) { storeFor(pkg).delete(id) } }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; android.util.Log.e("AppsViewModel", "delete falló", it) }
            refreshSessions()
        }
    }
}

/** Aviso de privacidad de las exportaciones (el interruptor de exportar al cerrar usa el mismo texto). */
internal const val EXPORT_PRIVACY = "Las sesiones exportadas quedan en Documents y pueden incluir tokens, cabeceras y capturas."
