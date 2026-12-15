package com.lordmacu.inspector.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/** Paquete de la app en primer plano según [ForegroundWatcher]; null si se desconoce. */
object ForegroundApp {
    private val _pkg = MutableStateFlow<String?>(null)
    val pkg: StateFlow<String?> = _pkg

    internal fun update(pkg: String?) {
        _pkg.value = pkg
    }
}

/**
 * Enlace único (por proceso) con [InspectorService]: lo comparten la pantalla Apps y la burbuja.
 * Se enlaza con el contexto de aplicación y no se desenlaza: vive lo que vive el proceso.
 */
object InspectorConnection {
    private val _service = MutableStateFlow<InspectorService?>(null)
    val service: StateFlow<InspectorService?> = _service
    private var bound = false

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            _service.value = (binder as? InspectorService.LocalBinder)?.service
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            _service.value = null
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val live: Flow<Map<String, LiveSession>> = service.flatMapLatest { it?.live ?: flowOf(emptyMap()) }

    fun bind(context: Context) = synchronized(this) {
        if (bound) return@synchronized
        val app = context.applicationContext
        bound = app.bindService(Intent(app, InspectorService::class.java), conn, Context.BIND_AUTO_CREATE)
    }

    /** Pasa el servicio a primer plano (para que la grabación sobreviva) y lanza [pkg] con el agente. */
    suspend fun launch(context: Context, pkg: String, traceFromStart: Boolean, traceMain: Boolean = false, nativeTls: Boolean = false, memCap: String = "", late: Boolean = false, procs: List<String> = emptyList(), webviewDbg: Boolean = false) {
        val app = context.applicationContext
        app.startForegroundService(Intent(app, InspectorService::class.java))
        bind(app)
        service.filterNotNull().first().launch(pkg, traceFromStart, traceMain, nativeTls, memCap, late, procs, webviewDbg)
    }
}
