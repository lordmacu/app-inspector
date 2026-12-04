package com.lordmacu.inspector.query

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.lordmacu.inspector.service.InspectorConnection
import com.lordmacu.inspector.store.InspectorSettings
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread

/** Puerta única del proceso (las solicitudes viven en memoria: si el proceso muere, la solicitud se pierde y hay que repetirla). */
object GrantGates {
    private val grants = PendingGrants()
    @Volatile private var gate: GrantGate? = null

    fun get(context: Context): GrantGate = gate ?: synchronized(this) {
        gate ?: GrantGate(grants, { pkg, kind, on -> applyGrant(context.applicationContext, pkg, kind, on) }, { pkg, kind -> notifyGrant(context.applicationContext, pkg, kind) })
            .also { gate = it }
    }

    private suspend fun applyGrant(ctx: Context, pkg: String, kind: GrantKind, on: Boolean) {
        val settings = InspectorSettings.getInstance(ctx)
        when (kind) {
            GrantKind.CALL -> {
                settings.setAllowCall(pkg, on)
                InspectorConnection.service.value?.interventions(pkg)?.logAllowChange(on, "llamar")
            }
            GrantKind.INTERVENE -> {
                val svc = InspectorConnection.service.value
                svc?.setIntervene(pkg, on) ?: settings.setIntervene(pkg, on)
                svc?.interventions(pkg)?.logAllowChange(on, "intervenir")
            }
        }
    }

    private const val CHANNEL = "inspector_confirm"

    private fun notifyGrant(ctx: Context, pkg: String, kind: GrantKind): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED || !nm.areNotificationsEnabled()) return false
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Confirmaciones de la PC", NotificationManager.IMPORTANCE_HIGH))
        val id = (pkg + kind.name).hashCode()
        fun action(act: String, title: String): Notification.Action {
            val i = Intent(ctx, GrantReceiver::class.java).setAction(act).putExtra("pkg", pkg).putExtra("kind", kind.name)
            // el aviso lleva el pedido en el intent; el receptor no está exportado y el PendingIntent es inmutable
            val pi = PendingIntent.getBroadcast(ctx, id + act.hashCode(), i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return Notification.Action.Builder(0, title, pi).build()
        }
        val n = Notification.Builder(ctx, CHANNEL)
            .setContentTitle("La PC pide permitir ${kind.label} en $pkg")
            .setContentText("Solo acepta si fuiste tú.")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setTimeoutAfter(120_000).setAutoCancel(true)
            .addAction(action(GrantReceiver.ALLOW, "Permitir")).addAction(action(GrantReceiver.DENY, "Rechazar"))
            .build()
        nm.notify(id, n)
        return true
    }

    internal fun cancelNotification(ctx: Context, pkg: String, kind: GrantKind) =
        ctx.getSystemService(NotificationManager::class.java).cancel((pkg + kind.name).hashCode())
}

/** Receptor NO exportado de los botones del aviso. */
class GrantReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pkg = intent.getStringExtra("pkg") ?: return
        val kind = runCatching { GrantKind.valueOf(intent.getStringExtra("kind") ?: "") }.getOrNull() ?: return
        val pending = goAsync()
        thread(isDaemon = true, name = "inspector-grant") {
            try {
                val gate = GrantGates.get(context)
                if (intent.action == ALLOW) runCatching { runBlocking { gate.confirm(pkg, kind) } } else gate.reject(pkg, kind)
                GrantGates.cancelNotification(context, pkg, kind)
            } finally { pending.finish() }
        }
    }

    companion object {
        const val ALLOW = "com.lordmacu.inspector.GRANT_ALLOW"
        const val DENY = "com.lordmacu.inspector.GRANT_DENY"
    }
}
