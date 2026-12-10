package uk.mwms1488.pdfshoot

import android.content.Context
import android.os.Build
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/** Текст документа для перегляду: що вже розпізнано й що зараз робиться. */
class OcrState(
    val pages: List<List<OcrWord>?> = emptyList(),
    val status: String? = null, // null — нічого не робиться (усе готово або ще не почали)
    val progress: Float = 0f,
    val failed: Boolean = false,
)

/**
 * Хто й коли розпізнає. Документ починає розпізнаватись, щойно його відкрито, і продовжує у фоні,
 * коли перегляд закрили: наступного разу пошук миттєвий. Розпізнане раніше береться з кешу
 * ([Ocr.load]), а PDF із текстовим шаром (не скан) читається без OCR — точно й за долі секунди.
 *
 * Новий скан розпізнається ще під час зйомки — кожна готова сторінка одразу йде в [OcrEngine], поки
 * знімаються наступні, — тож збережений PDF приходить у перегляд уже з текстом ([adopt]).
 */
object OcrIndex {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val states = ConcurrentHashMap<String, MutableStateFlow<OcrState>>()
    private val jobs = HashMap<String, Job>()

    fun state(file: File): StateFlow<OcrState> = flow(file)
    private fun flow(file: File) = states.getOrPut(file.absolutePath) { MutableStateFlow(OcrState()) }

    /** Перегляд відкрив [file]: розпізнавати його першим, від сторінки [page]. Повторний виклик — продовжити після збою. */
    fun open(context: Context, file: File, page: Int = 0) {
        OcrEngine.focus = file.absolutePath
        OcrEngine.focusPage = page
        start(context.applicationContext, file)
    }

    fun focusPage(file: File, page: Int) {
        if (OcrEngine.focus == file.absolutePath) OcrEngine.focusPage = page
    }

    /** Перегляд закрито: документ дорозпізнається у фоні, вже без переваги. */
    fun close(file: File) {
        if (OcrEngine.focus == file.absolutePath) OcrEngine.focus = null
    }

    /** Файл видаляють, перейменовують чи переписують: зупинити його розпізнавання (зроблене збережено). */
    fun forget(file: File): Job? {
        val job = synchronized(jobs) { jobs.remove(file.absolutePath) }
        job?.cancel()
        OcrEngine.cancel(file.absolutePath)
        states[file.absolutePath]?.value = OcrState() // той самий потік стану: перегляд, що слухає, побачить новий текст
        return job
    }

    private fun start(app: Context, file: File) {
        synchronized(jobs) {
            if (jobs[file.absolutePath]?.isActive == true) return
            val job = scope.launch { index(app, file) }
            jobs[file.absolutePath] = job
            job.invokeOnCompletion { synchronized(jobs) { if (jobs[file.absolutePath] === job) jobs.remove(file.absolutePath) } }
        }
    }

    private suspend fun index(app: Context, file: File) {
        val path = file.absolutePath
        val flow = flow(file)
        val pdf = runCatching { PdfDoc(file) }.getOrNull() ?: return
        try {
            val hash = Ocr.hash(file)
            val total = pdf.pageCount
            val pages = Ocr.load(app, hash, total)
            val job = currentCoroutineContext().job
            fun publish(status: String? = null, progress: Float = 0f, failed: Boolean = false) {
                // Скасоване завдання ([forget]) мовчить: його місце вже може займати нове.
                if (job.isActive) flow.value = OcrState(pages.toList(), status, progress, failed)
            }
            fun recognizing() {
                val done = pages.count { it != null }
                publish("Розпізнаю текст: ${minOf(done + 1, total)} з $total", done.toFloat() / total)
            }
            publish()
            if (pages.all { it != null }) return

            // PDF з іншої програми часто має справжній текст — його не треба розпізнавати.
            if (Build.VERSION.SDK_INT >= 35) {
                var found = false
                for (i in pages.indices) {
                    if (pages[i] != null) continue
                    currentCoroutineContext().ensureActive()
                    pdf.textLayer(i)?.let { pages[i] = it; found = true }
                }
                if (found) { Ocr.store(app, hash, pages); publish() }
                if (pages.all { it != null }) return
            }

            if (!Ocr.modelsReady(app)) {
                val note = "Завантажую словники для розпізнавання (один раз)…"
                publish(note)
                try {
                    Ocr.ensureModels(app) { publish(note, it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    publish("Не вдалося завантажити словники — потрібен інтернет", failed = true)
                    return
                }
            }

            val todo = pages.indices.filter { pages[it] == null }
            val results = Channel<Pair<Int, List<OcrWord>?>>(Channel.UNLIMITED)
            recognizing()
            OcrEngine.submit(app, todo.map { i ->
                OcrEngine.Task(path, i, { pdf.grayPage(i, Ocr.RENDER_WIDTH) }) { results.trySend(i to it) }
            })
            var failed = 0
            var saved = System.currentTimeMillis()
            try {
                repeat(todo.size) {
                    val (i, words) = results.receive()
                    if (words == null) failed++ else pages[i] = words
                    // Записуємо не після кожної сторінки, а раз на кілька секунд: перерване продовжиться з місця.
                    if (System.currentTimeMillis() - saved > 3000) { Ocr.store(app, hash, pages); saved = System.currentTimeMillis() }
                    recognizing()
                }
            } finally {
                OcrEngine.cancel(path) // якщо перервано — решта сторінок не потрібна
                withContext(NonCancellable) { Ocr.store(app, hash, pages) }
            }
            if (failed > 0) publish("Не вдалося розпізнати текст", failed = true) else publish()
        } finally {
            pdf.close()
        }
    }

    // ---- Скан, що ще знімається ----

    private val scanWords = ConcurrentHashMap<String, List<OcrWord>>()
    private fun stamp(f: File) = "${f.absolutePath}|${f.length()}|${f.lastModified()}"

    /** Готова сторінка скану: розпізнати у фоні, поки знімаються наступні. */
    fun prefetch(context: Context, jpeg: File) {
        val app = context.applicationContext
        if (!Ocr.modelsReady(app)) { warmUp(app); return }
        val key = stamp(jpeg)
        OcrEngine.submit(app, listOf(OcrEngine.Task(OcrEngine.SCAN, 0, { Ocr.grayJpeg(jpeg) }) { words ->
            if (words != null && stamp(jpeg) == key) scanWords[key] = words
        }))
    }

    /** Скан збережено в [pdf] зі сторінок [jpegs]: те, що вже розпізнано, стає текстом PDF. */
    fun adopt(context: Context, pdf: File, jpegs: List<File>) {
        val pages = jpegs.map { scanWords[stamp(it)] }
        if (pages.any { it != null }) Ocr.store(context, Ocr.hash(pdf), pages)
    }

    /** Скан збережено чи скасовано. */
    fun clearScan() {
        OcrEngine.cancel(OcrEngine.SCAN)
        scanWords.clear()
    }

    private val warm = AtomicBoolean()

    /** Раз на запуск: прибрати старий кеш і заздалегідь завантажити словники, щоб перший пошук не чекав. */
    fun warmUp(context: Context) {
        if (!warm.compareAndSet(false, true)) return
        val app = context.applicationContext
        scope.launch {
            runCatching { Ocr.trim(app) }
            runCatching { Ocr.ensureModels(app) {} }.onFailure { warm.set(false) }
        }
    }
}
