package com.lordmacu.inspector.store

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Exporta una sesión a `Documents/AppInspector/<pkg>/<AAAA-MM-DD_HH-mm>_<versión>.inspector`; una exportación a la vez. */
class Exporter(context: Context) {
    private val ctx = context.applicationContext ?: context

    suspend fun exportToDocuments(pkg: String, sessionId: Long): Uri = lock.withLock {
        withContext(Dispatchers.IO) {
            val job = coroutineContext.job
            val cancelled = { job.isCancelled }
            val store = SessionStores.get(ctx, pkg)
            val info = store.sessions().firstOrNull { it.id == sessionId } ?: throw IllegalArgumentException("sesión $sessionId inexistente")
            val ver = info.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(40)
            val name = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date(info.startedAt)) + "_$ver.inspector"
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Files.FileColumns.DISPLAY_NAME, name)
                put(MediaStore.Files.FileColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Files.FileColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/AppInspector/$pkg/")
                put(MediaStore.Files.FileColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Files.getContentUri("external"), values) ?: error("no se pudo crear el archivo en Documentos")
            try {
                val out = resolver.openOutputStream(uri) ?: error("no se pudo abrir el archivo en Documentos")
                out.use { SessionArchive.export(store, sessionId, shotsDir(ctx, pkg, sessionId), it, File(ctx.cacheDir, "export"), cancelled) }
                resolver.update(uri, ContentValues().apply { put(MediaStore.Files.FileColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
            uri
        }
    }

    companion object {
        private val lock = Mutex()

        /** Carpeta de capturas de una sesión (la llena la Task 5; aquí se exporta e importa). */
        fun shotsDir(context: Context, pkg: String, sessionId: Long) = File(context.filesDir, "shots/$pkg/$sessionId")
    }
}
