package com.lordmacu.inspector.store

import android.content.ContentValues
import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.ui.inspect.BlackScreenException
import com.lordmacu.inspector.ui.inspect.ScreenshotTaker
import com.lordmacu.inspector.ui.inspect.UiMarkWriter
import com.lordmacu.inspector.ui.inspect.UiSnapshot
import com.lordmacu.inspector.ui.inspect.UiSnapshotter
import com.lordmacu.inspector.ui.inspect.UiTree
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** [note]: aviso para el usuario (p. ej. se guardó el árbol sin imagen). */
data class SnapshotInfo(val id: Long, val ts: Long, val screen: String?, val traceSeq: Long, val note: String? = null)

/**
 * Instantáneas de interfaz: árbol (JSON + gzip) en `ui_snapshots`; PNG en `files/shots/<pkg>/<sesión>/<id>.png` (solo privado del
 * Inspector, ver [SessionStore.shotsDir]). La fila guarda solo `<id>.png`; borrar la sesión borra la carpeta.
 */
object SnapshotStore {
    private val PNG_NAME = Regex("[0-9]+\\.png")

    /** `id` es único en toda la base (el visor y `shot` lo piden sin sesión). Primero la fila (bajo candado), luego el archivo. */
    fun save(store: SessionStore, sessionId: Long, snap: UiSnapshot, png: ByteArray?, screen: String?, traceSeq: Long): Long {
        val db = store.writableDatabase
        val gz = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(UiTree.toJson(snap).toByteArray()) } }.toByteArray()
        val id = synchronized(store) {
            val next = db.rawQuery("SELECT COALESCE(MAX(id),0)+1 FROM ui_snapshots", null).use { it.moveToFirst(); it.getLong(0) }
            db.insertOrThrow("ui_snapshots", null, ContentValues().apply {
                put("session_id", sessionId); put("id", next); put("ts", snap.ts); put("trace_seq", traceSeq)
                put("screen", screen); put("tree", gz); put("png", if (png != null) "$next.png" else "")
            })
            next
        }
        if (png == null) return id  // sin imagen: la fila queda con png vacío
        try {
            val dir = store.shotsDir(sessionId)
            dir.mkdirs()
            File(dir, "$id.png").writeBytes(png)
        } catch (e: Exception) {
            db.delete("ui_snapshots", "id=?", arrayOf("$id")) // solo la fila propia: cada guardado tiene su id y su archivo
            throw e
        }
        return id
    }

    fun list(store: SessionStore, sessionId: Long): List<SnapshotInfo> = store.readableDatabase.rawQuery(
        "SELECT id, ts, screen, trace_seq FROM ui_snapshots WHERE session_id=? ORDER BY id", arrayOf("$sessionId"),
    ).use { c -> buildList { while (c.moveToNext()) add(SnapshotInfo(c.getLong(0), c.getLong(1), c.getString(2), c.getLong(3))) } }

    fun load(store: SessionStore, id: Long): Pair<UiSnapshot, File> = store.readableDatabase.rawQuery(
        "SELECT session_id, tree, png FROM ui_snapshots WHERE id=?", arrayOf("$id"),
    ).use { c ->
        require(c.moveToFirst()) { "no existe la instantánea $id" }
        val name = c.getString(2).orEmpty()
        require(name.isEmpty() || PNG_NAME.matches(name)) { "nombre de captura no válido" } // la fila puede venir de un archivo importado
        val json = GZIPInputStream(c.getBlob(1).inputStream()).use { String(it.readBytes()) }
        UiTree.fromJson(json) to File(store.shotsDir(c.getLong(0)), name.ifEmpty { "$id.png" }) // vacío: sin imagen (el archivo no existe)
    }

    /** Árbol + captura de la app en primer plano, guardados con la sesión que graba. Falla con [IllegalStateException] (mensaje en español). */
    suspend fun capture(
        store: SessionStore, pkg: String, live: LiveSession?, snapshotter: UiSnapshotter?, taker: ScreenshotTaker?,
    ): SnapshotInfo {
        check(live != null && UiMarkWriter.recordable(live)) { "no hay sesión grabando de $pkg" }
        checkNotNull(snapshotter) { "el servicio de accesibilidad no está listo" }
        val taken = checkNotNull(taker) { "el servicio de accesibilidad no está listo" }
        val tree = checkNotNull(snapshotter.take(pkg)) { "la app $pkg no está en pantalla" }
        val res = taken.take()
        // Pantalla negra: se guarda el árbol sin imagen y se avisa; otros fallos abortan.
        val black = res.exceptionOrNull() as? BlackScreenException
        val bmp = if (black != null) null else res.getOrElse { throw IllegalStateException(it.message ?: "No se pudo capturar la pantalla.") }
        val snap = if (bmp != null) tree.copy(screenW = bmp.width, screenH = bmp.height) else tree // límites en píxeles de pantalla; el PNG se reduce
        val png = bmp?.let { ScreenshotTaker.encodePng(it) }
        val open = store.openScreens(live.sessionId)
        val screen = (open.lastOrNull { it.kind == ScreenKind.ACTIVITY } ?: open.lastOrNull())?.name
        val id = save(store, live.sessionId, snap, png, screen, live.eventCount)
        return SnapshotInfo(id, snap.ts, screen, live.eventCount, black?.let { "${it.message}: se guardó el árbol sin imagen." })
    }
}
