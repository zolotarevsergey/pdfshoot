package uk.mwms1488.pdfshoot

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceGray
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Сторінка відредагованого документа: або [origin] — сторінка початкового файлу, або [image] — новий
 * знімок (JPEG). [turn] — поворот, доданий до того, що вже є.
 */
data class EditPage(val id: Long, val origin: Int?, val image: File? = null, val turn: Int = 0, val busy: Boolean = false)

/** Перезбирання PDF: інший порядок, менше, більше чи інші сторінки. */
object PdfEdit {
    /**
     * Пише сторінки [pages] документа [source] у [target] (може бути тим самим файлом). Незмінені
     * сторінки переносяться без перетискання: у наших файлах — JPEG як є, у чужих — разом із текстом і
     * векторною графікою. Пишеться в копію, яка потім стає на місце файлу.
     */
    fun write(context: Context, source: File, pages: List<EditPage>, target: File) {
        require(pages.isNotEmpty()) { "Немає сторінок" }
        val tmp = File(target.parentFile, target.name + ".new")
        try {
            val angles = PdfWriter.rotations(source)
            if (angles != null) {
                PdfWriter.writePages(
                    pages.map { p ->
                        if (p.origin == null) PdfWriter.Source(p.turn) { p.image!!.readBytes() }
                        else PdfWriter.Source(angles[p.origin] + p.turn) { checkNotNull(PdfWriter.image(source, p.origin)) { "Сторінка не читається" } }
                    },
                    tmp,
                )
            } else {
                foreign(context, source, pages, tmp)
            }
            check(tmp.renameTo(target)) { "Не вдалося зберегти файл" }
        } finally {
            tmp.delete()
        }
    }

    private fun foreign(context: Context, source: File, pages: List<EditPage>, target: File) {
        PDFBoxResourceLoader.init(context.applicationContext)
        PDDocument.load(source, MemoryUsageSetting.setupTempFileOnly().setTempDir(context.cacheDir)).use { doc ->
            val all = doc.pages.toList()
            for (page in all) {
                // Успадковане від дерева сторінок записуємо в саму сторінку: дерево буде нове.
                page.resources?.let { page.resources = it }
                page.mediaBox = page.mediaBox
                page.cropBox = page.cropBox
                page.rotation = page.rotation
            }
            for (page in all) doc.pages.remove(page)
            for (p in pages) {
                val page = if (p.origin != null) all[p.origin] else picture(doc, p.image!!.readBytes())
                page.rotation = (((page.rotation + p.turn) % 360) + 360) % 360
                doc.addPage(page)
            }
            doc.save(target)
        }
    }

    /** Сторінка на весь знімок, завширшки з A4 (лежачий — завдовжки з A4). JPEG — без перетискання. */
    private fun picture(doc: PDDocument, jpeg: ByteArray): PDPage {
        val info = PdfWriter.jpegInfo(jpeg)
        val color = if (info.colorSpace == "DeviceGray") PDDeviceGray.INSTANCE else PDDeviceRGB.INSTANCE
        val width = if (info.width > info.height) 842f else 595f
        val height = width * info.height / info.width
        val page = PDPage(PDRectangle(width, height))
        val image = PDImageXObject(doc, ByteArrayInputStream(jpeg), COSName.DCT_DECODE, info.width, info.height, 8, color)
        PDPageContentStream(doc, page).use { it.drawImage(image, 0f, 0f, width, height) }
        return page
    }
}
