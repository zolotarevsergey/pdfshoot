package uk.mwms1488.pdfshoot

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import java.io.File
import java.io.FileOutputStream
import kotlin.concurrent.thread

/** Друк PDF через системне вікно друку: принтер, копії, сторінки й папір обирає користувач там. */
object Printing {
    /** false — друку на цьому пристрої немає або файл не читається. */
    fun print(context: Context, file: File): Boolean {
        // Вікно друку відкривається лише з Activity.
        val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull() ?: return false
        val manager = activity.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return false
        val (pages, landscape) = runCatching {
            PdfDoc(file).use { it.pageCount to ((it.ratios.firstOrNull() ?: 0f) > 1f) }
        }.getOrNull() ?: return false
        if (pages == 0) return false

        // Орієнтацію пропонуємо за першою сторінкою; розмір паперу лишається той, що в принтера.
        val attributes = PrintAttributes.Builder()
            .setMediaSize(if (landscape) PrintAttributes.MediaSize.UNKNOWN_LANDSCAPE else PrintAttributes.MediaSize.UNKNOWN_PORTRAIT)
            .build()
        return runCatching { manager.print(file.nameWithoutExtension, Adapter(file, pages), attributes) }.isSuccess
    }

    /** Віддає готовий PDF як є: сторінки вже зверстані, система сама вибирає з них потрібні. */
    private class Adapter(private val file: File, private val pages: Int) : PrintDocumentAdapter() {
        override fun onLayout(
            oldAttributes: PrintAttributes?,
            newAttributes: PrintAttributes,
            cancellationSignal: CancellationSignal,
            callback: LayoutResultCallback,
            extras: Bundle?,
        ) {
            if (cancellationSignal.isCanceled) return callback.onLayoutCancelled()
            val info = PrintDocumentInfo.Builder(file.name)
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(pages)
                .build()
            // Вміст від паперу не залежить: перечитувати файл удруге не треба.
            callback.onLayoutFinished(info, oldAttributes == null)
        }

        override fun onWrite(
            pageRanges: Array<out PageRange>,
            destination: ParcelFileDescriptor,
            cancellationSignal: CancellationSignal,
            callback: WriteResultCallback,
        ) {
            // Скан на десятки мегабайтів копіюється помітний час — не в головному потоці.
            thread(name = "print-copy") {
                try {
                    file.inputStream().use { input ->
                        FileOutputStream(destination.fileDescriptor).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                if (cancellationSignal.isCanceled) return@thread callback.onWriteCancelled()
                                val n = input.read(buffer)
                                if (n < 0) break
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                    callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (e: Exception) {
                    callback.onWriteFailed(e.message)
                }
            }
        }
    }
}
