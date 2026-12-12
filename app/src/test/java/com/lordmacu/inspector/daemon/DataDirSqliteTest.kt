package com.lordmacu.inspector.daemon

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** `DataDirReader.sqliteQuery`: SQL read-only con el SQLite de Android sobre una BD del data dir (sin bajarla). */
@RunWith(RobolectricTestRunner::class)
class DataDirSqliteTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val tmp = File(ctx.cacheDir, "sqtmp-${System.nanoTime()}")

    private fun dirWithDb(setup: (SQLiteDatabase) -> Unit): File {
        val dir = File(ctx.cacheDir, "dd-${System.nanoTime()}").apply { mkdirs() }
        // sin android_metadata, como la BD de un app que no usa el locale de Android (así se ve si la copia lo mete)
        SQLiteDatabase.openDatabase(File(dir, "app.db").path, null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { setup(it) }
        return dir
    }

    // copia JVM: open() va por /proc/self/fd en Robolectric (no existe en Windows); open() se prueba en DataDirReaderTest
    private fun q(dir: File, sql: String, max: Int = 10, rel: String = "app.db") =
        DataDirReader.sqliteQuery(dir, "com.test", rel, sql, max, tmp) { r, dst -> File(dir, r).copyTo(dst, overwrite = true) }

    @Test fun selectReturnsColumnsAndRows() {
        val dir = dirWithDb { it.execSQL("CREATE TABLE t(a INTEGER, b TEXT)"); it.execSQL("INSERT INTO t VALUES (1,'x'),(2,'y')") }
        val json = q(dir, "SELECT a,b FROM t ORDER BY a", 100)
        assertTrue(json, json.contains("\"columns\":[\"a\",\"b\"]"))
        assertTrue(json, json.contains("\"rows\":[[1,\"x\"],[2,\"y\"]]"))
        assertTrue(json, json.contains("\"rowCount\":2") && json.contains("\"truncated\":false"))
    }

    @Test fun schemaViaSqliteMaster() {
        val dir = dirWithDb { it.execSQL("CREATE TABLE anime(id INTEGER PRIMARY KEY, name TEXT)") }
        val json = q(dir, "SELECT name FROM sqlite_master WHERE type='table'", 100)
        assertTrue(json, json.contains("\"anime\""))
    }

    @Test fun maxRowsTruncates() {
        val dir = dirWithDb { it.execSQL("CREATE TABLE t(a)"); it.execSQL("INSERT INTO t VALUES (1),(2),(3)") }
        val json = q(dir, "SELECT a FROM t ORDER BY a", 2)
        assertTrue(json, json.contains("\"rows\":[[1],[2]]") && json.contains("\"truncated\":true"))
    }

    @Test fun blobSummarized() {
        val dir = dirWithDb { it.execSQL("CREATE TABLE t(x BLOB)"); it.execSQL("INSERT INTO t VALUES (x'00112233445566778899aabbccddeeff00')") }
        val json = q(dir, "SELECT x FROM t", 10)
        assertTrue(json, json.contains("\"blob\":17") && json.contains("00112233"))
    }

    @Test fun badSqlThrowsSqlException() {
        val dir = dirWithDb { it.execSQL("CREATE TABLE t(a)") }
        assertThrows(android.database.SQLException::class.java) { q(dir, "SELECT * FROM nope", 10) }
    }

    @Test fun writeRejectedAndOriginalUntouched() {
        val dir = dirWithDb { it.execSQL("CREATE TABLE t(a)"); it.execSQL("INSERT INTO t VALUES (1)") }
        val before = File(dir, "app.db").readBytes(); val files = dir.list()!!.toSet()
        for (w in listOf("DELETE FROM t", "INSERT INTO t VALUES (2)", "DROP TABLE t", "CREATE TABLE z(q)"))
            assertThrows(w, android.database.SQLException::class.java) { q(dir, w, 10) }
        assertTrue("la BD del app no cambia", before.contentEquals(File(dir, "app.db").readBytes()))
        assertEquals("no crea -wal/-shm/-journal en el data dir", files, dir.list()!!.toSet())
    }

    @Test fun queriesACopyAndCleansUp() {
        val dir = dirWithDb { it.execSQL("CREATE TABLE t(a)") }
        val json = q(dir, "SELECT name FROM sqlite_master", 10)
        assertTrue("la copia RW no mete android_metadata: $json", !json.contains("android_metadata"))
        assertTrue("sin temporales tras la consulta: ${tmp.list()?.toList()}", tmp.list().isNullOrEmpty())
        assertThrows(android.database.SQLException::class.java) { q(dir, "SELECT * FROM nope", 10) }
        assertTrue("sin temporales tras un error", tmp.list().isNullOrEmpty())
    }

    @Test fun seesRowsStillInWal() {
        val dir = File(ctx.cacheDir, "dd-wal-${System.nanoTime()}").apply { mkdirs() }
        val app = SQLiteDatabase.openDatabase(File(dir, "app.db").path, null, SQLiteDatabase.OPEN_READWRITE or
            SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
        try {  // el app sigue abierto y sin checkpoint: la fila vive solo en app.db-wal
            app.rawQuery("PRAGMA wal_autocheckpoint=0", null).use { it.moveToFirst() }
            app.execSQL("CREATE TABLE t(a)"); app.execSQL("INSERT INTO t VALUES (7)")
            org.junit.Assume.assumeTrue("este SQLite no dejó -wal", File(dir, "app.db-wal").length() > 0)
            val json = q(dir, "SELECT a FROM t")
            assertTrue(json, json.contains("\"rows\":[[7]]"))
        } finally { app.close() }
    }

    @Test fun pathOutsideDataDirRejected() {
        val dir = dirWithDb { it.execSQL("CREATE TABLE t(a)") }
        assertThrows(IllegalArgumentException::class.java) { DataDirReader.sqliteQuery(dir, "com.test", "../evil.db", "SELECT 1", 10, tmp) }
    }
}
