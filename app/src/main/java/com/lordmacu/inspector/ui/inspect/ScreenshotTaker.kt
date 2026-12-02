package com.lordmacu.inspector.ui.inspect

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.view.Display
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

interface ScreenCapturer { suspend fun capture(): Result<Bitmap> }

/** Oculta las ventanas del Inspector (burbuja, panel, resaltes) mientras se captura. */
interface OverlayHider {
    suspend fun hide()
    suspend fun restore()
}

/** El sistema rechazó la captura por pedirla muy seguido (ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT). */
class ScreenshotIntervalException : RuntimeException("intervalo corto entre capturas")

/** La captura salió toda negra: pantalla segura (FLAG_SECURE) o app en negro; el árbol sí se puede guardar. */
class BlackScreenException : IllegalStateException("La pantalla está en negro o la app bloquea capturas")

/** Ocultar → esperar 1 cuadro → capturar → restaurar (siempre, también si falla). Intervalo corto: un reintento a 1 s. */
class ScreenshotTaker(
    private val capturer: ScreenCapturer,
    private val overlays: OverlayHider,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    // Una captura a la vez: el restore de una no debe dejar las ventanas visibles en medio de otra.
    private val lock = Mutex()

    suspend fun take(): Result<Bitmap> = lock.withLock { takeLocked() }

    private suspend fun takeLocked(): Result<Bitmap> {
        overlays.hide()
        try {
            sleep(FRAME_MS)
            var r = capturer.capture()
            if (r.exceptionOrNull() is ScreenshotIntervalException) {
                sleep(RETRY_MS)
                r = capturer.capture()
                if (r.exceptionOrNull() is ScreenshotIntervalException) return Result.failure(IllegalStateException("Espera un segundo entre capturas"))
            }
            val bmp = r.getOrNull()
            // FLAG_SECURE: el sistema entrega la capa en negro en vez de fallar.
            if (bmp != null && isBlack(bmp)) {
                bmp.recycle()
                return Result.failure(BlackScreenException())
            }
            return r
        } finally {
            withContext(NonCancellable) { overlays.restore() }
        }
    }

    companion object {
        const val FRAME_MS = 32L
        const val RETRY_MS = 1000L
        /** Lado mayor del PNG guardado: acota el tamaño; los nodos se dibujan escalados sobre él. */
        const val MAX_SIDE = 1280

        /** true si una malla de píxeles de [b] es toda negra (o transparente): captura bloqueada. */
        fun isBlack(b: Bitmap): Boolean {
            for (i in 0 until 16) for (j in 0 until 16) {
                val px = b.getPixel((b.width - 1) * i / 15, (b.height - 1) * j / 15)
                if (px and 0x00FFFFFF != 0) return false
            }
            return true
        }

        /** Texto en español del código de error de `takeScreenshot`. */
        fun errorMessage(code: Int): String = when (code) {
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "El sistema falló al capturar la pantalla."
            AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
                "El servicio de accesibilidad no tiene permiso para capturar la pantalla: desactívalo y vuelve a activarlo."
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "La pantalla indicada no es válida."
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "La ventana ya no existe."
            6 /* ERROR_TAKE_SCREENSHOT_SECURE_WINDOW (API 34) */ -> "La app bloquea capturas (pantalla segura)"
            else -> "No se pudo capturar la pantalla (código $code)."
        }

        /** PNG del bitmap con el lado mayor reducido a [MAX_SIDE]. Consume (recicla) [src]. */
        fun encodePng(src: Bitmap): ByteArray {
            val k = MAX_SIDE.toFloat() / maxOf(src.width, src.height)
            val out = if (k < 1f) {
                Bitmap.createScaledBitmap(src, (src.width * k).toInt().coerceAtLeast(1), (src.height * k).toInt().coerceAtLeast(1), true)
            } else src
            try {
                return ByteArrayOutputStream().also { out.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            } finally {
                if (out !== src) out.recycle()
                src.recycle()
            }
        }
    }
}

/** Captura real con la API de accesibilidad (necesita `canTakeScreenshot`). */
class AccessibilityCapturer(private val service: AccessibilityService) : ScreenCapturer {
    override suspend fun capture(): Result<Bitmap> = suspendCancellableCoroutine { cont ->
        service.takeScreenshot(Display.DEFAULT_DISPLAY, service.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                val res = runCatching {
                    r.hardwareBuffer.use { buf ->
                        val hw = Bitmap.wrapHardwareBuffer(buf, r.colorSpace)!!
                        hw.copy(Bitmap.Config.ARGB_8888, false).also { hw.recycle() }
                    }
                }
                cont.resume(res)
            }
            override fun onFailure(code: Int) {
                cont.resume(Result.failure(
                    if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) ScreenshotIntervalException()
                    else IllegalStateException(ScreenshotTaker.errorMessage(code)),
                ))
            }
        })
    }
}
