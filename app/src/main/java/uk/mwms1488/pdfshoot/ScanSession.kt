package uk.mwms1488.pdfshoot

import android.app.Application
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Сторінка скану, поки він не збережений у PDF. */
data class Page(
    val id: Long,
    val source: File,          // знімок як є — з камери чи галереї
    val sourceRotation: Int,   // на скільки його повернути, щоб стояв рівно
    val quad: Quad,            // межі документа на рівно поставленому знімку
    val detected: Quad?,       // що знайшов пошук країв (null — нічого)
    val turn: Int = 0,         // поворот, обраний користувачем
    val filter: Filter = Filter.Auto,
    val result: File? = null,  // готова сторінка (JPEG)
    val busy: Boolean = true,
)

/** Куди дивиться застосунок. */
sealed interface Screen {
    data object List : Screen
    data object Camera : Screen
    data class Review(val index: Int) : Screen
    data class Crop(val id: Long) : Screen
    /** [external] — PDF, відкритий з іншої програми: лежить у кеші, а не серед сканів. */
    data class Viewer(val path: String, val external: Boolean = false) : Screen
    data class Pages(val path: String, val external: Boolean = false) : Screen
}

/** Для чого знімаються чи правляться сторінки в [ScanSession.pages]. */
sealed interface Purpose {
    data object NewScan : Purpose
    /** Додати до документа, що редагується, починаючи з місця [at]. */
    data class Insert(val at: Int) : Purpose
    /** Зняти замість сторінки [id]. */
    data class Replace(val id: Long) : Purpose
    /** Обрізати чи виправити сторінку [id]; [direct] — з перегляду: одразу зберегти документ. */
    data class Fix(val id: Long, val direct: Boolean) : Purpose
}

/** Документ, сторінки якого редагуються. Файл не змінюється, доки не натиснуто «Зберегти». */
class EditState(val path: String, val external: Boolean, private val count: Int) {
    val pages = mutableStateListOf<EditPage>().apply { repeat(count) { add(EditPage(it.toLong(), it)) } }
    private var nextId = count.toLong()

    val changed: Boolean
        get() = pages.size != count || pages.withIndex().any { (i, p) -> p.origin != i || p.turn % 360 != 0 }
    val busy: Boolean get() = pages.any { it.busy }

    fun index(id: Long) = pages.indexOfFirst { it.id == id }

    fun change(id: Long, change: (EditPage) -> EditPage) {
        val i = index(id)
        if (i >= 0) pages[i] = change(pages[i])
    }

    fun move(id: Long, delta: Int) {
        val i = index(id)
        if (i >= 0 && i + delta in pages.indices) pages.add(i + delta, pages.removeAt(i))
    }

    fun insert(at: Int, images: List<File>) =
        pages.addAll(at.coerceIn(0, pages.size), images.map { EditPage(nextId++, null, it) })
}

enum class FlashMode(val label: String) { Off("Вимк."), Auto("Авто"), On("Увімк."), Torch("Ліхтар") }

/** Сторінки поточного скану й навігація. ViewModel — переживає поворот екрана. */
class ScanSession(app: Application) : AndroidViewModel(app) {
    val pages = mutableStateListOf<Page>()
    var screen by mutableStateOf<Screen>(Screen.List)

    /** Чи вже оброблено намір, яким запущено застосунок (поворот екрана не відкриває файл удруге). */
    var launchHandled = false

    /** Триває копіювання PDF, відкритого з іншої програми. */
    var opening by mutableStateOf(false)
        private set

    /** Куди повернутись із такого PDF; null — застосунок запущено самим файлом, «Назад» його закриває. */
    var returnTo: Screen? = null
        private set

    private val prefs = app.getSharedPreferences("scan", Context.MODE_PRIVATE)
    var flash by mutableStateOf(runCatching { FlashMode.valueOf(prefs.getString("flash", null)!!) }.getOrDefault(FlashMode.Off))
        private set

    /** Фільтр нових сторінок — останній, який обирав користувач. */
    private var defaultFilter = runCatching { Filter.valueOf(prefs.getString("filter", null)!!) }.getOrDefault(Filter.Auto)

    /** Документ, що редагується, і для чого зараз камера й сторінки: новий скан чи зміни в ньому. */
    var edit by mutableStateOf<EditState?>(null)
        private set
    var purpose by mutableStateOf<Purpose>(Purpose.NewScan)
        private set

    private val dir = File(app.cacheDir, "session")
    /** Нові сторінки документа, що редагується: живуть, доки його не збережено. */
    private val editDir = File(app.cacheDir, "edit")
    private var nextId = 1L
    private val jobs = HashMap<Long, Job>()

    // Обробка 12-Мп знімка займає сотні мегабайт нативної пам'яті: не більше двох одночасно.
    private val work = Dispatchers.Default.limitedParallelism(2)

    init {
        dir.deleteRecursively() // залишки скану, перерваного закриттям застосунку
        dir.mkdirs()
        editDir.deleteRecursively()
        editDir.mkdirs()
        viewModelScope.launch(Dispatchers.Default) { DocImage.warmUp() }
    }

    /**
     * PDF з іншої програми: копіюємо в кеш (право читати адресу діє недовго) й показуємо.
     * [cold] — застосунок запущено цим файлом, а не він уже був відкритий.
     */
    fun openExternal(uri: Uri, cold: Boolean) {
        val context = getApplication<Application>()
        opening = true
        viewModelScope.launch {
            val file = withContext(Dispatchers.IO) { runCatching { Docs.copyExternal(context, uri) }.getOrNull() }
            opening = false
            if (file == null) {
                Toast.makeText(context, "Не вдалося відкрити PDF", Toast.LENGTH_LONG).show()
                return@launch
            }
            val now = screen
            if (!(now is Screen.Viewer && now.external)) returnTo = if (cold) null else now
            screen = Screen.Viewer(file.path, external = true)
        }
    }

    fun nextFlash() {
        flash = FlashMode.entries[(flash.ordinal + 1) % FlashMode.entries.size]
        prefs.edit().putString("flash", flash.name).apply()
    }

    /** Знімок із камери: зберегти, знайти краї, обробити. */
    fun addCaptured(jpeg: ByteArray, rotation: Int) {
        val id = nextId++
        viewModelScope.launch {
            val source = withContext(Dispatchers.IO) { File(dir, "src-$id.jpg").apply { writeBytes(jpeg) } }
            add(id, source, rotation)
        }
    }

    fun addFromGallery(uris: List<Uri>) {
        val context = getApplication<Application>()
        for (uri in uris) {
            val id = nextId++
            viewModelScope.launch {
                val loaded = withContext(Dispatchers.IO) {
                    runCatching {
                        val source = File(dir, "src-$id.jpg")
                        context.contentResolver.openInputStream(uri)!!.use { input -> source.outputStream().use { input.copyTo(it) } }
                        source to ExifInterface(source).rotationDegrees
                    }.getOrNull()
                }
                if (loaded != null) add(id, loaded.first, loaded.second)
            }
        }
    }

    private suspend fun add(id: Long, source: File, rotation: Int) {
        // Сторінка з'являється одразу (із «зачекайте»), щоб лічильник на кнопці відгукувався миттєво.
        pages += Page(id, source, rotation, Quad.Full, detected = null, filter = defaultFilter)
        val detected = withContext(work) { runCatching { DocImage.detect(source, rotation) }.getOrNull() }
        update(id) { it.copy(quad = detected ?: Quad.Full, detected = detected) }
    }

    fun page(id: Long): Page? = pages.firstOrNull { it.id == id }

    /** Змінити сторінку; якщо змінились межі, поворот чи фільтр — обробити наново. */
    fun update(id: Long, change: (Page) -> Page) {
        val index = pages.indexOfFirst { it.id == id }
        if (index < 0) return
        val old = pages[index]
        val new = change(old)
        val stale = new.result == null || new.quad != old.quad || new.turn != old.turn || new.filter != old.filter
        if (!stale) {
            pages[index] = new
            return
        }
        pages[index] = new.copy(busy = true)
        // Фільтр, обраний для виправлення старої сторінки, на нові скани не переходить.
        if (new.filter != old.filter && purpose !is Purpose.Fix) {
            defaultFilter = new.filter
            prefs.edit().putString("filter", new.filter.name).apply()
        }
        jobs[id]?.cancel()
        jobs[id] = viewModelScope.launch {
            val result = withContext(work) {
                runCatching {
                    val jpeg = DocImage.process(new.source, new.sourceRotation, new.quad, new.turn, new.filter)
                    File(dir, "page-$id-${System.nanoTime()}.jpg").apply { writeBytes(jpeg) }
                }.getOrNull()
            }
            val i = pages.indexOfFirst { it.id == id }
            if (i < 0 || result == null) return@launch
            val current = pages[i]
            // Поки обробляли, користувач міг змінити сторінку ще раз — тоді цей результат застарів.
            if (current.quad != new.quad || current.turn != new.turn || current.filter != new.filter) {
                result.delete()
                return@launch
            }
            current.result?.delete()
            pages[i] = current.copy(result = result, busy = false)
            // Текст — поки знімаються наступні сторінки.
            if (purpose == Purpose.NewScan) OcrIndex.prefetch(getApplication(), result)
        }
    }

    fun remove(id: Long) {
        jobs.remove(id)?.cancel()
        val page = page(id) ?: return
        pages.remove(page)
        page.source.delete()
        page.result?.delete()
    }

    fun clear() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        OcrIndex.clearScan()
        pages.clear()
        dir.listFiles()?.forEach { it.delete() }
    }

    /** Готові сторінки — у PDF. Сесія очищується. */
    suspend fun save(title: String): File {
        val files = pages.map { requireNotNull(it.result) { "Сторінка ще обробляється" } }
        val file = withContext(Dispatchers.IO) {
            Docs.save(getApplication(), files, title).also { runCatching { OcrIndex.adopt(getApplication(), it, files) } }
        }
        clear()
        return file
    }

    // ---------- Редагування збереженого документа ----------

    /** Почати редагування [path] (або продовжити вже почате). false — файл не читається. */
    suspend fun openEdit(path: String, external: Boolean): Boolean {
        if (edit?.path == path) return true
        val count = withContext(Dispatchers.IO) { runCatching { PdfDoc(File(path)).use { it.pageCount } }.getOrDefault(0) }
        if (count == 0) return false
        editDir.listFiles()?.forEach { it.delete() }
        edit = EditState(path, external, count)
        return true
    }

    fun closeEdit() {
        edit = null
        editDir.listFiles()?.forEach { it.delete() }
    }

    /** Незбережений скан чекає: камера зайнята ним, і сторінки документа туди не підмішуємо. */
    val scanPending: Boolean get() = purpose == Purpose.NewScan && pages.isNotEmpty()

    /** Зняти сторінки для документа: [what] — [Purpose.Insert] або [Purpose.Replace]. */
    fun shootFor(what: Purpose) {
        clear()
        purpose = what
        screen = Screen.Camera
    }

    /** Вийти зі зйомки чи виправлення, нічого не взявши. */
    fun leaveScan() {
        val fix = purpose as? Purpose.Fix
        val doc = edit
        clear()
        purpose = Purpose.NewScan
        screen = when {
            doc == null -> Screen.List
            fix?.direct == true -> { closeEdit(); Screen.Viewer(doc.path, doc.external) }
            else -> Screen.Pages(doc.path, doc.external)
        }
    }

    /** Знімок сторінки документа, як є, і на скільки його повернути, щоб стояв рівно. */
    private fun original(doc: EditState, page: EditPage, target: File): Int {
        if (page.origin == null) {
            page.image!!.copyTo(target, overwrite = true)
            return page.turn
        }
        val file = File(doc.path)
        val jpeg = PdfWriter.image(file, page.origin)
        if (jpeg != null) {
            target.writeBytes(jpeg)
            return PdfWriter.rotations(file)!![page.origin] + page.turn
        }
        PdfDoc(file).use { pdf ->
            val ratio = pdf.ratios[page.origin]
            // A4 при 300 dpi: довша сторона 3508 px.
            val width = if (ratio > 1) 3508 else (3508 * ratio).toInt().coerceAtLeast(16)
            val bitmap = checkNotNull(pdf.render(page.origin, width))
            target.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 96, it) }
            bitmap.recycle()
        }
        return page.turn
    }

    /** Відкрити сторінку документа для обрізання й виправлення. */
    suspend fun fix(pageId: Long, direct: Boolean): Boolean {
        val doc = edit ?: return false
        val page = doc.pages.firstOrNull { it.id == pageId } ?: return false
        clear()
        val id = nextId++
        val source = File(dir, "src-$id.jpg")
        val rotation = withContext(Dispatchers.IO) { runCatching { original(doc, page, source) }.getOrNull() } ?: return false
        purpose = Purpose.Fix(pageId, direct)
        // Спершу сторінка як є: вона могла вже бути обробленою. Знайдені краї — за кнопкою.
        pages += Page(id, source, rotation, Quad.Full, detected = null, filter = Filter.Original)
        update(id) { it }
        screen = Screen.Crop(id)
        viewModelScope.launch {
            val detected = withContext(work) { runCatching { DocImage.detectInPage(source, rotation) }.getOrNull() }
            if (detected != null) update(id) { it.copy(detected = detected) }
        }
        return true
    }

    /** Рівні лінії, білий папір без плям, чисті краї — сторінкам [ids], не виходячи з документа. */
    fun autoFix(ids: List<Long>, onDone: (failed: Int) -> Unit) {
        val doc = edit ?: return
        ids.forEach { id -> doc.change(id) { it.copy(busy = true) } }
        viewModelScope.launch {
            var failed = 0
            ids.mapNotNull { id -> doc.pages.firstOrNull { it.id == id } }.map { page ->
                launch {
                    val result = withContext(work) {
                        val source = File(editDir, "src-${page.id}-${System.nanoTime()}.jpg")
                        try {
                            runCatching {
                                val rotation = original(doc, page, source)
                                File(editDir, "fix-${page.id}-${System.nanoTime()}.jpg").apply {
                                    writeBytes(DocImage.process(source, rotation, DocImage.leftovers(source, rotation), 0, Filter.Auto))
                                }
                            }.getOrNull()
                        } finally {
                            source.delete()
                        }
                    }
                    if (result == null) failed++
                    doc.change(page.id) {
                        // Поки обробляли, сторінку могли ще повернути: цей поворот лишається.
                        if (result == null) it.copy(busy = false)
                        else it.copy(origin = null, image = result, turn = it.turn - page.turn, busy = false)
                    }
                }
            }.forEach { it.join() }
            onDone(failed)
        }
    }

    /** Зняті чи виправлені сторінки — у документ, що редагується. */
    suspend fun applyToEdit() {
        val doc = edit ?: return
        val what = purpose
        val images = withContext(Dispatchers.IO) {
            pages.map { p -> p.result!!.copyTo(File(editDir, "new-${p.id}-${System.nanoTime()}.jpg")) }
        }
        val replaced = (what as? Purpose.Replace)?.id ?: (what as? Purpose.Fix)?.id
        if (replaced != null) {
            val at = doc.index(replaced)
            if (at >= 0) doc.pages.removeAt(at)
            doc.insert(if (at >= 0) at else doc.pages.size, images)
        } else {
            doc.insert((what as Purpose.Insert).at, images)
        }
        clear()
        purpose = Purpose.NewScan
        screen = Screen.Pages(doc.path, doc.external)
    }

    /** Записати зміни. Свій скан переписується, а з чужого PDF виходить новий документ серед сканів. */
    suspend fun saveEdit(): File {
        val doc = checkNotNull(edit)
        val context = getApplication<Application>()
        val list = doc.pages.toList()
        val file = withContext(Dispatchers.IO) {
            val source = File(doc.path)
            OcrIndex.forget(source)?.join()
            val known = runCatching { Ocr.load(context, Ocr.hash(source), PdfDoc(source).use { it.pageCount }) }.getOrNull()
            val target = if (doc.external) Docs.newFile(context, source.nameWithoutExtension) else source
            PdfEdit.write(context, source, list, target)
            // Розпізнаний текст незмінених сторінок переноситься; наново — лише нові й повернуті.
            if (known != null) runCatching {
                Ocr.store(context, Ocr.hash(target), list.map { p -> if (p.origin != null && p.turn % 360 == 0) known[p.origin] else null })
            }
            target
        }
        closeEdit()
        return file
    }

    val allReady: Boolean get() = pages.isNotEmpty() && pages.all { !it.busy && it.result != null }
}
