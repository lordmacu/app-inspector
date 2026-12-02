package com.lordmacu.inspector.ui.bubble

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lordmacu.inspector.store.SnapshotStore
import com.lordmacu.inspector.ui.inspect.UiNode
import com.lordmacu.inspector.ui.inspect.UiSnapshot
import com.lordmacu.inspector.ui.inspect.UiTree
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class Loaded(val snap: UiSnapshot, val bmp: android.graphics.Bitmap?)

/** Visor de una instantánea: la imagen escalada con el rectángulo de cada nodo visible; tocar uno muestra su detalle. */
@Composable
internal fun SnapshotViewer(ctrl: BubbleController, pkg: String, id: Long, onBack: () -> Unit) {
    val store = remember(pkg) { ctrl.storeFor(pkg) }
    val displayW = LocalContext.current.resources.displayMetrics.widthPixels
    val loaded by produceState<Result<Loaded>?>(null, id) {
        value = runCatching {
            withContext(Dispatchers.IO) {
                val (snap, file) = SnapshotStore.load(store, id)
                Loaded(snap, BitmapFactory.decodeFile(file.path))
            }
        }
    }
    var picked by remember(id) { mutableStateOf<UiNode?>(null) }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        TextButton(onClick = onBack) { Text("Volver") }
        val res = loaded
        val l = res?.getOrNull()
        when {
            res == null -> Text("Abriendo la instantánea…", fontSize = 12.sp, color = Muted)
            l == null -> Text("No se pudo abrir la instantánea.", fontSize = 12.sp, color = Amber)
            l.bmp == null -> Text("Sin imagen: la pantalla estaba en negro, la app bloquea capturas o el archivo ya no está.", fontSize = 12.sp, color = Amber)
            else -> {
                // Los límites van en píxeles de pantalla y la imagen se estira al ancho de la vista: factor = ancho de la vista / ancho de pantalla.
                // Los límites van en píxeles de la pantalla capturada (guardados con el árbol), no de la pantalla de ahora.
                val sw = l.snap.screenW.takeIf { it > 0 } ?: displayW
                val img = remember(l) { l.bmp.asImageBitmap() }
                Box(Modifier.fillMaxWidth()) {
                    Image(
                        img, "Captura de la app con los elementos marcados", Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth,
                    )
                    Canvas(
                        Modifier.matchParentSize().pointerInput(l) {
                            detectTapGestures { o ->
                                val f = size.width / sw.toFloat()
                                picked = UiTree.hitTest(l.snap, (o.x / f).toInt(), (o.y / f).toInt())
                            }
                        }.semantics { contentDescription = "Toca un elemento para ver su detalle" },
                    ) {
                        val f = size.width / sw.toFloat()
                        l.snap.nodes.filter { it.visible && it.r > it.l && it.b > it.t }.forEach {
                            drawRect(Color(0x6600B0FF), Offset(it.l * f, it.t * f), Size((it.r - it.l) * f, (it.b - it.t) * f), style = Stroke(1f))
                        }
                        picked?.let {
                            drawRect(Amber, Offset(it.l * f, it.t * f), Size((it.r - it.l) * f, (it.b - it.t) * f), style = Stroke(4f))
                        }
                    }
                }
                Text("${l.snap.nodes.size} elementos${if (l.snap.truncated) " (lectura cortada por tamaño o tiempo)" else ""}", fontSize = 11.sp, color = Muted)
                picked?.let { n ->
                    SelectionContainer {
                        Column(Modifier.fillMaxWidth().padding(top = 6.dp).background(Color(0x22FFFFFF), RoundedCornerShape(6.dp)).padding(6.dp)) {
                            nodeDetail(n).forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp) }
                        }
                    }
                } ?: Text("Toca un elemento de la imagen para ver su detalle.", fontSize = 11.sp, color = Muted)
            }
        }
    }
}

