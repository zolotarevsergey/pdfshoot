package uk.mwms1488.pdfshoot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

/** Сторінка у відтінках сірого, байт на піксель — так Tesseract читає її швидше, ніж кольорову. */
class Gray(val bytes: ByteArray, val width: Int, val height: Int)

/**
 * Текст сторінок для пошуку. Скани — це картинки без текстового шару, тому текст розпізнається
 * Tesseract-ом (українська + англійська) прямо на телефоні; хто й коли розпізнає — див. [OcrIndex].
 * Словники (~8 МБ, tessdata_fast) не входять в APK, а качаються один раз із сервера оновлень.
 *
 * Розпізнане зберігається за SHA-1 вмісту файлу, а не за шляхом: перейменований скан, збережена до
 * сканів копія чи той самий PDF, удруге відкритий з іншої програми, нічого не розпізнають наново.
 */
object Ocr {
    const val LANGS = "ukr+eng"
    private val MODELS = listOf("ukr", "eng")
    const val RENDER_WIDTH = 2000 // ~240 dpi для A4: досить для звичайного шрифту, без зайвої пам'яті
    private const val CACHE_LIMIT = 40L shl 20 // старі тексти прибираються, коли їх більше за 40 МБ

    private fun root(context: Context) = File(context.filesDir, "ocr")
    private fun tessdata(context: Context) = File(root(context), "tessdata")
    fun dataPath(context: Context): String = root(context).absolutePath

    fun modelsReady(context: Context) = MODELS.all { File(tessdata(context), "$it.traineddata").isFile }

    private val downloading = Mutex()

    /** Качає словники, яких ще немає. [progress] — частка 0..1 від усього обсягу. */
    suspend fun ensureModels(context: Context, progress: (Float) -> Unit) = downloading.withLock {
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

    // ---- Кеш розпізнаного ----

    private val hashes = ConcurrentHashMap<String, String>()

    /** SHA-1 вмісту; пам'ятається, поки не зміняться розмір чи час зміни файлу. Читає диск. */
    fun hash(file: File): String {
        val stamp = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
        hashes[stamp]?.let { return it }
        val digest = MessageDigest.getInstance("SHA-1")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.also { hashes[stamp] = it }
    }

    private fun textDir(context: Context) = File(root(context), "text").apply { mkdirs() }
    private fun cacheFile(context: Context, hash: String) = File(textDir(context), "$hash.json")

    /** Розпізнане раніше: список на кожну сторінку, null — сторінку ще не розпізнано. */
    fun load(context: Context, hash: String, pageCount: Int): MutableList<List<OcrWord>?> {
        val pages = MutableList<List<OcrWord>?>(pageCount) { null }
        val file = cacheFile(context, hash)
        val json = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return pages
        file.setLastModified(System.currentTimeMillis()) // для прибирання: потрібне — свіже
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

    fun store(context: Context, hash: String, pages: List<List<OcrWord>?>) {
        if (pages.all { it == null }) return
        val array = JSONArray()
        for (page in pages) {
            if (page == null) { array.put(JSONObject.NULL); continue }
            array.put(JSONArray().apply {
                for (w in page) put(JSONArray().put(w.text).put(r(w.box.left)).put(r(w.box.top)).put(r(w.box.right)).put(r(w.box.bottom)))
            })
        }
        val target = cacheFile(context, hash)
        val tmp = File(target.path + ".tmp")
        tmp.writeText(JSONObject().put("pages", array).toString())
        tmp.renameTo(target)
    }

    private fun r(v: Float) = Math.round(v * 10000) / 10000.0

    /**
     * Файл змінився лише кутом сторінок [changed] (вміст файлу [oldHash] став [file]): решта
     * сторінок лишаються як були, тож їхній текст переноситься, а розпізнаються наново лише повернуті.
     */
    fun carry(context: Context, oldHash: String, file: File, changed: Collection<Int>) {
        val pages = load(context, oldHash, PdfDoc(file).use { it.pageCount })
        for (i in changed) if (i in pages.indices) pages[i] = null
        store(context, hash(file), pages)
    }

    /** Прибирає кеш старого формату й найдавніше відкривані тексти понад [CACHE_LIMIT]. */
    fun trim(context: Context) {
        val files = textDir(context).listFiles().orEmpty().filter { f ->
            val ok = f.name.length == 45 && f.name.endsWith(".json")
            if (!ok) f.delete()
            ok
        }.sortedByDescending { it.lastModified() }
        var total = 0L
        for (f in files) {
            total += f.length()
            if (total > CACHE_LIMIT) f.delete()
        }
    }

    // ---- Підготовка сторінки ----

    /** Великі бітмапи (~22 МБ кожен) — по одному: кілька робітників не вичерпають пам'ять разом. */
    private val bigBitmap = Any()

    fun <T> oneBigBitmap(block: () -> T): T = synchronized(bigBitmap, block)

    fun gray(bitmap: Bitmap): Gray {
        val w = bitmap.width
        val h = bitmap.height
        val out = ByteArray(w * h)
        val row = IntArray(w)
        for (y in 0 until h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            val o = y * w
            for (x in 0 until w) {
                val c = row[x]
                out[o + x] = (((c shr 16 and 0xFF) * 77 + (c shr 8 and 0xFF) * 150 + (c and 0xFF) * 29) shr 8).toByte()
            }
        }
        return Gray(out, w, h)
    }

    /** Готова сторінка скану (JPEG) — у сірому, тієї ж ширини, що й сторінки з PDF. */
    fun grayJpeg(file: File): Gray? = oneBigBitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) return@oneBigBitmap null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= RENDER_WIDTH) sample *= 2
        val decoded = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return@oneBigBitmap null
        val bitmap = if (decoded.width > RENDER_WIDTH * 6 / 5) {
            Bitmap.createScaledBitmap(decoded, RENDER_WIDTH, (decoded.height.toLong() * RENDER_WIDTH / decoded.width).toInt(), true)
                .also { decoded.recycle() }
        } else decoded
        try { gray(bitmap) } finally { bitmap.recycle() }
    }

    /**
     * Порожня сторінка (зворот аркуша, роздільник): темних точок майже немає — Tesseract не потрібен.
     * Дивимось кожну четверту точку кожного четвертого рядка: одне коротке слово вже дає кілька десятків.
     */
    fun blank(page: Gray): Boolean {
        val b = page.bytes
        var sum = 0L
        var n = 0
        for (y in 0 until page.height step 4) for (x in 0 until page.width step 4) { sum += b[y * page.width + x].toInt() and 0xFF; n++ }
        if (n == 0) return true
        val dark = sum / n - 80
        var count = 0
        for (y in 0 until page.height step 4) for (x in 0 until page.width step 4) {
            if ((b[y * page.width + x].toInt() and 0xFF) < dark && ++count >= 20) return false
        }
        return true
    }

    /** Слова сторінки з рамками. Перерване [TessBaseAPI.stop] дає неповний список. */
    fun read(tess: TessBaseAPI, page: Gray): List<OcrWord> {
        val words = ArrayList<OcrWord>()
        try {
            tess.setImage(page.bytes, page.width, page.height, 1, page.width)
            tess.getUTF8Text()
            val w = page.width.toFloat()
            val h = page.height.toFloat()
            val it = tess.resultIterator ?: return words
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
        } finally {
            tess.clear()
        }
        return words
    }

    // ---- Пошук ----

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
