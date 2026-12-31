package uk.mwms1488.pdfshoot

import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import kotlin.math.exp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_ZOOM = 5f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewerScreen(
    file: File,
    onBack: () -> Unit,
    onShare: () -> Unit,
    onPrint: () -> Unit,
    onRename: (String) -> Unit,
    onPages: () -> Unit,          // редагувати сторінки: повернути, замінити, додати, видалити
    onCrop: (page: Int) -> Unit,  // обрізати сторінку, яку зараз видно
    onKeep: (() -> Unit)? = null, // PDF з іншої програми: «Зберегти до сканів»
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val pdf = remember(file) { runCatching { PdfDoc(file) }.getOrNull() }
    DisposableEffect(pdf) { onDispose { pdf?.close() } }

    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    if (renaming) {
        RenameDialog(
            initial = file.nameWithoutExtension,
            onDismiss = { renaming = false },
            onConfirm = { renaming = false; onRename(it) },
        )
    }

    // Масштаб і зсув перегляду: тут, а не в області сторінок, бо перехід до збігу пошуку їх скидає.
    var scale by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }

    // Пошук: текст розпізнається з відкриття документа й далі у фоні (див. OcrIndex), тож до першого
    // запиту він зазвичай уже готовий.
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val ocr by remember(file) { OcrIndex.state(file) }.collectAsState()
    val ocrPages = ocr.pages
    val ocrStatus = ocr.status
    DisposableEffect(file, pdf) {
        if (pdf != null) OcrIndex.open(context, file)
        onDispose { OcrIndex.close(file) }
    }
    var hits by remember(pdf) { mutableStateOf<List<Hit>>(emptyList()) }
    var current by remember(pdf) { mutableIntStateOf(-1) }
    var jump by remember { mutableIntStateOf(0) } // кожне +1 — показати збіг [current]
    fun closeSearch() {
        searching = false
        query = "" // наступний пошук — з порожнього поля, а не з курсором перед старим запитом
    }
    BackHandler(enabled = searching) { closeSearch() }

    fun step(delta: Int) {
        if (hits.isEmpty()) return
        current = Math.floorMod((if (current < 0) 0 else current + delta), hits.size)
        jump++
    }

    // Не вдалося (не було інтернету для словників) — пошук пробує ще раз.
    LaunchedEffect(searching) { if (searching && pdf != null && ocr.failed) OcrIndex.open(context, file) }

    val listState = rememberLazyListState()
    // «Поточна» сторінка — та, що перетинає середину екрана: її показує лічильник.
    val currentPage by remember {
        derivedStateOf {
            val layout = listState.layoutInfo
            val middle = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
            layout.visibleItemsInfo.firstOrNull { it.offset <= middle && it.offset + it.size >= middle }?.index
                ?: listState.firstVisibleItemIndex
        }
    }

    // Спершу розпізнається сторінка, яку зараз видно, і ті, що за нею.
    LaunchedEffect(currentPage) { OcrIndex.focusPage(file, currentPage) }

    var lastQuery by remember { mutableStateOf("") }
    LaunchedEffect(query, ocrPages, searching) {
        if (!searching) { hits = emptyList(); current = -1; return@LaunchedEffect }
        delay(200) // ще друкують
        val found = withContext(Dispatchers.Default) { Ocr.search(ocrPages, query) }
        val newQuery = query != lastQuery
        lastQuery = query
        hits = found
        if (found.isEmpty()) {
            current = -1
        } else if (newQuery || current !in found.indices) {
            // Перший збіг — з поточної сторінки й далі, а не з початку документа.
            current = found.indexOfFirst { it.page >= currentPage }.takeIf { it >= 0 } ?: 0
            jump++
        }
    }

    Scaffold(
        topBar = {
            if (searching) TopAppBar(
                title = { SearchField(query, { query = it }, onSearch = { step(1) }) },
                navigationIcon = {
                    IconButton(onClick = ::closeSearch) { Icon(painterResource(R.drawable.ic_back), contentDescription = "Закрити пошук") }
                },
                actions = {
                    if (hits.isNotEmpty()) {
                        Text("${current + 1} / ${hits.size}", style = MaterialTheme.typography.labelLarge)
                    }
                    IconButton(enabled = hits.size > 1, onClick = { step(-1) }) {
                        Icon(painterResource(R.drawable.ic_up), contentDescription = "Попередній збіг")
                    }
                    IconButton(enabled = hits.size > 1, onClick = { step(1) }) {
                        Icon(painterResource(R.drawable.ic_down), contentDescription = "Наступний збіг")
                    }
                },
            ) else TopAppBar(
                title = {
                    // Дотик до назви — перейменувати, не виходячи з документа.
                    Text(
                        file.nameWithoutExtension,
                        Modifier.clickable(onClickLabel = "Перейменувати") { renaming = true },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_back), contentDescription = "Назад") }
                },
                actions = {
                    IconButton(enabled = pdf != null, onClick = { searching = true }) {
                        Icon(painterResource(R.drawable.ic_search), contentDescription = "Пошук тексту")
                    }
                    if (onKeep != null) {
                        IconButton(enabled = pdf != null, onClick = onKeep) {
                            Icon(painterResource(R.drawable.ic_save), contentDescription = "Зберегти до сканів")
                        }
                    }
                    IconButton(onClick = onShare) {
                        Icon(painterResource(R.drawable.ic_share), contentDescription = "Поширити")
                    }
                    Box {
                        IconButton(onClick = { menu = true }) {
                            Icon(painterResource(R.drawable.ic_more), contentDescription = "Ще")
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            @Composable
                            fun item(icon: Int, label: String, enabled: Boolean = true, action: () -> Unit) = DropdownMenuItem(
                                text = { Text(label) },
                                leadingIcon = { Icon(painterResource(icon), contentDescription = null) },
                                enabled = enabled,
                                onClick = { menu = false; action() },
                            )
                            item(R.drawable.ic_edit, "Перейменувати") { renaming = true }
                            item(R.drawable.ic_crop, if (pdf?.pageCount == 1) "Обрізати" else "Обрізати цю сторінку", pdf != null) { onCrop(currentPage) }
                            item(R.drawable.ic_pages, "Редагувати сторінки", pdf != null, onPages)
                            item(R.drawable.ic_print, "Друк", pdf != null, onPrint)
                        }
                    }
                },
            )
        },
    ) { padding ->
        BoxWithConstraints(
            Modifier.fillMaxSize()
                .padding(top = padding.calculateTopPadding())
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .clipToBounds(),
        ) {
            if (pdf == null) {
                Text("Не вдалося відкрити файл", Modifier.align(Alignment.Center))
                return@BoxWithConstraints
            }

            val widthPx = constraints.maxWidth.toFloat()
            val heightPx = constraints.maxHeight.toFloat()
            // Рендеримо з запасом, щоб текст лишався чітким при збільшенні, але без зайвої пам'яті.
            val renderWidth = (constraints.maxWidth * 2).coerceIn(600, 2200)

            /**
             * Масштаб у [zoom] разів навколо точки екрана [focus] плюс зсув [pan]. Вертикальне, що
             * виходить за межі збільшеного кадру, гортає список: так збільшене читається донизу.
             */
            fun transform(zoom: Float, pan: Offset, focus: Offset) {
                val old = scale
                val new = (old * zoom).coerceIn(1f, MAX_ZOOM)
                val k = new / old
                val cx = widthPx / 2
                val cy = heightPx / 2
                var tx = focus.x - cx - (focus.x - cx - offsetX) * k + pan.x
                var ty = focus.y - cy - (focus.y - cy - offsetY) * k + pan.y
                scale = new
                val maxX = widthPx * (new - 1f) / 2f
                val maxY = heightPx * (new - 1f) / 2f
                tx = tx.coerceIn(-maxX, maxX)
                val over = ty - ty.coerceIn(-maxY, maxY)
                if (over != 0f) ty += listState.dispatchRawDelta(-over / new) * new
                offsetX = tx
                offsetY = ty.coerceIn(-maxY, maxY)
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize()
                    .pointerInput(Unit) { zoomGestures(::transform, { scale }) }
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offsetX
                        translationY = offsetY
                    },
                contentPadding = PaddingValues(top = 8.dp, bottom = padding.calculateBottomPadding() + 56.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(pdf.pageCount, key = { it }) { index ->
                    PageImage(pdf, index, renderWidth)
                }
            }

            // Збільшене — чітке: після жесту видиме перемальовується з PDF у точному масштабі, а не
            // розтягується з екранної копії. Під час жесту видно розтягнуту копію (це миттєво).
            var sharp by remember(pdf) { mutableStateOf<Sharp?>(null) }
            val w = constraints.maxWidth
            val h = constraints.maxHeight
            LaunchedEffect(pdf, w, h) {
                snapshotFlow { ViewKey(scale, offsetX, offsetY, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset) }
                    .collectLatest { key ->
                        if (key.scale <= 1.01f) {
                            sharp = null
                            return@collectLatest
                        }
                        delay(120) // жест ще триває — чекаємо, доки рука зупиниться
                        val layout = listState.layoutInfo
                        val items = layout.visibleItemsInfo.map { Triple(it.index, (it.offset - layout.viewportStartOffset).toFloat(), it.size) }
                        val bitmap = withContext(Dispatchers.IO) {
                            runCatching { renderSharp(pdf, items, key, w, h) }.getOrNull()
                        }
                        if (bitmap != null) sharp = Sharp(bitmap, key)
                    }
            }
            Canvas(Modifier.fillMaxSize()) {
                val s = sharp ?: return@Canvas
                val now = ViewKey(scale, offsetX, offsetY, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
                if (s.key == now) drawImage(s.bitmap.asImageBitmap())
            }

            // Підсвічування збігів поверх сторінок — у тих самих координатах, що й масштабований список.
            if (searching && hits.isNotEmpty()) {
                val byPage = remember(hits) { hits.withIndex().groupBy { it.value.page } }
                val mark = Color(0x66FFD600)
                val markCurrent = Color(0x88FF6D00)
                Canvas(Modifier.fillMaxSize()) {
                    val layout = listState.layoutInfo
                    val cx = size.width / 2
                    val cy = size.height / 2
                    val pad = 2.dp.toPx()
                    for (item in layout.visibleItemsInfo) {
                        val top = (item.offset - layout.viewportStartOffset).toFloat()
                        for ((i, hit) in byPage[item.index].orEmpty()) {
                            for (b in hit.boxes) {
                                val l = (b.left * size.width - cx) * scale + cx + offsetX - pad
                                val r = (b.right * size.width - cx) * scale + cx + offsetX + pad
                                val t = (top + b.top * item.size - cy) * scale + cy + offsetY - pad
                                val bt = (top + b.bottom * item.size - cy) * scale + cy + offsetY + pad
                                drawRect(if (i == current) markCurrent else mark, Offset(l, t), Size(r - l, bt - t))
                                if (i == current) drawRect(Color(0xFFFF6D00), Offset(l, t), Size(r - l, bt - t), style = Stroke(2.dp.toPx()))
                            }
                        }
                    }
                }
            }

            // Перехід до збігу: звичайний масштаб, збіг — на третині висоти екрана.
            LaunchedEffect(jump) {
                val hit = hits.getOrNull(current) ?: return@LaunchedEffect
                scale = 1f
                offsetX = 0f
                offsetY = 0f
                val pageHeight = widthPx / pdf.ratios[hit.page]
                val y = hit.boxes.minOf { it.top } * pageHeight
                listState.animateScrollToItem(hit.page, (y - heightPx / 3).toInt().coerceAtLeast(0))
            }

            val status = when {
                !searching -> null
                ocrStatus != null -> ocrStatus
                query.isNotBlank() && hits.isEmpty() && ocrPages.isNotEmpty() -> "Нічого не знайдено"
                else -> null
            }
            if (status != null) {
                Surface(
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp, start = 16.dp, end = 16.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.9f),
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                        Text(status, style = MaterialTheme.typography.labelLarge)
                        if (ocrStatus != null && status == ocrStatus && !status.startsWith("Не вдалося")) {
                            LinearProgressIndicator(
                                progress = { ocr.progress },
                                modifier = Modifier.padding(top = 6.dp).width(220.dp),
                            )
                        }
                    }
                }
            }

            if (pdf.pageCount > 1) {
                Surface(
                    modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 12.dp),
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.85f),
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                ) {
                    Text(
                        "${currentPage + 1} / ${pdf.pageCount}",
                        Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

/**
 * Жести перегляду. Обробляються раніше за прокрутку списку (прохід Initial), тож вона їх не перехоплює:
 * - два пальці — масштаб навколо точки між ними й зсув;
 * - подвійний дотик — збільшити в точці дотику або повернутись до звичайного розміру;
 * - подвійний дотик з утриманням і рухом вниз/вгору — плавно збільшити/зменшити одним пальцем;
 * - один палець при збільшенні — рух збільшеної сторінки; без збільшення — звичайна прокрутка списку.
 */
private suspend fun PointerInputScope.zoomGestures(
    transform: (zoom: Float, pan: Offset, focus: Offset) -> Unit,
    scale: () -> Float,
) {
    var lastTapUp = 0L
    var lastTapAt = Offset.Zero
    val slop = viewConfiguration.touchSlop
    val doubleTapTimeout = viewConfiguration.doubleTapTimeoutMillis
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val secondTap = down.uptimeMillis - lastTapUp < doubleTapTimeout && (down.position - lastTapAt).getDistance() < slop * 4
        var multi = false
        var dragZoom = false
        var dragging = false
        var travel = 0f
        var upTime = down.uptimeMillis
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val pressed = event.changes.filter { it.pressed }
            if (pressed.isEmpty()) {
                upTime = event.changes.maxOf { it.uptimeMillis }
                break
            }
            if (pressed.size >= 2) {
                multi = true
                val zoom = event.calculateZoom()
                val pan = event.calculatePan()
                transform(zoom, pan, event.calculateCentroid(useCurrent = true))
                event.changes.forEach { it.consume() }
                continue
            }
            if (multi) { // після щипка лишився один палець — жест скінчився, нічого не робимо
                event.changes.forEach { it.consume() }
                continue
            }
            val change = pressed.first()
            val delta = change.position - change.previousPosition
            travel += delta.getDistance()
            when {
                secondTap -> if (dragZoom || travel > slop) {
                    dragZoom = true
                    // Вниз — більше, вгору — менше; центр — там, де був подвійний дотик.
                    transform(exp(delta.y * 0.006f), Offset.Zero, down.position)
                    change.consume()
                }
                scale() > 1.01f -> if (dragging || travel > slop) {
                    dragging = true
                    transform(1f, delta, change.position)
                    change.consume()
                }
            }
        }
        when {
            secondTap && !dragZoom && !multi -> {
                if (scale() > 1.01f) transform(1f / scale(), Offset.Zero, down.position)
                else transform(2.5f, Offset.Zero, down.position)
                lastTapUp = 0L
            }
            !multi && travel < slop -> {
                lastTapUp = upTime
                lastTapAt = down.position
            }
            else -> lastTapUp = 0L
        }
    }
}

private data class ViewKey(val scale: Float, val x: Float, val y: Float, val first: Int, val firstOffset: Int)

private class Sharp(val bitmap: Bitmap, val key: ViewKey)

/**
 * Видима частина збільшених сторінок у бітмапі розміром з екран. [items] — сторінки списку:
 * номер, верх у координатах списку, висота. Масштаб — навколо центру, як у graphicsLayer.
 */
private fun renderSharp(pdf: PdfDoc, items: List<Triple<Int, Float, Int>>, key: ViewKey, w: Int, h: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bitmap)
    val white = android.graphics.Paint().apply { color = android.graphics.Color.WHITE }
    val cx = w / 2f
    val cy = h / 2f
    for ((index, top, size) in items) {
        val l = (0f - cx) * key.scale + cx + key.x
        val r = (w - cx) * key.scale + cx + key.x
        val t = (top - cy) * key.scale + cy + key.y
        val b = (top + size - cy) * key.scale + cy + key.y
        val clip = android.graphics.Rect(
            maxOf(0, kotlin.math.floor(l).toInt()), maxOf(0, kotlin.math.floor(t).toInt()),
            minOf(w, kotlin.math.ceil(r).toInt()), minOf(h, kotlin.math.ceil(b).toInt()),
        )
        if (clip.isEmpty) continue
        canvas.drawRect(clip, white)
        pdf.renderRegion(index, bitmap, clip, l, t, r - l, b - t)
    }
    return bitmap
}

/** Поле пошуку в заголовку: одразу з клавіатурою, «Пошук» на клавіатурі — до наступного збігу. */
@Composable
private fun SearchField(value: String, onChange: (String) -> Unit, onSearch: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val style = MaterialTheme.typography.titleMedium.copy(color = MaterialTheme.colorScheme.onSurface)
    Box(contentAlignment = Alignment.CenterStart) {
        if (value.isEmpty()) {
            Text("Пошук у документі", style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        BasicTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            singleLine = true,
            textStyle = style,
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearch() }),
        )
    }
}

@Composable
private fun PageImage(pdf: PdfDoc, index: Int, renderWidth: Int) {
    val bitmap by produceState<Bitmap?>(null, pdf, index, renderWidth) {
        value = withContext(Dispatchers.IO) { runCatching { pdf.render(index, renderWidth) }.getOrNull() }
    }
    // Місце під сторінку займаємо одразу за її пропорцією: список не стрибає, коли домальовується знімок.
    Box(Modifier.fillMaxWidth().aspectRatio(pdf.ratios[index]).background(Color.White)) {
        bitmap?.let {
            Image(it.asImageBitmap(), contentDescription = "Сторінка ${index + 1}", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        }
    }
}
