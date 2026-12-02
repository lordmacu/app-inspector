package com.lordmacu.inspector.store

import android.content.ContentValues
import android.content.Context
import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.service.LiveSession
import com.lordmacu.inspector.ui.inspect.ScreenshotTaker
import com.lordmacu.inspector.ui.inspect.UiMarkWriter
import com.lordmacu.inspector.ui.inspect.UiSnapshot
import com.lordmacu.inspector.ui.inspect.UiSnapshotter
import com.lordmacu.inspector.ui.inspect.UiTree
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

data class SnapshotInfo(val id: Long, val ts: Long, val screen: String?, val traceSeq: Long)

/** Instantáneas de interfaz: árbol (JSON + gzip) en `ui_snapshots`, PNG en `files/shots/<pkg>/<sesión>/<id>.png` (solo privado del Inspector). */
object SnapshotStore {
    /** `id` es único en toda la base de la app (el visor y `shot` lo piden sin sesión). */
    fun save(store: SessionStore, shotsDir: File, sessionId: Long, snap: UiSnapshot, png: ByteArray, screen: String?, traceSeq: Long): Long {
        val db = store.writableDatabase
        val id = db.rawQuery("SELECT COALESCE(MAX(id),0)+1 FROM ui_snapshots", null).use { it.moveToFirst(); it.getLong(0) }
        val file = File(File(shotsDir, "$sessionId"), "$id.png")
        file.parentFile!!.mkdirs()
        file.writeBytes(png)
        val gz = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(UiTree.toJson(snap).toByteArray()) } }.toByteArray()
        try {
            db.insertOrThrow("ui_snapshots", null, ContentValues().apply {
                put("session_id", sessionId); put("id", id); put("ts", snap.ts); put("trace_seq", traceSeq)
                put("screen", screen); put("tree", gz); put("png", file.absolutePath)
            })
        } catch (e: Exception) { file.delete(); throw e }
        return id
    }

    fun list(store: SessionStore, sessionId: Long): List<SnapshotInfo> = store.readableDatabase.rawQuery(
        "SELECT id, ts, screen, trace_seq FROM ui_snapshots WHERE session_id=? ORDER BY id", arrayOf("$sessionId"),
    ).use { c -> buildList { while (c.moveToNext()) add(SnapshotInfo(c.getLong(0), c.getLong(1), c.getString(2), c.getLong(3))) } }

    fun load(store: SessionStore, id: Long): Pair<UiSnapshot, File> = store.readableDatabase.rawQuery(
        "SELECT tree, png FROM ui_snapshots WHERE id=?", arrayOf("$id"),
    ).use { c ->
        require(c.moveToFirst()) { "no existe la instantánea $id" }
        val json = GZIPInputStream(c.getBlob(0).inputStream()).use { String(it.readBytes()) }
        UiTree.fromJson(json) to File(c.getString(1))
    }

    /** Borra la sesión y sus capturas (la fila de `ui_snapshots` cae por ON DELETE CASCADE). */
    fun deleteSession(store: SessionStore, shotsDir: File, sessionId: Long) {
        store.delete(sessionId)
        File(shotsDir, "$sessionId").deleteRecursively()
    }

    fun shotsDir(context: Context, pkg: String) = File(File(context.filesDir, "shots"), pkg)

    /** Árbol + captura de la app en primer plano, guardados con la sesión que graba. Falla con [IllegalStateException] (mensaje en español). */
    suspend fun capture(
        context: Context, store: SessionStore, pkg: String, live: LiveSession?, snapshotter: UiSnapshotter?, taker: ScreenshotTaker?,
    ): Long {
        check(UiMarkWriter.recordable(live)) { "no hay sesión grabando de $pkg" }
        checkNotNull(snapshotter) { "el servicio de accesibilidad no está listo" }
        val taken = checkNotNull(taker) { "el servicio de accesibilidad no está listo" }
        val snap = checkNotNull(snapshotter.take(pkg)) { "la app $pkg no está en pantalla" }
        val bmp = taken.take().getOrElse { throw IllegalStateException(it.message ?: "no se pudo capturar la pantalla") }
        val png = ScreenshotTaker.encodePng(bmp)
        val screen = store.openScreens(live!!.sessionId).lastOrNull { it.kind != ScreenKind.A11Y }?.name
            ?: store.openScreens(live.sessionId).lastOrNull()?.name
        return save(store, shotsDir(context, pkg), live.sessionId, snap, png, screen, live.eventCount)
    }
}
