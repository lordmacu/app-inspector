package com.lordmacu.inspector.ui.inspect

import android.graphics.Bitmap
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ScreenshotTakerTest {
    private val log = ArrayList<String>()
    private val bmp = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    private val hider = object : OverlayHider {
        override suspend fun hide() { log += "hide" }
        override suspend fun restore() { log += "restore" }
    }
    private fun taker(cap: ScreenCapturer) = ScreenshotTaker(cap, hider) { log += "sleep$it" }

    @Test fun hidesCapturesRestoresInOrder() = runBlocking {
        val r = taker(object : ScreenCapturer { override suspend fun capture(): Result<Bitmap> { log += "capture"; return Result.success(bmp) } }).take()
        assertTrue(r.isSuccess)
        assertEquals(listOf("hide", "sleep32", "capture", "restore"), log)
    }

    @Test fun restoresEvenWhenCaptureThrows() = runBlocking {
        val t = taker(object : ScreenCapturer { override suspend fun capture(): Result<Bitmap> { log += "capture"; error("boom") } })
        runCatching { t.take() }
        assertEquals(listOf("hide", "sleep32", "capture", "restore"), log)
    }

    @Test fun intervalErrorRetriesOnceThenSpanishMessage() = runBlocking {
        var n = 0
        val r = taker(object : ScreenCapturer { override suspend fun capture(): Result<Bitmap> { n++; return Result.failure(ScreenshotIntervalException()) } }).take()
        assertEquals(2, n)
        assertEquals("Espera un segundo entre capturas", r.exceptionOrNull()?.message)
        assertEquals(listOf("hide", "sleep32", "sleep1000", "restore"), log)
    }

    @Test fun intervalErrorThenSuccess() = runBlocking {
        var n = 0
        val r = taker(object : ScreenCapturer { override suspend fun capture() = if (n++ == 0) Result.failure(ScreenshotIntervalException()) else Result.success(bmp) }).take()
        assertTrue(r.isSuccess)
    }
}
