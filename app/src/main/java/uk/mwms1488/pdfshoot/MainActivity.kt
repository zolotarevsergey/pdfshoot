package uk.mwms1488.pdfshoot

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.lifecycle.viewmodel.compose.viewModel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val session: ScanSession by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { PdfShootTheme { App(onExit = ::finish) } }
        UpdateJob.schedule(this)
        if (!session.launchHandled) {
            session.launchHandled = true
            openPdf(intent, cold = true)
        }
    }

    /** Застосунок уже відкритий, а в іншій програмі обрали «Відкрити PDF» ним. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openPdf(intent, cold = false)
    }

    private fun openPdf(intent: Intent?, cold: Boolean) {
        val uri = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.data ?: return
        session.openExternal(uri, cold)
    }

    override fun onResume() {
        super.onResume()
        // Запит Android «дозволити встановлення» має відкритись із цього вікна, а не з окремого.
        Updater.asker = { startActivity(it) }
        Updater.start(this, visible = true, force = false)
    }

    override fun onPause() {
        Updater.asker = null
        super.onPause()
    }
}

@Composable
private fun PdfShootTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
private fun App(onExit: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session: ScanSession = viewModel()

    var docs by remember { mutableStateOf<List<Doc>?>(null) } // null — ще читаємо диск
    LaunchedEffect(Unit) { OcrIndex.warmUp(context) }
    var version by remember { mutableIntStateOf(0) }           // росте після кожної зміни на диску
    var saving by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf<String?>(null) }    // запропонована назва, поки відкрито діалог
    var discarding by remember { mutableStateOf(false) }

    LaunchedEffect(version) {
        docs = withContext(Dispatchers.IO) { Docs.list(context) }
    }

    fun save(title: String) {
        naming = null
        saving = true
        scope.launch {
            val saved = runCatching { session.save(title) }
            saving = false
            saved.onSuccess {
                version++
                session.screen = Screen.Viewer(it.path) // одразу показуємо результат: звідти ж і «Поширити»
            }.onFailure {
                Toast.makeText(context, "Не вдалося зберегти: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** З камери назад: зняте не губимо мовчки. */
    fun closeCamera() {
        if (session.pages.isEmpty()) session.leaveScan() else discarding = true
    }

    naming?.let { proposed ->
        RenameDialog(
            initial = proposed,
            heading = "Назва файлу",
            // Закриття діалогу не губить скан: він зберігається під запропонованою назвою.
            dismissLabel = "Типова назва",
            onDismiss = { save(proposed) },
            onConfirm = { save(it) },
        )
    }

    if (discarding) {
        val n = session.pages.size
        AlertDialog(
            onDismissRequest = { discarding = false },
            title = { Text(if (session.purpose == Purpose.NewScan) "Скасувати скан?" else "Не додавати зняте?") },
            text = { Text("Знято сторінок: $n. Їх не буде збережено.") },
            confirmButton = {
                TextButton(onClick = {
                    discarding = false
                    session.leaveScan()
                }) { Text(if (session.purpose == Purpose.NewScan) "Скасувати скан" else "Не додавати") }
            },
            dismissButton = {
                TextButton(onClick = {
                    discarding = false
                    session.screen = Screen.Review(n - 1)
                }) { Text("До сторінок") }
            },
        )
    }

    val screen = session.screen.let {
        val path = (it as? Screen.Viewer)?.path ?: (it as? Screen.Pages)?.path
        if (path != null && !File(path).exists()) Screen.List else it
    }
    // Оновлення закриває застосунок: воно чекає, доки користувач повернеться до списку без скану.
    SideEffect { Updater.hold = screen != Screen.List || saving || naming != null || session.pages.isNotEmpty() }

    fun print(file: File) {
        if (!Printing.print(context, file)) Toast.makeText(context, "Друк недоступний", Toast.LENGTH_SHORT).show()
    }

    /** Сторінки документа, що редагується, — у файл; далі показуємо його. */
    fun saveEdit() {
        val before = session.edit ?: return
        saving = true
        scope.launch {
            val saved = runCatching { session.saveEdit() }
            saving = false
            saved.onSuccess {
                version++ // мініатюра в списку перемалюється
                session.screen = Screen.Viewer(it.path)
                Toast.makeText(context, if (before.external) "Збережено до сканів" else "Збережено", Toast.LENGTH_SHORT).show()
            }.onFailure {
                if (session.screen !is Screen.Pages) session.screen = Screen.Pages(before.path, before.external)
                Toast.makeText(context, "Не вдалося зберегти: ${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Редагувати [path]: усі сторінки або одразу межі сторінки [crop]. */
    fun edit(path: String, external: Boolean, crop: Int? = null) {
        // Камера й сторінки зайняті: PDF відкрито з іншої програми посеред сканування.
        if (session.pages.isNotEmpty() || session.purpose != Purpose.NewScan) {
            Toast.makeText(context, "Спершу завершіть чи скасуйте почате сканування", Toast.LENGTH_LONG).show()
            return
        }
        scope.launch {
            session.closeEdit()
            val ok = session.openEdit(path, external) && (crop == null || session.fix(crop.toLong(), direct = true))
            if (!ok) Toast.makeText(context, "Не вдалося відкрити сторінку", Toast.LENGTH_SHORT).show()
            else if (crop == null) session.screen = Screen.Pages(path, external)
        }
    }

    // Архів, для якого обирається місце на телефоні.
    var archivePath by rememberSaveable { mutableStateOf<String?>(null) }
    val archiveSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val archive = archivePath?.let(::File)
        archivePath = null
        if (uri != null && archive != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openOutputStream(uri)!!.use { out -> archive.inputStream().use { it.copyTo(out) } } }.isSuccess
            }
            Toast.makeText(context, if (ok) "Архів збережено" else "Не вдалося зберегти архів", Toast.LENGTH_SHORT).show()
        }
    }

    fun archive(docs: List<Doc>, title: String, format: ArchiveFormat, send: Boolean) {
        saving = true
        scope.launch {
            val made = withContext(Dispatchers.IO) { runCatching { Archive.create(context, docs.map { it.file }, title, format) } }
            saving = false
            made.onSuccess {
                if (send) Docs.share(context, listOf(it), format.mime, "Надіслати архів")
                else { archivePath = it.path; archiveSaver.launch(it.name) }
            }.onFailure { Toast.makeText(context, "Не вдалося створити архів: ${it.message}", Toast.LENGTH_LONG).show() }
        }
    }

    AnimatedContent(
        targetState = screen,
        contentKey = { it::class },
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        label = "screen",
    ) { target ->
        when (target) {
            Screen.List -> ListScreen(
                docs = docs,
                saving = saving || session.opening,
                onScan = { session.screen = Screen.Camera },
                appVersion = remember { Updater.installedName(context) },
                onShareApk = {
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { Docs.appApk(context) } }
                            .onSuccess { Docs.shareApk(context, it) }
                            .onFailure { Toast.makeText(context, "Не вдалося підготувати APK", Toast.LENGTH_SHORT).show() }
                    }
                },
                onShareLink = { Docs.shareLink(context) },
                onCheckUpdate = {
                    Toast.makeText(context, "Перевіряю оновлення…", Toast.LENGTH_SHORT).show()
                    Updater.start(context, visible = true, force = true) { outcome ->
                        val text = when (outcome) {
                            Updater.Outcome.UpToDate -> "У вас найновіша версія"
                            Updater.Outcome.Unreachable -> "Сервер оновлень недоступний"
                            Updater.Outcome.Failed -> "Не вдалося оновити"
                            Updater.Outcome.Disabled -> "Debug-збірка не оновлюється"
                            else -> null // «Оновлюю…» каже сам Updater
                        }
                        if (text != null) Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
                    }
                },
                onOpen = { session.screen = Screen.Viewer(it.file.path) },
                onShare = { list -> Docs.share(context, list.map { it.file }, "application/pdf", "Поширити PDF") },
                onArchive = ::archive,
                onPrint = { print(it.file) },
                onRename = { doc, title ->
                    OcrIndex.forget(doc.file) // текст за вмістом — новий шлях підхопить зроблене
                    val renamed = Docs.rename(doc.file, title)
                    if (renamed == null) Toast.makeText(context, "Така назва вже є або вона порожня", Toast.LENGTH_SHORT).show()
                    else version++
                },
                onDelete = { list ->
                    for (doc in list) {
                        OcrIndex.forget(doc.file)
                        doc.file.delete()
                    }
                    version++
                },
            )

            Screen.Camera -> CameraScreen(
                session = session,
                onClose = ::closeCamera,
                onDone = { session.screen = Screen.Review(session.pages.size - 1) },
            )

            is Screen.Review -> ReviewScreen(
                session = session,
                startIndex = target.index,
                saving = saving,
                onBack = {
                    session.screen = session.pages.firstOrNull()?.takeIf { session.purpose is Purpose.Fix }?.let { Screen.Crop(it.id) } ?: Screen.Camera
                },
                onAdd = { session.screen = Screen.Camera },
                onCrop = { session.screen = Screen.Crop(it) },
                onSave = {
                    val what = session.purpose
                    if (what == Purpose.NewScan) naming = Docs.defaultTitle()
                    else scope.launch {
                        runCatching { session.applyToEdit() }
                            .onSuccess { if (what is Purpose.Fix && what.direct) saveEdit() }
                            .onFailure { Toast.makeText(context, "Не вдалося: ${it.message}", Toast.LENGTH_LONG).show() }
                    }
                },
            )

            is Screen.Crop -> {
                val page = session.page(target.id)
                val index = session.pages.indexOfFirst { it.id == target.id }.coerceAtLeast(0)
                if (page == null) {
                    // Екран ще зникає в анімації (сторінку закрито) — нікуди не переходимо; інакше
                    // Android вивантажив застосунок і знімка вже немає.
                    LaunchedEffect(Unit) { if (session.screen == target) session.leaveScan() }
                } else {
                    CropScreen(
                        page = page,
                        // Обрізання старої сторінки починається з меж: «Скасувати» — назад у документ.
                        onCancel = { if (session.purpose is Purpose.Fix) session.leaveScan() else session.screen = Screen.Review(index) },
                        onDone = { quad ->
                            session.update(page.id) { it.copy(quad = quad) }
                            session.screen = Screen.Review(index)
                        },
                    )
                }
            }

            is Screen.Viewer -> {
                val file = File(target.path)
                ViewerScreen(
                    file = file,
                    onBack = {
                        if (!target.external) session.screen = Screen.List
                        else session.returnTo?.let { session.screen = it } ?: onExit()
                    },
                    onShare = { Docs.share(context, file) },
                    onPrint = { print(file) },
                    onRename = { title ->
                        OcrIndex.forget(file) // текст за вмістом — новий шлях підхопить зроблене
                        val renamed = Docs.rename(file, title)
                        if (renamed == null) {
                            OcrIndex.open(context, file)
                            Toast.makeText(context, "Така назва вже є або вона порожня", Toast.LENGTH_SHORT).show()
                        } else {
                            version++
                            session.screen = target.copy(path = renamed.path)
                        }
                    },
                    onPages = { edit(file.path, target.external) },
                    onCrop = { page -> edit(file.path, target.external, crop = page) },
                    onKeep = if (!target.external) null else ({
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { Docs.keep(context, file) } }
                                .onSuccess {
                                    OcrIndex.forget(file) // копія має той самий вміст: її текст — з кешу
                                    version++
                                    session.screen = Screen.Viewer(it.path)
                                    Toast.makeText(context, "Збережено до сканів", Toast.LENGTH_SHORT).show()
                                }
                                .onFailure { Toast.makeText(context, "Не вдалося зберегти", Toast.LENGTH_SHORT).show() }
                        }
                    }),
                )
            }

            is Screen.Pages -> {
                // Зміни могли загубитись (Android вивантажив застосунок) — тоді з файлу.
                LaunchedEffect(target.path) { if (!saving) session.openEdit(target.path, target.external) }
                PagesScreen(
                    edit = session.edit?.takeIf { it.path == target.path },
                    saving = saving,
                    actions = PageActions(
                        onCrop = { page -> scope.launch { if (!session.fix(page.id, direct = false)) Toast.makeText(context, "Не вдалося відкрити сторінку", Toast.LENGTH_SHORT).show() } },
                        onAutoFix = { ids ->
                            session.autoFix(ids) { failed ->
                                if (failed > 0) Toast.makeText(context, "Не вдалося виправити сторінок: $failed", Toast.LENGTH_LONG).show()
                            }
                        },
                        onReplace = { session.shootFor(Purpose.Replace(it.id)) },
                        onInsert = { session.shootFor(Purpose.Insert(it)) },
                    ),
                    onClose = {
                        session.closeEdit()
                        session.screen = Screen.Viewer(target.path, target.external)
                    },
                    onSave = ::saveEdit,
                )
            }
        }
    }
}
