package com.lordmacu.fixture.api

// Anotacion RUNTIME propia para `inspector_classes --annotated Firma`: Retrofit/Gson dejan sus valores en claro aunque todo este ofuscado.
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.FIELD, AnnotationTarget.VALUE_PARAMETER)
annotation class Firma(val value: String)

// Una @Firma("X-Sign") en clase, campo, metodo y parametro: el e2e espera las 4.
@Firma("X-Sign")
class Firmada {
    @JvmField @Firma("X-Sign") var campo: String = ""

    @Firma("X-Sign")
    fun firmar(@Firma("X-Sign") dato: String): String = dato + campo
}

// @Keep (androidx) es retencion CLASS: se espera que NO aparezca por reflexion (el e2e lo reporta).
@androidx.annotation.Keep
class ConKeep {
    fun hola(): String = "keep"
}

// Sonda de inicializacion: leer una anotacion RUNTIME con valor enum hace que ART inicialice el enum (corre su <clinit>).
// El e2e mira el logcat para ver si `classes --annotated Marca` dispara "Modo clinit" (no debe haber salido antes).
enum class Modo {
    A;

    init { android.util.Log.i("fixture", "Modo clinit") }
}

@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS)
annotation class Marca(val modo: Modo)

@Marca(Modo.A)
class Marcada
