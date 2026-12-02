package com.lordmacu.inspector.ui.inspect

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.view.Display
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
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

/** Ocultar → esperar 1 cuadro → capturar → restaurar (siempre, también si falla). Intervalo corto: un reintento a 1 s. */
class ScreenshotTaker(
    private val capturer: ScreenCapturer,
    private val overlays: OverlayHider,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun take(): Result<Bitmap> {
        overlays.hide()
        try {
            sleep(FRAME_MS)
            var r = capturer.capture()
            if (r.exceptionOrNull() is ScreenshotIntervalException) {
                sleep(RETRY_MS)
                r = capturer.capture()
                if (r.exceptionOrNull() is ScreenshotIntervalException) return Result.failure(IllegalStateException("Espera un segundo entre capturas"))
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

        /** PNG del bitmap, con el lado mayor reducido a [MAX_SIDE]. */
        fun encodePng(src: Bitmap): ByteArray {
            val soft = if (src.config == Bitmap.Config.HARDWARE) src.copy(Bitmap.Config.ARGB_8888, false) else src
            val k = MAX_SIDE.toFloat() / maxOf(soft.width, soft.height)
            val out = if (k < 1f) Bitmap.createScaledBitmap(soft, (soft.width * k).toInt().coerceAtLeast(1), (soft.height * k).toInt().coerceAtLeast(1), true) else soft
            return ByteArrayOutputStream().also { out.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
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
                        Bitmap.wrapHardwareBuffer(buf, r.colorSpace)!!.let { it.copy(Bitmap.Config.ARGB_8888, false).also { _ -> it.recycle() } }
                    }
                }
                cont.resume(res)
            }
            override fun onFailure(code: Int) {
                cont.resume(Result.failure(
                    if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) ScreenshotIntervalException()
                    else IllegalStateException("el sistema no pudo capturar la pantalla (código $code)"),
                ))
            }
        })
    }
}
