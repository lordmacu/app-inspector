package com.lordmacu.fixture.dexmem

import android.content.Context
import dalvik.system.InMemoryDexClassLoader
import java.nio.ByteBuffer

/** Dex en memoria como un packer: assets/payload.dex en un ByteBuffer directo, se invoca un metodo y el loader queda vivo. */
object DexMemScenario {
    @Volatile
    @JvmStatic
    var loader: ClassLoader? = null  // referencia fuerte: la memoria del dex sigue viva para inspector_dex_dump

    fun run(ctx: Context, log: (String) -> Unit) {
        val bytes = ctx.assets.open("payload.dex").use { it.readBytes() }
        val buf = ByteBuffer.allocateDirect(bytes.size).put(bytes).also { it.flip() }
        val l = InMemoryDexClassLoader(buf, ctx.classLoader)
        loader = l
        log("dexmem listo ${l.loadClass("com.lordmacu.payload.Marker").getMethod("hello").invoke(null)} size=${bytes.size}")
    }
}
