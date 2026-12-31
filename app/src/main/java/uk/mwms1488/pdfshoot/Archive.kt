package uk.mwms1488.pdfshoot

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.tukaani.xz.LZMA2Options

enum class ArchiveFormat(val label: String, val note: String, val extension: String, val mime: String) {
    Zip("ZIP", "відкриється будь-де без програм", "zip", "application/zip"),
    SevenZ("7Z", "трохи менший; потрібен 7-Zip чи WinRAR", "7z", "application/x-7z-compressed"),
    TarGz("TAR.GZ", "для Linux і macOS", "tar.gz", "application/gzip");

    companion object {
        /** 7Z і TAR.GZ пише бібліотека, якій потрібен java.nio.file — тобто Android 8. */
        val available get() = if (Build.VERSION.SDK_INT >= 26) entries.toList() else listOf(Zip)
    }
}

/** Кілька документів — одним архівом. Архів лежить у кеші, звідки його поширюють чи зберігають. */
object Archive {
    fun defaultTitle(files: List<File>): String =
        if (files.size == 1) files[0].nameWithoutExtension
        else "Документи " + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())

    fun create(context: Context, files: List<File>, title: String, format: ArchiveFormat): File {
        val dir = File(context.cacheDir, "share/archive").apply { deleteRecursively(); mkdirs() }
        val target = File(dir, Docs.cleanTitle(title).ifEmpty { "Документи" } + "." + format.extension)
        write(files, target, format)
        return target
    }

    fun write(files: List<File>, target: File, format: ArchiveFormat) = when (format) {
        ArchiveFormat.Zip -> ZipOutputStream(target.outputStream().buffered()).use { zip ->
            // Скани — це JPEG, стиснуті вже до краю: сильніше стискання лише марнувало б час.
            zip.setLevel(Deflater.BEST_SPEED)
            for (f in files) {
                zip.putNextEntry(ZipEntry(f.name).apply { time = f.lastModified() })
                copy(f, zip)
                zip.closeEntry()
            }
        }
        ArchiveFormat.TarGz -> TarArchiveOutputStream(GZIPOutputStream(target.outputStream().buffered()), "UTF-8").use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tar.setAddPaxHeadersForNonAsciiNames(true) // кирилиця в назвах
            for (f in files) {
                tar.putArchiveEntry(TarArchiveEntry(f.name).apply { size = f.length(); setModTime(f.lastModified()) })
                copy(f, tar)
                tar.closeArchiveEntry()
            }
        }
        ArchiveFormat.SevenZ -> if (Build.VERSION.SDK_INT >= 26) sevenZ(files, target) else error("7Z — лише з Android 8")
    }

    @RequiresApi(26)
    private fun sevenZ(files: List<File>, target: File) = SevenZOutputFile(target).use { out ->
        // Словник 1 МБ: типовий (8 МБ) бере під сотню мегабайт пам'яті, а скани від нього не меншають.
        out.setContentMethods(listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, LZMA2Options(1))))
        val buffer = ByteArray(1 shl 16)
        for (f in files) {
            out.putArchiveEntry(out.createArchiveEntry(f, f.name))
            f.inputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
            }
            out.closeArchiveEntry()
        }
    }

    private fun copy(file: File, out: OutputStream) {
        file.inputStream().use { it.copyTo(out, 1 shl 16) }
    }
}
