package uk.mwms1488.pdfshoot

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Зміни в чужих PDF (з іншої програми) і архіви — на справжньому Android. */
@RunWith(AndroidJUnit4::class)
class PdfEditTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "edit-test").apply { deleteRecursively(); mkdirs() }

    private fun asset(name: String) = File(dir, "$name.pdf").apply {
        InstrumentationRegistry.getInstrumentation().context.assets.open("text-layer.pdf").use { input -> outputStream().use { input.copyTo(it) } }
    }

    private fun red(name: String) = File(dir, "$name.jpg").apply {
        val b = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        writeBytes(ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray())
    }

    /** Нова сторінка перед старою; стара повернута й лишилась собою — з текстом, а не картинкою. */
    @Test fun foreignPdf() {
        val file = asset("foreign")
        val count = PdfDoc(file).use { it.pageCount }
        val pages = listOf(EditPage(100, null, red("new"))) + (0 until count).map { EditPage(it.toLong(), it, turn = if (it == 0) 90 else 0) }
        val before = PdfDoc(file).use { it.ratios[0] }
        val target = File(dir, "out.pdf")
        PdfEdit.write(context, file, pages, target)
        PdfDoc(target).use { pdf ->
            assertEquals(count + 1, pdf.pageCount)
            assertEquals(1.5f, pdf.ratios[0], 0.02f)
            val c = pdf.render(0, 300)!!.getPixel(150, 100)
            assertTrue("нова сторінка не червона", Color.red(c) > 200 && Color.green(c) < 60)
            assertEquals(1 / before, pdf.ratios[1], 0.02f) // повернута
        }
        assertTrue("сторінка перетворилась на картинку", String(target.readBytes(), Charsets.ISO_8859_1).contains("/Font"))
        // Переписати сам себе, лишивши останню сторінку.
        PdfEdit.write(context, target, listOf(EditPage(1, count)), target)
        assertEquals(1, PdfDoc(target).use { it.pageCount })
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".new") })
    }

    @Test fun archives() {
        val files = listOf(asset("Акт приймання №1"), asset("Накладна їжак"))
        for (format in ArchiveFormat.entries) {
            val archive = File(dir, "x." + format.extension)
            Archive.write(files, archive, format)
            val content = when (format) {
                ArchiveFormat.Zip -> ZipFile(archive).use { z -> z.entries().toList().associate { it.name to z.getInputStream(it).readBytes() } }
                ArchiveFormat.TarGz -> TarArchiveInputStream(GZIPInputStream(archive.inputStream()), "UTF-8").use { t ->
                    generateSequence { t.nextEntry }.associate { it.name to t.readBytes() }
                }
                ArchiveFormat.SevenZ -> SevenZFile.builder().setFile(archive).get().use { z ->
                    generateSequence { z.nextEntry }.associate { it.name to z.getInputStream(it).readBytes() }
                }
            }
            assertEquals(files.map { it.name }, content.keys.toList())
            for (f in files) assertTrue("$format: ${f.name} пошкоджено", f.readBytes().contentEquals(content[f.name]))
        }
    }
}
