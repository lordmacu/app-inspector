package com.lordmacu.inspector.intervene

import java.io.File

/** Localiza agent/test/data subiendo desde el directorio de trabajo hasta la raíz del repo (no depende de ejecutar en app/). */
internal object SharedData {
    fun file(name: String): File {
        var d: File? = File("").absoluteFile
        while (d != null) {
            val f = File(d, "agent/test/data/$name")
            if (f.isFile) return f
            d = d.parentFile
        }
        error("no se encontró agent/test/data/$name subiendo desde ${File("").absoluteFile}")
    }
}
