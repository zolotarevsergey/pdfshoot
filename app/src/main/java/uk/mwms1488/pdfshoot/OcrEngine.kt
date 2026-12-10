package uk.mwms1488.pdfshoot

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Пул Tesseract на весь застосунок: стільки потоків, скільки ядер (менше — лише коли бракує пам'яті),
 * у кожного свій екземпляр Tesseract. Одна сторінка — одне завдання, тож усі ядра зайняті навіть
 * коли розпізнається один документ.
 *
 * Черга спільна для всіх джерел, а наступне завдання обирається за важливістю: спершу документ,
 * відкритий зараз у перегляді, — з поточної сторінки й далі; далі сторінки скану, що ще знімається;
 * далі решта у фоні, по черзі надходження. Тож відкритий документ ніколи не чекає на фоновий.
 *
 * Потоки мають фоновий пріоритет (інтерфейс лишається плавним) і завершуються, простоявши
 * [IDLE_MS] без роботи — тоді ж звільняється пам'ять Tesseract.
 */
object OcrEngine {
    /** Власник завдань-сторінок скану, що ще знімається (документи — за своїм шляхом). */
    const val SCAN = "\u0000scan"

    private const val IDLE_MS = 20_000L
    // Tesseract з укр+англ словниками — ~40 МБ на екземпляр, плюс сіра сторінка ~6 МБ.
    private const val WORKER_BYTES = 48L shl 20

    class Task(val owner: String, val page: Int, val render: () -> Gray?, val done: (List<OcrWord>?) -> Unit) {
        internal val seq = counter.incrementAndGet()
        @Volatile internal var cancelled = false
    }

    private val counter = AtomicLong()
    private val lock = Object()
    private val queue = ArrayList<Task>()
    private val running = HashMap<Task, TessBaseAPI>()
    private var threads = 0
    private var dataPath = ""
    private var maxThreads = 1

    /** Для замірів: обмежити кількість потоків (0 — як вирішить [workers]). */
    @Volatile var limit = 0

    /** Документ у перегляді та його поточна сторінка: їх — першими. */
    @Volatile var focus: String? = null
    @Volatile var focusPage = 0

    /** Скільки потоків: усі ядра, якщо вистачає вільної пам'яті (половину лишаємо системі). */
    fun workers(context: Context): Int {
        val cores = Runtime.getRuntime().availableProcessors()
        val am = context.getSystemService(ActivityManager::class.java) ?: return cores
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val byMemory = (info.availMem / 2 / WORKER_BYTES).toInt()
        val n = minOf(cores, byMemory, if (am.isLowRamDevice) 2 else cores).coerceAtLeast(1)
        return if (limit > 0) minOf(limit, n) else n
    }

    fun submit(context: Context, tasks: List<Task>) {
        if (tasks.isEmpty()) return
        val start: Int
        synchronized(lock) {
            dataPath = Ocr.dataPath(context)
            maxThreads = workers(context)
            queue += tasks
            start = (minOf(maxThreads, queue.size + running.size) - threads).coerceAtLeast(0)
            threads += start
            lock.notifyAll()
        }
        repeat(start) { Thread(::work, "ocr").start() }
    }

    /** Зняти всі завдання [owner]; ті, що вже розпізнаються, перериваються посеред сторінки. */
    fun cancel(owner: String) {
        val dropped = ArrayList<Task>()
        synchronized(lock) {
            queue.removeAll { t -> (t.owner == owner).also { if (it) { t.cancelled = true; dropped += t } } }
            for ((t, tess) in running) if (t.owner == owner) { t.cancelled = true; tess.stop() }
        }
        dropped.forEach { it.done(null) }
    }

    private fun next(): Task {
        val f = focus
        val page = focusPage
        val best = queue.minWith(compareBy<Task>(
            { when (it.owner) { f -> 0; SCAN -> 1; else -> 2 } },
            // Відкритий документ: від поточної сторінки до кінця, потім — попередні.
            { if (it.owner == f) (it.page - page).let { d -> if (d >= 0) d.toLong() else 1_000_000L - d } else it.seq },
        ))
        queue.remove(best)
        return best
    }

    private fun work() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        var tess: TessBaseAPI? = null
        try {
            while (true) {
                val task = synchronized(lock) {
                    if (queue.isEmpty()) lock.wait(IDLE_MS)
                    if (queue.isEmpty()) { threads--; return }
                    next()
                }
                var words: List<OcrWord>? = null
                try {
                    val page = if (task.cancelled) null else task.render()
                    if (page != null) {
                        words = if (Ocr.blank(page)) emptyList() else {
                            val t = tess ?: TessBaseAPI().also {
                                if (!it.init(dataPath, Ocr.LANGS)) { it.recycle(); throw IOException("Tesseract init") }
                                it.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
                                tess = it
                            }
                            val go = synchronized(lock) { (!task.cancelled).also { if (it) running[task] = t } }
                            if (go) Ocr.read(t, page) else null
                        }
                    }
                } catch (e: Exception) {
                    words = null
                } catch (e: OutOfMemoryError) {
                    words = null
                } finally {
                    val stopped = synchronized(lock) { running.remove(task); task.cancelled }
                    // Після stop() екземпляр не беремо далі: новий надійніший.
                    if (stopped) { tess?.recycle(); tess = null }
                }
                task.done(if (task.cancelled) null else words)
            }
        } finally {
            tess?.recycle()
        }
    }
}
