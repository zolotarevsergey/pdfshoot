package uk.mwms1488.pdfshoot

import android.content.Context
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import org.json.JSONArray
import org.json.JSONObject

/** Прямокутник у частках сторінки (0..1), як її видно на екрані. */
data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
}

/** Слово, знайдене на сторінці: текст і рамка. */
class OcrWord(val text: String, val box: Box)

/** Збіг пошуку: сторінка й рамки підсвічування. */
class Hit(val page: Int, val boxes: List<Box>)

/**
 * Текст сторінок для пошуку. Скани — це картинки без текстового шару, тому текст розпізнається
 * Tesseract-ом (українська + англійська) прямо на телефоні. Словники (~8 МБ) не входять в APK —
 * кожне оновлення було б на стільки ж більшим, — а качаються один раз із сервера оновлень.
 *
 * Розпізнане зберігається поряд ([cacheFile]) по сторінці, тож другий пошук у тому самому файлі
 * миттєвий, а перерваний — продовжується з місця, де зупинився. Ключ — шлях, розмір і час зміни:
 * повернутий чи перезаписаний файл розпізнається заново.
 */
object Ocr {
    private const val LANGS = "ukr+eng"
    private val MODELS = listOf("ukr", "eng")
    private const val RENDER_WIDTH = 2000 // ~240 dpi для A4: досить для звичайного шрифту, без зайвої пам'яті

    private fun root(context: Context) = File(context.filesDir, "ocr")
    private fun tessdata(context: Context) = File(root(context), "tessdata")

    fun modelsReady(context: Context) = MODELS.all { File(tessdata(context), "$it.traineddata").isFile }

    /** Качає словники, яких ще немає. [progress] — частка 0..1 від усього обсягу. */
    suspend fun ensureModels(context: Context, progress: (Float) -> Unit) {
        val dir = tessdata(context).apply { mkdirs() }
        val missing = MODELS.filter { !File(dir, "$it.traineddata").isFile }
        missing.forEachIndexed { i, lang ->
            val target = File(dir, "$lang.traineddata")
            val part = File(dir, "$lang.part")
            val connection = URL(Updater.SITE + "tessdata/$lang.traineddata").openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            try {
                if (connection.responseCode != 200) throw IOException("HTTP ${connection.responseCode}")
                val length = connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                connection.inputStream.use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            done += n
                            if (length > 0) progress((i + done.toFloat() / length) / missing.size)
                        }
                    }
                }
                if (length >= 0 && part.length() != length) throw IOException("${part.length()} з $length байтів")
                if (!part.renameTo(target)) throw IOException("rename $part")
            } finally {
                part.delete()
                connection.disconnect()
            }
        }
    }

    /** Розпізнане раніше: список на кожну сторінку, null — сторінку ще не розпізнано. */
    fun cached(context: Context, file: File, pageCount: Int): MutableList<List<OcrWord>?> {
        val pages = MutableList<List<OcrWord>?>(pageCount) { null }
        val json = runCatching { JSONObject(cacheFile(context, file).readText()) }.getOrNull() ?: return pages
        if (json.optString("key") != key(file)) return pages
        val array = json.optJSONArray("pages") ?: return pages
        for (i in 0 until minOf(pageCount, array.length())) {
            val words = array.optJSONArray(i) ?: continue
            pages[i] = List(words.length()) { j ->
                val w = words.getJSONArray(j)
                OcrWord(w.getString(0), Box(w.getDouble(1).toFloat(), w.getDouble(2).toFloat(), w.getDouble(3).toFloat(), w.getDouble(4).toFloat()))
            }
        }
        return pages
    }

    private fun save(context: Context, file: File, pages: List<List<OcrWord>?>) {
        val array = JSONArray()
        for (page in pages) {
            if (page == null) { array.put(JSONObject.NULL); continue }
            array.put(JSONArray().apply {
                for (w in page) put(JSONArray().put(w.text).put(r(w.box.left)).put(r(w.box.top)).put(r(w.box.right)).put(r(w.box.bottom)))
            })
        }
        val target = cacheFile(context, file)
        val tmp = File(target.path + ".tmp")
        tmp.writeText(JSONObject().put("key", key(file)).put("pages", array).toString())
        tmp.renameTo(target)
    }

    private fun r(v: Float) = Math.round(v * 10000) / 10000.0

    private fun key(file: File) = "${file.absolutePath}|${file.length()}|${file.lastModified()}"

    private fun cacheFile(context: Context, file: File): File {
        val dir = File(root(context), "text").apply { mkdirs() }
        // Прибираємо текст файлів, яких уже немає (видалені, перейменовані, тимчасові копії чужих PDF).
        dir.listFiles()?.forEach { f ->
            val path = runCatching { JSONObject(f.readText()).optString("key").substringBefore('|') }.getOrNull()
            if (path.isNullOrEmpty() || !File(path).exists()) f.delete()
        }
        return File(dir, Integer.toHexString(file.absolutePath.hashCode()) + ".json")
    }

    /**
     * Розпізнає сторінки, яких ще немає в [pages], по одній; після кожної викликає [onPage] і
     * зберігає результат. Скасування корутини зупиняє Tesseract посеред сторінки.
     */
    suspend fun recognize(context: Context, file: File, pdf: PdfDoc, pages: MutableList<List<OcrWord>?>, onPage: (Int, List<OcrWord>) -> Unit) {
        if (pages.all { it != null }) return
        val tess = TessBaseAPI()
        val stop = currentCoroutineContext().job.invokeOnCompletion { tess.stop() }
        try {
            if (!tess.init(root(context).absolutePath, LANGS)) throw IOException("Tesseract init")
            tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
            for (index in pages.indices) {
                if (pages[index] != null) continue
                currentCoroutineContext().ensureActive()
                val bitmap = pdf.render(index, RENDER_WIDTH) ?: return
                val words = ArrayList<OcrWord>()
                try {
                    tess.setImage(bitmap)
                    tess.getUTF8Text()
                    currentCoroutineContext().ensureActive()
                    val w = bitmap.width.toFloat()
                    val h = bitmap.height.toFloat()
                    val it = tess.resultIterator
                    if (it != null) {
                        try {
                            it.begin()
                            do {
                                val text = it.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD)?.trim()
                                val box = it.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                                if (!text.isNullOrEmpty() && box != null && !box.isEmpty) {
                                    words += OcrWord(text, Box(box.left / w, box.top / h, box.right / w, box.bottom / h))
                                }
                            } while (it.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
                        } finally {
                            it.delete()
                        }
                    }
                } finally {
                    tess.clear()
                    bitmap.recycle()
                }
                pages[index] = words
                save(context, file, pages)
                onPage(index, words)
            }
        } finally {
            stop.dispose()
            tess.recycle()
        }
    }

    /**
     * Усі входження [query] — по порядку сторінок і слів. Пошук без урахування регістру, апострофів
     * різного виду й однакових на вигляд латинських і кириличних літер (OCR їх часто плутає).
     * Запит може йти через кілька слів; частина слова підсвічується пропорційно своїй довжині.
     */
    fun search(pages: List<List<OcrWord>?>, query: String): List<Hit> {
        val q = normalize(query.trim().replace(Regex("\\s+"), " "))
        if (q.isEmpty()) return emptyList()
        val hits = ArrayList<Hit>()
        pages.forEachIndexed { pageIndex, words ->
            if (words.isNullOrEmpty()) return@forEachIndexed
            val text = StringBuilder()
            val starts = IntArray(words.size)
            words.forEachIndexed { i, w ->
                if (i > 0) text.append(' ')
                starts[i] = text.length
                text.append(w.text)
            }
            val hay = normalize(text.toString())
            var from = 0
            while (true) {
                val at = hay.indexOf(q, from)
                if (at < 0) break
                val end = at + q.length
                val boxes = ArrayList<Box>()
                for (i in words.indices) {
                    val s = starts[i]
                    val e = s + words[i].text.length
                    if (e <= at || s >= end) continue
                    val len = (e - s).toFloat()
                    val b = words[i].box
                    val l = b.left + b.width * ((maxOf(at, s) - s) / len)
                    val r = b.left + b.width * ((minOf(end, e) - s) / len)
                    boxes += Box(l, b.top, r, b.bottom)
                }
                if (boxes.isNotEmpty()) hits += Hit(pageIndex, boxes)
                from = at + 1
            }
        }
        return hits
    }

    private const val LATIN = "aceiopxykmthb"
    private const val CYRILLIC = "асеіорхукмтнв"

    /** Посимвольно, тож довжина не змінюється й позиції збігаються з оригіналом. */
    fun normalize(s: String): String {
        val out = CharArray(s.length)
        for (i in s.indices) {
            var c = Character.toLowerCase(s[i])
            when (c) {
                '’', 'ʼ', '`', '‘', '´' -> c = '\''
                'ё' -> c = 'е'
                'ї' -> c = 'і' // OCR часто губить дві крапки над «ї»
                else -> LATIN.indexOf(c).let { if (it >= 0) c = CYRILLIC[it] }
            }
            out[i] = c
        }
        return String(out)
    }
}
