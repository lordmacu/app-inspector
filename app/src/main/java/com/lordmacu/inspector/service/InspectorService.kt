package com.lordmacu.inspector.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.util.Log
import com.lordmacu.inspector.agent.AgentClient
import com.lordmacu.inspector.daemon.DaemonClient
import com.lordmacu.inspector.store.InspectorSettings
import com.lordmacu.inspector.store.SessionStore
import com.lordmacu.inspector.store.SessionStores
import com.lordmacu.inspector.wire.AgentMessage
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class InspectorService : Service() {
    inner class LocalBinder : Binder() { val service get() = this@InspectorService }

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e("Inspector", "coroutine", e) },
    )
    private val daemon = DaemonClient()
    private val controller by lazy {
        SessionController(
            scope = scope,
            recorder = SessionRecorder(::storeFor) { System.currentTimeMillis() },
            resolve = { pkg ->
                val v = versionOf(pkg)
                v to InspectorSettings.getInstance(applicationContext).effective(pkg, v).first()
            },
            daemonLaunch = { pkg, trace, include -> daemon.launch(pkg, trace, include) },
            connect = { pid -> SocketLink(AgentClient(pid).also { it.connect() }) },
        )
    }
    val live: StateFlow<Map<String, LiveSession>> get() = controller.live

    private fun storeFor(pkg: String): SessionStore = SessionStores.get(applicationContext, pkg)

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Tiempo acotado para que cada grabador cierre su sesión (ended_at) antes de matar el scope.
        runCatching { runBlocking { controller.shutdown(2_000) } }
        scope.cancel()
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

    fun launch(pkg: String, traceFromStart: Boolean) = controller.launch(pkg, traceFromStart)
    fun setCapturing(pkg: String, on: Boolean) = controller.setCapturing(pkg, on)
    fun pushFilters(pkg: String) = controller.pushFilters(pkg)

    /** Lectura bloqueante en un hilo propio; cancelar cierra el socket y destraba el read. */
    private class SocketLink(private val client: AgentClient) : AgentLink {
        override fun send(frame: ByteArray) = client.send(frame)
        override fun close() = client.close()
        override fun messages(): Flow<AgentMessage> = callbackFlow {
            val reader = launch(Dispatchers.IO) {
                try {
                    // Envío bloqueante: si el grabador no da abasto, este hilo deja de leer el socket
                    // (contrapresión) y el agente descarta y cuenta en su lado.
                    for (m in client.messages()) if (trySendBlocking(m).isFailure) break
                    close()
                } catch (e: Throwable) {
                    close(e)
                }
            }
            awaitClose { client.close(); reader.cancel() }
        }.buffer(SessionRecorder.CAPACITY)
    }

    companion object {
        private const val CHANNEL = "inspector"
        private const val NOTIF_ID = 1
    }
}
