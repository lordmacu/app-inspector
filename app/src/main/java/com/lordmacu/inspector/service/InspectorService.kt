package com.lordmacu.inspector.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import com.lordmacu.inspector.agent.AgentClient
import com.lordmacu.inspector.daemon.DaemonClient
import com.lordmacu.inspector.store.InspectorSettings
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class InspectorService : Service() {
    inner class LocalBinder : Binder() { val service get() = this@InspectorService }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val daemon = DaemonClient()
    private val stores = HashMap<String, SessionStore>()
    private val jobs = HashMap<String, Job>()
    private val clients = HashMap<String, AgentClient>()
    private val versions = HashMap<String, String>()
    private val recorder by lazy { SessionRecorder(::storeFor) { System.currentTimeMillis() } }
    private val _live = MutableStateFlow<Map<String, LiveSession>>(emptyMap())
    val live: StateFlow<Map<String, LiveSession>> = _live

    private fun storeFor(pkg: String) =
        synchronized(stores) { stores.getOrPut(pkg) { SessionStore(applicationContext, pkg) } }

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        synchronized(clients) { clients.values.forEach { it.close() } }
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "App Inspector", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("App Inspector").setContentText("Inspeccionando apps")
            .setSmallIcon(android.R.drawable.ic_menu_info_details).setOngoing(true).build()
    }

    private fun versionOf(pkg: String): String =
        runCatching { packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull() ?: "?"

    /** Una sesión por lanzamiento; relanzar la misma app cierra la anterior. */
    fun launch(pkg: String, traceFromStart: Boolean) {
        val job: Job
        synchronized(jobs) {
            val prev = jobs[pkg]
            job = scope.launch(start = CoroutineStart.LAZY) {
                prev?.cancelAndJoin()
                val version = versionOf(pkg)
                synchronized(versions) { versions[pkg] = version }
                val filters = InspectorSettings.getInstance(applicationContext).effective(pkg, version).first()
                val pid = daemon.launch(pkg, traceFromStart, filters.include).getOrThrow()
                val client = AgentClient(pid)
                try {
                    client.connect()
                    synchronized(clients) { clients[pkg] = client }
                    client.send(Commands.filters(filters.include, filters.exclude))
                    if (traceFromStart) client.send(Commands.start())
                    recorder.record(pkg, version, pid, client.messagesFlow()) { s ->
                        _live.update { it + (pkg to s) }
                    }
                } finally {
                    synchronized(clients) { if (clients[pkg] === client) clients.remove(pkg) }
                    client.close()
                }
            }
            jobs[pkg] = job
        }
        job.start()
    }

    fun setCapturing(pkg: String, on: Boolean) {
        val c = synchronized(clients) { clients[pkg] } ?: return
        scope.launch {
            runCatching { c.send(if (on) Commands.start() else Commands.stop()) }
            _live.update { m -> m[pkg]?.let { m + (pkg to it.copy(capturing = on)) } ?: m }
        }
    }

    fun pushFilters(pkg: String) {
        val c = synchronized(clients) { clients[pkg] } ?: return
        scope.launch {
            val v = synchronized(versions) { versions[pkg] } ?: versionOf(pkg)
            val f = InspectorSettings.getInstance(applicationContext).effective(pkg, v).first()
            runCatching { c.send(Commands.filters(f.include, f.exclude)) }
        }
    }

    /** Lectura bloqueante en un hilo propio; cancelar cierra el socket y destraba el read. */
    private fun AgentClient.messagesFlow(): Flow<AgentMessage> = callbackFlow {
        val reader = launch(Dispatchers.IO) {
            try {
                for (m in messages()) if (trySend(m).isFailure) break
                close()
            } catch (e: Throwable) {
                close(e)
            }
        }
        awaitClose { this@messagesFlow.close(); reader.cancel() }
    }

    companion object {
        private const val CHANNEL = "inspector"
        private const val NOTIF_ID = 1
    }
}
