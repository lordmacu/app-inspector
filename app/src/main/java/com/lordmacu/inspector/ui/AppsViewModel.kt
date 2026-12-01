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
        storeErrors.value = r.errors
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
            withContext(Dispatchers.IO) { storeFor(pkg).rename(id, name) }
            refreshSessions()
        }
    }

    companion object {
        const val POLL_MS = 3_000L
    }

    fun delete(pkg: String, id: Long) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { storeFor(pkg).delete(id) }
            refreshSessions()
        }
    }
}
