package uk.mwms1488.pdfshoot

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Що можна зробити зі сторінкою документа. */
class PageActions(
    val onCrop: (EditPage) -> Unit,
    val onAutoFix: (List<Long>) -> Unit,
    val onReplace: (EditPage) -> Unit,
    val onInsert: (at: Int) -> Unit,
)

/**
 * Редагування сторінок збереженого PDF: повернути, обрізати, виправити, перезняти, додати, видалити,
 * переставити. Файл не змінюється, доки не натиснуто «Зберегти».
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PagesScreen(edit: EditState?, saving: Boolean, actions: PageActions, onClose: () -> Unit, onSave: () -> Unit) {
    var confirmDiscard by remember { mutableStateOf(false) }
    val changed = edit?.changed == true
    val close = { if (changed) confirmDiscard = true else onClose() }
    BackHandler(onBack = close)

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Скасувати зміни?") },
            text = { Text("Зміни в сторінках не буде збережено.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    onClose()
                }) { Text("Не зберігати") }
            },
            dismissButton = {
                TextButton(enabled = edit?.busy != true, onClick = {
                    confirmDiscard = false
                    onSave()
                }) { Text("Зберегти") }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Сторінки") },
                navigationIcon = {
                    IconButton(onClick = close) { Icon(painterResource(R.drawable.ic_close), contentDescription = "Закрити") }
                },
                actions = {
                    TextButton(onClick = onSave, enabled = changed && !saving && edit?.busy == false) {
                        Text(if (saving) "Зберігаю…" else "Зберегти")
                    }
                },
            )
        },
    ) { padding ->
        if (edit == null || saving) {
            Box(Modifier.fillMaxSize().padding(padding), Alignment.Center) { CircularProgressIndicator() }
            return@Scaffold
        }
        val pdf = remember(edit) { runCatching { PdfDoc(File(edit.path)) }.getOrNull() }
        DisposableEffect(pdf) { onDispose { pdf?.close() } }
        val pages = edit.pages

        LazyVerticalGrid(
            columns = GridCells.Adaptive(150.dp),
            state = rememberLazyGridState(),
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "head", span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    Text(
                        "Торкніться сторінки: обрізати, виправити, перезняти, перемістити чи видалити. " +
                            "Зміни запишуться у файл після «Зберегти».",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HeadButton(R.drawable.ic_auto, if (pages.size > 1) "Виправити всі" else "Виправити", !edit.busy) {
                            actions.onAutoFix(pages.map { it.id })
                        }
                        if (pages.size > 1) {
                            HeadButton(R.drawable.ic_rotate_left, "Усі вліво") { for (i in pages.indices) pages[i] = pages[i].copy(turn = pages[i].turn - 90) }
                            HeadButton(R.drawable.ic_rotate, "Усі вправо") { for (i in pages.indices) pages[i] = pages[i].copy(turn = pages[i].turn + 90) }
                        }
                    }
                }
            }
            itemsIndexed(pages, key = { _, page -> page.id }) { index, page ->
                PageTile(
                    pdf = pdf,
                    page = page,
                    index = index,
                    count = pages.size,
                    edit = edit,
                    actions = actions,
                    modifier = Modifier.animateItem(),
                )
            }
            item(key = "add") {
                Surface(
                    onClick = { actions.onInsert(pages.size) },
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth().aspectRatio(1f),
                ) {
                    Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                        Icon(painterResource(R.drawable.ic_add), null, Modifier.size(36.dp))
                        Spacer(Modifier.height(6.dp))
                        Text("Додати сторінки", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

@Composable
private fun HeadButton(icon: Int, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled) {
        Icon(painterResource(icon), null, Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(label)
    }
}

@Composable
private fun PageTile(pdf: PdfDoc?, page: EditPage, index: Int, count: Int, edit: EditState, actions: PageActions, modifier: Modifier) {
    val renderWidth = with(LocalDensity.current) { 220.dp.toPx() }.roundToInt()
    val bitmap by produceState<Bitmap?>(null, pdf, page.origin, page.image) {
        value = withContext(Dispatchers.IO) {
            runCatching { if (page.image != null) decodeScaled(page.image.path, renderWidth) else pdf?.render(page.origin!!, renderWidth) }.getOrNull()
        }
    }
    val angle by animateFloatAsState(page.turn.toFloat(), label = "turn")
    val changed = page.origin == null || page.turn % 360 != 0
    val accent = MaterialTheme.colorScheme.primary
    var menu by remember { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(14.dp),
        tonalElevation = 1.dp,
        modifier = if (changed) modifier.border(2.dp, accent, RoundedCornerShape(14.dp)) else modifier,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .clickable(enabled = !page.busy) { menu = true }
                    .padding(10.dp),
                contentAlignment = Alignment.Center,
            ) {
                val ratio = bitmap?.let { it.width.toFloat() / it.height } ?: page.origin?.let { pdf?.ratios?.getOrNull(it) } ?: 0.707f
                // Сторінка вписана в квадрат так, щоб не вилазила за нього в жодному положенні повороту.
                val sideways = ((angle / 90f).roundToInt() % 2) != 0
                val fit = if (sideways) min(1f, 1f / maxOf(ratio, 1f / ratio)) else 1f
                Box(
                    Modifier.fillMaxSize().graphicsLayer {
                        rotationZ = angle
                        scaleX = fit
                        scaleY = fit
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.aspectRatio(ratio).background(Color.White)) {
                        bitmap?.let {
                            Image(it.asImageBitmap(), "Сторінка ${index + 1}", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                        }
                    }
                }
                if (page.busy) CircularProgressIndicator()
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    @Composable
                    fun item(icon: Int, label: String, enabled: Boolean = true, action: () -> Unit) = DropdownMenuItem(
                        text = { Text(label) },
                        leadingIcon = { Icon(painterResource(icon), null) },
                        enabled = enabled,
                        onClick = { menu = false; action() },
                    )
                    item(R.drawable.ic_crop, "Обрізати") { actions.onCrop(page) }
                    item(R.drawable.ic_auto, "Виправити: рівні лінії, без плям") { actions.onAutoFix(listOf(page.id)) }
                    item(R.drawable.ic_camera, "Перезняти") { actions.onReplace(page) }
                    HorizontalDivider()
                    item(R.drawable.ic_add, "Додати сторінку перед") { actions.onInsert(index) }
                    item(R.drawable.ic_add, "Додати сторінку після") { actions.onInsert(index + 1) }
                    if (count > 1) {
                        HorizontalDivider()
                        item(R.drawable.ic_up, "Перемістити раніше", index > 0) { edit.move(page.id, -1) }
                        item(R.drawable.ic_down, "Перемістити далі", index < count - 1) { edit.move(page.id, 1) }
                        item(R.drawable.ic_delete, "Видалити сторінку") { edit.pages.removeAll { it.id == page.id } }
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { edit.change(page.id) { it.copy(turn = it.turn - 90) } }) {
                    Icon(painterResource(R.drawable.ic_rotate_left), contentDescription = "Повернути вліво")
                }
                Text(
                    "${index + 1}",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (changed) accent else MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                IconButton(onClick = { edit.change(page.id) { it.copy(turn = it.turn + 90) } }) {
                    Icon(painterResource(R.drawable.ic_rotate), contentDescription = "Повернути вправо")
                }
            }
        }
    }
}
