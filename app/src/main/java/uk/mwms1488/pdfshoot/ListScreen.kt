package uk.mwms1488.pdfshoot

import android.graphics.Bitmap
import android.text.format.DateUtils
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.RadioButton
import androidx.activity.compose.BackHandler
import androidx.compose.ui.semantics.Role
import java.io.File
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListScreen(
    docs: List<Doc>?,
    saving: Boolean,
    onScan: () -> Unit,
    appVersion: String,
    onShareApk: () -> Unit,
    onShareLink: () -> Unit,
    onCheckUpdate: () -> Unit,
    onOpen: (Doc) -> Unit,
    onShare: (List<Doc>) -> Unit,
    onPrint: (Doc) -> Unit,
    onRename: (Doc, String) -> Unit,
    onDelete: (List<Doc>) -> Unit,
    onArchive: (List<Doc>, title: String, format: ArchiveFormat, send: Boolean) -> Unit,
) {
    var renaming by remember { mutableStateOf<Doc?>(null) }
    var deleting by remember { mutableStateOf<List<Doc>>(emptyList()) }
    var archiving by remember { mutableStateOf<List<Doc>>(emptyList()) }
    // Вибрані документи (шляхи). Вибір починається довгим дотиком або з меню.
    var picked by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selecting by remember { mutableStateOf(false) }
    val chosen = docs.orEmpty().filter { it.file.path in picked }
    fun endSelection() {
        selecting = false
        picked = emptySet()
    }
    fun toggle(doc: Doc) {
        picked = if (doc.file.path in picked) picked - doc.file.path else picked + doc.file.path
        selecting = picked.isNotEmpty()
    }
    BackHandler(enabled = selecting) { endSelection() }
    var appMenu by remember { mutableStateOf(false) }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            if (selecting) TopAppBar(
                title = { Text(if (chosen.isEmpty()) "Виберіть" else "Вибрано: ${chosen.size}", maxLines = 1) },
                navigationIcon = {
                    IconButton(onClick = ::endSelection) { Icon(painterResource(R.drawable.ic_close), contentDescription = "Скасувати вибір") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                actions = {
                    IconButton(onClick = {
                        picked = if (chosen.size == docs.orEmpty().size) emptySet() else docs.orEmpty().map { it.file.path }.toSet()
                    }) { Icon(painterResource(R.drawable.ic_select_all), contentDescription = "Вибрати всі") }
                    IconButton(enabled = chosen.isNotEmpty(), onClick = { onShare(chosen) }) {
                        Icon(painterResource(R.drawable.ic_share), contentDescription = "Поширити вибрані")
                    }
                    IconButton(enabled = chosen.isNotEmpty(), onClick = { archiving = chosen }) {
                        Icon(painterResource(R.drawable.ic_archive), contentDescription = "В архів")
                    }
                    IconButton(enabled = chosen.isNotEmpty(), onClick = { deleting = chosen }) {
                        Icon(painterResource(R.drawable.ic_delete), contentDescription = "Видалити вибрані")
                    }
                },
            ) else TopAppBar(
                title = { Text("Скани") },
                scrollBehavior = scrollBehavior,
                actions = {
                    IconButton(onClick = { appMenu = true }) {
                        Icon(painterResource(R.drawable.ic_more), contentDescription = "Меню")
                    }
                    DropdownMenu(expanded = appMenu, onDismissRequest = { appMenu = false }) {
                        if (!docs.isNullOrEmpty()) DropdownMenuItem(
                            text = { Text("Вибрати кілька") },
                            leadingIcon = { Icon(painterResource(R.drawable.ic_select_all), contentDescription = null) },
                            onClick = { appMenu = false; selecting = true },
                        )
                        DropdownMenuItem(
                            text = { Text("Поділитися застосунком (APK)") },
                            leadingIcon = { Icon(painterResource(R.drawable.ic_share), contentDescription = null) },
                            onClick = { appMenu = false; onShareApk() },
                        )
                        DropdownMenuItem(
                            text = { Text("Поділитися посиланням") },
                            leadingIcon = { Icon(painterResource(R.drawable.ic_link), contentDescription = null) },
                            onClick = { appMenu = false; onShareLink() },
                        )
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text("Перевірити оновлення")
                                    Text(
                                        "Версія $appVersion",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            leadingIcon = { Icon(painterResource(R.drawable.ic_update), contentDescription = null) },
                            onClick = { appMenu = false; onCheckUpdate() },
                        )
                    }
                },
            )
        },
        floatingActionButton = {
            // На порожньому екрані кнопка вже є посередині — другу не показуємо.
            if (!docs.isNullOrEmpty() && !selecting) {
                ExtendedFloatingActionButton(
                    onClick = onScan,
                    icon = { Icon(painterResource(R.drawable.ic_camera), contentDescription = null) },
                    text = { Text("Сканувати") },
                )
            }
        },
    ) { padding ->
        when {
            docs == null -> Unit // диск читається кілька мілісекунд — не блимаємо індикатором
            docs.isEmpty() -> EmptyState(onScan, Modifier.padding(padding))
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                // Знизу запас, щоб кнопка «Сканувати» не закривала останній рядок.
                contentPadding = PaddingValues(
                    top = padding.calculateTopPadding() + 4.dp,
                    bottom = padding.calculateBottomPadding() + 96.dp,
                ),
            ) {
                items(docs, key = { it.file.path }) { doc ->
                    DocRow(
                        doc = doc,
                        selecting = selecting,
                        selected = doc.file.path in picked,
                        onOpen = { if (selecting) toggle(doc) else onOpen(doc) },
                        onLongPress = { toggle(doc) },
                        onShare = { onShare(listOf(doc)) },
                        onPrint = { onPrint(doc) },
                        onRename = { renaming = doc },
                        onArchive = { archiving = listOf(doc) },
                        onDelete = { deleting = listOf(doc) },
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }

        if (saving) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)), Alignment.Center) {
                Surface(shape = RoundedCornerShape(20.dp), tonalElevation = 6.dp) {
                    Row(Modifier.padding(24.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(28.dp))
                        Spacer(Modifier.width(16.dp))
                        Text("Зачекайте…")
                    }
                }
            }
        }
    }

    renaming?.let { doc ->
        RenameDialog(
            initial = doc.title,
            onDismiss = { renaming = null },
            onConfirm = {
                renaming = null
                onRename(doc, it)
            },
        )
    }

    if (archiving.isNotEmpty()) {
        ArchiveDialog(
            files = archiving.map { it.file },
            onDismiss = { archiving = emptyList() },
            onConfirm = { title, format, send ->
                onArchive(archiving, title, format, send)
                archiving = emptyList()
                endSelection()
            },
        )
    }

    if (deleting.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { deleting = emptyList() },
            title = { Text(if (deleting.size == 1) "Видалити скан?" else "Видалити скани: ${deleting.size}?") },
            text = {
                Text(
                    if (deleting.size == 1) "«${deleting[0].title}» буде видалено назавжди."
                    else deleting.take(5).joinToString("\n") { "• ${it.title}" } +
                        (if (deleting.size > 5) "\n…і ще ${deleting.size - 5}" else "") + "\n\nЇх буде видалено назавжди.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(deleting)
                    deleting = emptyList()
                    endSelection()
                }) { Text("Видалити", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleting = emptyList() }) { Text("Скасувати") } },
        )
    }
}

@Composable
private fun EmptyState(onScan: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            painterResource(R.drawable.ic_camera),
            contentDescription = null,
            modifier = Modifier.size(72.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(20.dp))
        Text("Сканів ще немає", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(
            "Наведіть камеру на документ — краї, перспектива й контраст виправляться самі. " +
                "Кілька сторінок поспіль зберуться в один PDF.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onScan) {
            Icon(painterResource(R.drawable.ic_camera), contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Сканувати документ")
        }
    }
}

/** Назва й формат архіву; далі — надіслати комусь чи зберегти на телефон. */
@Composable
private fun ArchiveDialog(files: List<File>, onDismiss: () -> Unit, onConfirm: (String, ArchiveFormat, send: Boolean) -> Unit) {
    var title by remember { mutableStateOf(Archive.defaultTitle(files)) }
    var format by remember { mutableStateOf(ArchiveFormat.Zip) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (files.size == 1) "В архів" else "В архів: ${pagesLabel(files.size, "файл", "файли", "файлів")}") },
        text = {
            Column {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Назва архіву") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                for (f in ArchiveFormat.available) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                            .selectable(selected = f == format, role = Role.RadioButton) { format = f }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = f == format, onClick = null, modifier = Modifier.padding(horizontal = 8.dp))
                        Column {
                            Text(f.label)
                            Text(f.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = title.isNotBlank(), onClick = { onConfirm(title, format, true) }) { Text("Надіслати") }
        },
        dismissButton = {
            TextButton(enabled = title.isNotBlank(), onClick = { onConfirm(title, format, false) }) { Text("Зберегти на телефон") }
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DocRow(
    doc: Doc,
    selecting: Boolean,
    selected: Boolean,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    onShare: () -> Unit,
    onPrint: () -> Unit,
    onRename: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    // Ключ із часом зміни: після повороту сторінки мініатюра перемальовується.
    val thumbnail by produceState<Bitmap?>(null, doc.file.path, doc.modified) {
        value = withContext(Dispatchers.IO) {
            runCatching { PdfDoc(doc.file).use { it.render(0, 220) } }.getOrNull()
        }
    }

    Row(
        modifier = modifier.fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .combinedClickable(onLongClickLabel = "Вибрати", onLongClick = onLongPress, onClick = onOpen)
            .padding(start = 16.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(width = 56.dp, height = 76.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            thumbnail?.let {
                Image(it.asImageBitmap(), contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Text(doc.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Text(
                "${pagesLabel(doc.pages)} · ${sizeLabel(doc.file.length())}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // Дата окремим рядком: на великому шрифті в один рядок вона обрізалась.
            Text(
                dateLabel(doc.modified),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selecting) {
            Checkbox(checked = selected, onCheckedChange = { onOpen() }, modifier = Modifier.padding(end = 8.dp))
            return@Row
        }
        IconButton(onClick = onShare) { Icon(painterResource(R.drawable.ic_share), contentDescription = "Поширити") }
        Box {
            IconButton(onClick = { menu = true }) { Icon(painterResource(R.drawable.ic_more), contentDescription = "Ще") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Друк") },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_print), contentDescription = null) },
                    onClick = { menu = false; onPrint() },
                )
                DropdownMenuItem(
                    text = { Text("Перейменувати") },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_edit), contentDescription = null) },
                    onClick = { menu = false; onRename() },
                )
                DropdownMenuItem(
                    text = { Text("В архів") },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_archive), contentDescription = null) },
                    onClick = { menu = false; onArchive() },
                )
                DropdownMenuItem(
                    text = { Text("Видалити") },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null) },
                    onClick = { menu = false; onDelete() },
                )
            }
        }
    }
}

@Composable
fun RenameDialog(
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    heading: String = "Назва",
    dismissLabel: String = "Скасувати",
) {
    // Текст одразу виділено: можна просто почати друкувати нову назву.
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(heading) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onConfirm(value.text) }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value.text) }, enabled = value.text.isNotBlank()) { Text("Зберегти") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel) } },
    )
}

private fun pagesLabel(n: Int, one: String = "сторінка", few: String = "сторінки", many: String = "сторінок"): String {
    val word = when {
        n % 100 in 11..14 -> many
        n % 10 == 1 -> one
        n % 10 in 2..4 -> few
        else -> many
    }
    return "$n $word"
}

private fun sizeLabel(bytes: Long): String =
    if (bytes >= 1_000_000) String.format(java.util.Locale.US, "%.1f МБ", bytes / 1_000_000.0)
    else "${(bytes / 1000).coerceAtLeast(1)} КБ"

private fun dateLabel(millis: Long): String =
    if (System.currentTimeMillis() - millis < DateUtils.MINUTE_IN_MILLIS) "щойно"
    else DateUtils.getRelativeTimeSpanString(millis, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
