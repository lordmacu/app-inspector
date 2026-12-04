package com.lordmacu.inspector.store

import com.lordmacu.inspector.util.writeAtomically
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import java.io.File

class InspectorSettings private constructor(context: Context) {
    companion object {
        private val instances = java.util.concurrent.ConcurrentHashMap<String, InspectorSettings>()

        /** Una instancia por filesDir: DataStore no admite dos sobre el mismo archivo. */
        fun getInstance(context: Context): InspectorSettings {
            val app = context.applicationContext ?: context
            // computeIfAbsent es atómico: getOrPut podía crear dos DataStore sobre el mismo archivo.
            return instances.computeIfAbsent(app.filesDir.absolutePath) { InspectorSettings(app) }
        }
    }

    private val filesDir: File = context.filesDir
    private val store: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) { File(filesDir, "datastore/inspector_settings.preferences_pb") }

    private val enabledKey = stringSetPreferencesKey("enabled_apps")

    val enabledApps: Flow<Set<String>> = store.data.map { it[enabledKey] ?: emptySet() }

    // Edit + escritura del archivo en bloque: dos cambios rápidos podían dejar en disco el conjunto viejo (el daemon diría "no habilitada").
    private val enabledLock = kotlinx.coroutines.sync.Mutex()

    suspend fun setEnabled(pkg: String, on: Boolean) = enabledLock.withLock {
        val updated = store.edit { p ->
            val cur = p[enabledKey] ?: emptySet()
            p[enabledKey] = if (on) cur + pkg else cur - pkg
        }
        writeEnabledFile(updated[enabledKey] ?: emptySet())
    }

    /** Reescribe enabled-apps.txt desde DataStore (fuente de verdad): al arrancar, por si quedó desfasado. */
    suspend fun syncEnabledFile() = enabledLock.withLock {
        writeEnabledFile(enabledApps.first())
    }

    /** El daemon root lee este archivo: tmp en el mismo directorio + rename atómico. */
    private fun writeEnabledFile(apps: Set<String>) {
        writeAtomically(File(filesDir, "enabled-apps.txt"), apps.sorted().joinToString("") { "$it\n" }.toByteArray())
    }

    private val exportOnCloseKey = booleanPreferencesKey("export_on_close")

    /** Exportar cada sesión a Documents/AppInspector al cerrarla (por defecto NO: el archivo puede incluir tokens y capturas). */
    val exportOnClose: Flow<Boolean> = store.data.map { it[exportOnCloseKey] ?: false }

    suspend fun setExportOnClose(on: Boolean) { store.edit { it[exportOnCloseKey] = on } }

    private fun incKey(pkg: String) = stringPreferencesKey("include:$pkg")
    private fun excKey(pkg: String) = stringPreferencesKey("exclude:$pkg")
    private fun excModeKey(pkg: String) = intPreferencesKey("excmode:$pkg")

    /** Modo de excepciones del agente para [pkg]: 1 (por defecto) o 2 (también dónde se atrapan; más lento). */
    fun excMode(pkg: String): Flow<Int> = store.data.map { p -> (p[excModeKey(pkg)] ?: 1).takeIf { it in 0..2 } ?: 1 }

    /** Apps con exc=2 (una sola lectura, sin importar si están habilitadas). */
    suspend fun excDeepApps(): Set<String> = store.data.first().asMap()
        .filter { (k, v) -> k.name.startsWith("excmode:") && v == 2 }.keys.map { it.name.removePrefix("excmode:") }.toSet()

    suspend fun setExcMode(pkg: String, mode: Int) {
        require(mode in 0..2)
        store.edit { p -> p[excModeKey(pkg)] = mode }
    }

    private fun allowCallKey(pkg: String) = booleanPreferencesKey("allowcall:$pkg")

    /** Permitir llamar métodos desde la PC/Claude: por app y apagado por defecto. */
    fun allowCall(pkg: String): Flow<Boolean> = store.data.map { it[allowCallKey(pkg)] ?: false }

    suspend fun allowCallApps(): Set<String> = store.data.first().asMap()
        .filter { (k, v) -> k.name.startsWith("allowcall:") && v == true }.keys.map { it.name.removePrefix("allowcall:") }.toSet()

    suspend fun setAllowCall(pkg: String, on: Boolean) { store.edit { it[allowCallKey(pkg)] = on } }

    private fun interveneKey(pkg: String) = booleanPreferencesKey("intervene:$pkg")

    /** Permiso de intervenir (puntos de parada, reglas de valores y de red) en [pkg]: apagado por defecto. Aplica al siguiente lanzamiento. */
    fun intervene(pkg: String): Flow<Boolean> = store.data.map { it[interveneKey(pkg)] ?: false }

    suspend fun setIntervene(pkg: String, on: Boolean) { store.edit { it[interveneKey(pkg)] = on } }

    /** Apps con el permiso de intervenir encendido. */
    suspend fun interveneApps(): Set<String> = store.data.first().asMap()
        .filter { (k, v) -> k.name.startsWith("intervene:") && v == true }.keys.map { it.name.removePrefix("intervene:") }.toSet()

    private fun mutedKey(pkg: String, version: String) = stringSetPreferencesKey("muted:$pkg:$version")

    private fun split(s: String?): List<String> = s?.split('\n')?.filter { it.isNotEmpty() } ?: emptyList()

    private fun baseExclude(p: Preferences, pkg: String): List<String> =
        p[excKey(pkg)]?.let { split(it) } ?: FilterSet.APP_PRESET.exclude

    fun filters(pkg: String): Flow<FilterSet> = store.data.map { p ->
        FilterSet(include = split(p[incKey(pkg)]), exclude = baseExclude(p, pkg))
    }

    suspend fun setFilters(pkg: String, f: FilterSet) {
        store.edit { p ->
            p[incKey(pkg)] = f.include.joinToString("\n")
            p[excKey(pkg)] = f.exclude.joinToString("\n")
        }
    }

    fun muted(pkg: String, version: String): Flow<Set<String>> =
        store.data.map { it[mutedKey(pkg, version)] ?: emptySet() }

    suspend fun mute(pkg: String, version: String, prefix: String) {
        store.edit { p -> p[mutedKey(pkg, version)] = (p[mutedKey(pkg, version)] ?: emptySet()) + prefix }
    }

    fun effective(pkg: String, version: String): Flow<FilterSet> = store.data.map { p ->
        val muted = (p[mutedKey(pkg, version)] ?: emptySet()).sorted()
        FilterSet(split(p[incKey(pkg)]), (baseExclude(p, pkg) + muted).distinct())
    }
}
