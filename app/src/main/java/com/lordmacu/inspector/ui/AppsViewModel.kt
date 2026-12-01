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

class AppsViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app.applicationContext
    private val settings = InspectorSettings.getInstance(ctx)
    private val daemon = DaemonClient()
    private val stores = HashMap<String, SessionStore>()

    val apps = MutableStateFlow<List<AppEntry>>(emptyList())
    val enabled: StateFlow<Set<String>> = settings.enabledApps.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())
    val live: StateFlow<Map<String, LiveSession>> =
        InspectorConnection.live.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    val sessions = MutableStateFlow<Map<String, List<SessionInfo>>>(emptyMap())

    /** null = aún no se sabe; true = inspectord respondió a `status`. */
    val daemonOk = MutableStateFlow<Boolean?>(null)
    val overlayGranted = MutableStateFlow(true)
    val accessibilityOn = MutableStateFlow(true)

    init {
        InspectorConnection.bind(ctx)
        viewModelScope.launch { apps.value = withContext(Dispatchers.IO) { loadApps() } }
        viewModelScope.launch {
            while (true) {
                daemonOk.value = withContext(Dispatchers.IO) { daemon.status().isSuccess }
                refreshSessions()
                delay(3_000)
            }
        }
        refreshPermissions()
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

    private fun storeFor(pkg: String) = synchronized(stores) { stores.getOrPut(pkg) { SessionStore(ctx, pkg) } }

    fun refreshSessions() {
        viewModelScope.launch {
            val en = settings.enabledApps.first()
            sessions.value = withContext(Dispatchers.IO) {
                en.associateWith { pkg -> runCatching { storeFor(pkg).sessions() }.getOrDefault(emptyList()) }
            }
        }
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

    fun delete(pkg: String, id: Long) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { storeFor(pkg).delete(id) }
            refreshSessions()
        }
    }

    override fun onCleared() {
        synchronized(stores) { stores.values.forEach { it.close() }; stores.clear() }
    }
}
