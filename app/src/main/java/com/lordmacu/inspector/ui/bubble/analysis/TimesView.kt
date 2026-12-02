package com.lordmacu.inspector.ui.bubble.analysis

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.analysis.Jank
import com.lordmacu.inspector.analysis.Profile
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage

/** Fila de "Tiempos": método, veces, total y propio. */
internal fun timeRow(name: String, calls: Long, totalNs: Long, selfNs: Long): String =
    "$name · ${calls}× · total ${durationText(totalNs)} · propio ${durationText(selfNs)}"

/** "Se trabó 82 ms · Lento.calcular" (el responsable es el método más profundo que explica el tirón). */
internal fun jankRow(j: Jank, name: String?): String =
    "Se trabó ${durationText(j.endTs - j.startTs)}" + (name?.let { " · $it" } ?: "") + if (j.unclosed) " (sin cierre: duración aproximada)" else ""

/** Dónde se traba la app: los métodos que más tiempo propio gastan y los tirones del hilo principal. */
@Composable
internal fun TimesView(profile: Profile?, janks: List<Jank>, methods: Map<Long, AgentMessage.MethodDef>, names: NameResolver, top: Int = 30, appPkg: String? = null) {
    if (profile == null) { Text("Calculando tiempos…", fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(8.dp)); return }
    fun name(k: Long) = methods[k]?.let { names.method(it) } ?: "#$k"
    val rows = profile.methods.values.sortedWith(compareByDescending<com.lordmacu.inspector.analysis.MethodStat> { appPkg != null && name(it.key).startsWith("$appPkg.") }.thenByDescending { it.selfNs }).take(top)
    Column(Modifier.fillMaxWidth()) {
        if (janks.isEmpty()) Text("Sin tirones en el hilo principal", fontSize = 12.sp, modifier = Modifier.padding(8.dp))
        LazyColumn(Modifier.fillMaxWidth()) {
            items(janks.take(20)) { Text(jankRow(it, it.responsibleKey?.let(::name)), fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) }
            items(rows) { Text(timeRow(name(it.key), it.calls, it.totalNs, it.selfNs), fontSize = 12.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) }
        }
    }
}
