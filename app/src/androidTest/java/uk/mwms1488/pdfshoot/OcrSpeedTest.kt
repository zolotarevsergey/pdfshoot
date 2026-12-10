package uk.mwms1488.pdfshoot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Розпізнавання: текстовий шар, кеш і швидкість. Замір «як було» (один Tesseract, кольоровий кадр,
 * сторінки по черзі) проти нового пулу — у logcat з тегом OCRSPEED.
 */
@RunWith(AndroidJUnit4::class)
class OcrSpeedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val words = ("договір оренди нежитлового приміщення місто Київ сторони домовилися про таке орендодавець " +
        "передає орендареві у тимчасове платне користування об'єкт загальною площею квадратних метрів " +
        "розташований за адресою вулиця Хрещатик будинок квартира орендна плата становить гривень щомісяця " +
        "сплачується не пізніше п'ятого числа поточного місяця ґанок їжак єдиний ідентифікатор ЄДРПОУ рахунок " +
        "Limited Company invoice total amount відповідальність сторін форс-мажор підписи").split(" ")

    /** Скан з [pages] сторінок густого тексту, як записує застосунок (JPEG у PDF). */
    private fun scan(name: String, pages: Int): File {
        val random = Random(7)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 38f; typeface = Typeface.SERIF; color = Color.rgb(25, 25, 25) }
        val jpegs = (1..pages).map { n ->
            val bitmap = Bitmap.createBitmap(2000, 2828, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.rgb(245, 245, 245))
            canvas.drawText("Сторінка номер $n", 170f, 200f, paint)
            var y = 300f
            while (y < 2650f) {
                val line = StringBuilder()
                while (true) {
                    val w = words[random.nextInt(words.size)]
                    if (paint.measureText("$line $w") > 1660f) break
                    if (line.isNotEmpty()) line.append(' ')
                    line.append(w)
                }
                canvas.drawText(line.toString(), 170f, y, paint)
                y += 56f
            }
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it); bitmap.recycle() }.toByteArray()
        }
        return File(context.cacheDir, name).also { PdfWriter.write(jpegs, it) }
    }

    private fun models() = runBlocking { if (!Ocr.modelsReady(context)) Ocr.ensureModels(context) {} }

    /** Як було до 1.9: один Tesseract, кольорова сторінка, по одній. */
    private fun oldWay(file: File): Long {
        val start = System.nanoTime()
        PdfDoc(file).use { pdf ->
            val tess = TessBaseAPI()
            assertTrue(tess.init(Ocr.dataPath(context), Ocr.LANGS))
            tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
            for (i in 0 until pdf.pageCount) {
                val bitmap = pdf.render(i, Ocr.RENDER_WIDTH)!!
                tess.setImage(bitmap)
                tess.getUTF8Text()
                tess.resultIterator?.delete()
                tess.clear()
                bitmap.recycle()
            }
            tess.recycle()
        }
        return (System.nanoTime() - start) / 1_000_000
    }

    /** Новий шлях: [OcrIndex] з кешем, пулом і сірим кадром; мс до повного тексту. */
    private fun newWay(file: File, fresh: Boolean): Pair<Long, OcrState> = runBlocking {
        OcrIndex.forget(file)?.join() // і попереднє завдання дописало кеш
        if (fresh) File(context.filesDir, "ocr/text/${Ocr.hash(file)}.json").delete()
        val start = System.nanoTime()
        OcrIndex.open(context, file)
        val state = withTimeout(600_000) {
            OcrIndex.state(file).first { s -> s.pages.isNotEmpty() && s.pages.all { it != null } || s.failed }
        }
        OcrIndex.close(file)
        (System.nanoTime() - start) / 1_000_000 to state
    }

    @Test
    fun speedAndCache() {
        models()
        val pages = 8
        val file = scan("speed.pdf", pages)
        val cores = Runtime.getRuntime().availableProcessors()

        val old = oldWay(file)
        OcrEngine.limit = 1
        val (single, _) = newWay(file, fresh = true)
        OcrEngine.limit = 0
        val (all, state) = newWay(file, fresh = true)
        val (cached, again) = newWay(file, fresh = false) // текст уже є — має бути миттєво

        Log.i("OCRSPEED", "ядер $cores, потоків ${OcrEngine.workers(context)}, сторінок $pages")
        Log.i("OCRSPEED", "було (1 потік, кольорова): $old мс = ${old / pages} мс/стор.")
        Log.i("OCRSPEED", "сірий кадр, 1 потік: $single мс — у ${"%.2f".format(old.toFloat() / single)} раза швидше")
        Log.i("OCRSPEED", "сірий кадр, усі ядра: $all мс — у ${"%.2f".format(old.toFloat() / all)} раза швидше")
        Log.i("OCRSPEED", "з кешу: $cached мс")

        assertTrue(!state.failed)
        assertEquals((1..pages).toList(), (1..pages).map { n -> Ocr.search(state.pages, "сторінка номер $n").single().page + 1 })
        assertTrue(Ocr.search(state.pages, "Хрещатик").size > pages)
        assertEquals(pages, again.pages.count { it != null })
        assertTrue("з кешу $cached мс", cached < 1000)
    }

    @Test
    fun textLayerWithoutOcr() {
        assumeTrue(Build.VERSION.SDK_INT >= 35)
        val file = File(context.cacheDir, "text-layer.pdf")
        InstrumentationRegistry.getInstrumentation().context.assets.open("text-layer.pdf").use { i -> file.outputStream().use { i.copyTo(it) } }
        val words = PdfDoc(file).use { listOf(it.textLayer(0)!!, it.textLayer(1)!!) }
        val hit = Ocr.search(words, "сплачує щомісяця").single()
        assertEquals(0, hit.page)
        // Другий рядок сторінки: «Орендар сплачує щомісяця» на 740 pt від низу з 841.
        val box = hit.boxes.first()
        assertTrue("$box", box.top > 0.08f && box.bottom < 0.15f && box.left > 0.1f)
        assertEquals(1, Ocr.search(words, "п’ятого").single().page) // інший апостроф — теж знаходить
        assertEquals(1, Ocr.search(words, "kyiv").size)
    }
}
