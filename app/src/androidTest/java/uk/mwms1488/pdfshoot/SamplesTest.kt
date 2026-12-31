package uk.mwms1488.pdfshoot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Свої фото й скани — переглянути очима, що з ними робить обробка (самі файли в git не кладемо):
 *
 *   adb push фото.jpg /sdcard/Android/data/uk.mwms1488.pdfshoot.debug/files/samples/
 *
 * Для `photo-*.jpg` шукаються краї (рамка — у `*-found.jpg`), решта береться цілою, як у «Виправити
 * сторінку». Результати — поряд, у теці `out`.
 */
@RunWith(AndroidJUnit4::class)
class SamplesTest {
    @Test fun all() {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), "samples").apply { mkdirs() }
        val files = dir.listFiles { f -> f.extension == "jpg" }.orEmpty().sorted()
        assumeTrue("немає зразків", files.isNotEmpty())
        val out = File(dir, "out").apply { deleteRecursively(); mkdirs() }
        for (file in files) {
            val name = file.nameWithoutExtension
            var t = System.nanoTime()
            val quad = if (name.startsWith("photo")) DocImage.detect(file, 0) else Quad.Full
            val detect = (System.nanoTime() - t) / 1_000_000
            t = System.nanoTime()
            File(out, "$name.jpg").writeBytes(DocImage.process(file, 0, quad ?: Quad.Full, 0, Filter.Auto))
            android.util.Log.i("SamplesTest", "$name detect=$detect ms process=${(System.nanoTime() - t) / 1_000_000} ms ${quad?.corners?.joinToString { "%.3f,%.3f".format(it.x, it.y) }}")
            if (name.startsWith("photo")) {
                val shot = DocImage.preview(file, 0, 1000).copy(Bitmap.Config.ARGB_8888, true)
                val c = quad?.corners.orEmpty()
                val line = Paint().apply { color = Color.RED; strokeWidth = 4f }
                for (i in c.indices) {
                    val a = c[i]; val b = c[(i + 1) % 4]
                    Canvas(shot).drawLine(a.x * shot.width, a.y * shot.height, b.x * shot.width, b.y * shot.height, line)
                }
                File(out, "$name-found.jpg").outputStream().use { shot.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            }
        }
    }
}
