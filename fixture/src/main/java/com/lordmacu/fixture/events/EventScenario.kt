package com.lordmacu.fixture.events

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import dalvik.system.DexClassLoader
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Eventos ligeros con valores conocidos. */
class EventScenario(private val activity: Activity) {
    fun run() {
        val ctx: Context = activity.applicationContext
        ctx.getSharedPreferences("fx", Context.MODE_PRIVATE).edit().putString("clave", "valor").commit()

        val dbFile = ctx.getDatabasePath("fx.db")
        dbFile.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            db.execSQL("DROP TABLE IF EXISTS t")
            db.execSQL("CREATE TABLE t(x)")
            db.execSQL("INSERT INTO t VALUES(?)", arrayOf<Any>(7))
        } finally {
            db.close()
        }

        Log.i("fixture-ev", "log-hola")

        val key = SecretKeySpec(ByteArray(16) { it.toByte() }, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12)))
        cipher.doFinal("secreto".toByteArray())

        activity.startActivity(Intent("com.lordmacu.fixture.PING").setPackage(ctx.packageName))

        try {
            boom("ev-boom")
        } catch (e: IllegalArgumentException) {
            Log.i("fixture-ev", "atrapada ${e.message}")
        }

        DexClassLoader(ctx.applicationInfo.sourceDir, ctx.codeCacheDir.absolutePath, null, ctx.classLoader)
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
