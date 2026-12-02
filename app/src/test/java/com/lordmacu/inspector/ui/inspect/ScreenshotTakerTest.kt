package com.lordmacu.inspector.ui.inspect

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ScreenshotTakerTest {
    private val log = ArrayList<String>()
    private fun bmp(w: Int = 4, h: Int = 4) = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.rgb(200, 100, 50)) }
    private val hider = object : OverlayHider {
        override suspend fun hide() { log += "hide" }
        override suspend fun restore() { log += "restore" }
    }
    private fun taker(cap: ScreenCapturer) = ScreenshotTaker(cap, hider) { log += "sleep$it" }

    @Test fun hidesCapturesRestoresInOrder() = runBlocking {
        val r = taker(object : ScreenCapturer { override suspend fun capture(): Result<Bitmap> { log += "capture"; return Result.success(bmp()) } }).take()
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
        val r = taker(object : ScreenCapturer { override suspend fun capture() = if (n++ == 0) Result.failure(ScreenshotIntervalException()) else Result.success(bmp()) }).take()
        assertTrue(r.isSuccess)
    }

    @Test fun concurrentTakesDoNotInterleave() = runBlocking {
        val t = ScreenshotTaker(
            object : ScreenCapturer { override suspend fun capture(): Result<Bitmap> { log += "capture"; delay(5); return Result.success(bmp()) } },
            hider,
        ) { delay(it) }
        listOf(async { t.take() }, async { t.take() }).awaitAll()
        assertEquals(List(2) { listOf("hide", "capture", "restore") }.flatten(), log)
    }

    @Test fun blackBitmapMeansSecureWindow() = runBlocking {
        val black = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.BLACK) }
        val r = taker(object : ScreenCapturer { override suspend fun capture() = Result.success(black) }).take()
        assertEquals("La pantalla está en negro o la app bloquea capturas", r.exceptionOrNull()?.message)
        assertEquals("restore", log.last())
    }

    @Test fun encodePngCapsLongSideAtMaxSide() {
        val big = ScreenshotTaker.encodePng(bmp(3000, 1000))
        val out = BitmapFactory.decodeByteArray(big, 0, big.size)
        assertEquals(ScreenshotTaker.MAX_SIDE, out.width)
        assertEquals(1000 * ScreenshotTaker.MAX_SIDE / 3000, out.height)
        val small = ScreenshotTaker.encodePng(bmp(100, 50))
        assertEquals(100, BitmapFactory.decodeByteArray(small, 0, small.size).width)
    }

    @Test fun errorMessagesAreSpanishAndSpecific() {
        assertTrue(ScreenshotTaker.errorMessage(6).contains("pantalla segura"))
        assertTrue(ScreenshotTaker.errorMessage(2).startsWith("El servicio de accesibilidad"))
        assertTrue(ScreenshotTaker.errorMessage(99).contains("99"))
    }
}
