package com.lordmacu.inspector.query

import android.content.Context
import com.lordmacu.inspector.service.InspectorConnection
import com.lordmacu.inspector.store.InspectorSettings

/** Puerta única del proceso. */
object GrantGates {
    @Volatile private var gate: GrantGate? = null

    fun get(context: Context): GrantGate = gate ?: synchronized(this) {
        gate ?: GrantGate { pkg, kind, on -> applyGrant(context.applicationContext, pkg, kind, on) }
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
}
