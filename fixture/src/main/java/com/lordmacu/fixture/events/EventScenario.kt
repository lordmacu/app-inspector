package com.lordmacu.fixture.events

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import dalvik.system.DexClassLoader
import dalvik.system.InMemoryDexClassLoader
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Eventos ligeros con valores conocidos. */
class EventScenario(private val activity: Activity) {
    fun run() {
        val ctx: Context = activity.applicationContext
        val prefs = ctx.getSharedPreferences("fx", Context.MODE_PRIVATE)
        prefs.edit().putString("clave", "valor").commit()
        prefs.getString("clave", null)

        val dbFile = ctx.getDatabasePath("fx.db")
        dbFile.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            db.execSQL("DROP TABLE IF EXISTS t")
            db.execSQL("CREATE TABLE t(x)")
            db.execSQL("INSERT INTO t VALUES(?)", arrayOf<Any>(7))
            try {
                db.execSQL("INSERT INTO no_existe VALUES(1)")  // lanza SQLiteException: sql.exec con "threw"
            } catch (_: Exception) {
            }
        } finally {
            db.close()
        }

        Log.i("fixture-ev", "log-hola")

        val key = SecretKeySpec(ByteArray(16) { it.toByte() }, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12)))
        cipher.doFinal("secreto".toByteArray())

        activity.startActivity(
            Intent("com.lordmacu.fixture.PING").setPackage(ctx.packageName).putExtra("k", "v").putExtra("n", 3)
        )
        ctx.sendBroadcast(Intent("com.lordmacu.fixture.PONG").setPackage(ctx.packageName).putExtra("b", true))
        try {
            System.load("/no/existe.so")
        } catch (_: UnsatisfiedLinkError) {
        }

        try {
            boom("ev-boom")
        } catch (e: IllegalArgumentException) {
            Log.i("fixture-ev", "atrapada ${e.message}")
        }

        DexClassLoader(ctx.applicationInfo.sourceDir, ctx.codeCacheDir.absolutePath, null, ctx.classLoader)
        try {
            InMemoryDexClassLoader(ByteBuffer.wrap(ByteArray(8)), ctx.classLoader)  // 8 bytes: no es un dex valido
        } catch (_: Throwable) {
        }
    }

    companion object {
        @JvmStatic
        @Synchronized
        fun boom(s: String): Nothing {
            System.setProperty("fixture.boom", s)
            throw IllegalArgumentException(s)
        }
    }
}
