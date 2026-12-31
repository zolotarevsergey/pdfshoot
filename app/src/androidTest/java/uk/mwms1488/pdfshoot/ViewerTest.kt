package uk.mwms1488.pdfshoot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTextReplacement
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Жести перегляду й поворот сторінок — справжніми дотиками (два пальці теж). Знімки екрана після
 * кожного кроку — у /sdcard/Android/data/uk.mwms1488.pdfshoot.debug/files/ui.
 */
@RunWith(AndroidJUnit4::class)
class ViewerTest {
    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val out = File(context.getExternalFilesDir(null), "ui").apply { mkdirs() }

    private fun pdf(name: String): File {
        val pages = (1..3).map { n ->
            val bitmap = Bitmap.createBitmap(1240, 1754, Bitmap.Config.ARGB_8888)
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 30f }
                for (i in 0 until 40) drawText("Сторінка $n, рядок $i: дрібний текст для перевірки чіткості.", 60f, 120f + i * 38, p)
                p.textSize = 160f
                drawText("$n", 560f, 1650f, p)
            }
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()
        }
        return File(out, "$name.pdf").apply { delete(); PdfWriter.write(pages, this) }
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        Thread.sleep(400) // чіткий рендер після жесту
        compose.waitForIdle()
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(out, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun pinchDoubleTapAndOneFingerZoom() {
        val file = pdf("viewer")
        compose.setContent { ViewerScreen(file, onBack = {}, onShare = {}, onPrint = {}, onRename = {}, onPages = {}, onCrop = {}) }
        shot("0-start")
        compose.onRoot().performTouchInput {
            pinch(center - Offset(40f, 0f), center - Offset(300f, 0f), center + Offset(40f, 0f), center + Offset(300f, 0f), 400)
        }
        shot("1-pinch-out")
        compose.onRoot().performTouchInput {
            pinch(center - Offset(300f, 0f), center - Offset(30f, 0f), center + Offset(300f, 0f), center + Offset(30f, 0f), 400)
        }
        shot("2-pinch-in")
        compose.onRoot().performTouchInput { doubleClick(Offset(width * 0.25f, height * 0.3f)) }
        shot("3-double-tap")
        compose.onRoot().performTouchInput { doubleClick(Offset(width * 0.25f, height * 0.3f)) }
        shot("4-double-tap-back")
        // Подвійний дотик з утриманням: другий дотик тягнемо вниз — збільшення одним пальцем.
        compose.onRoot().performTouchInput {
            val p = Offset(width * 0.5f, height * 0.4f)
            down(p); up()
            advanceEventTime(80)
            down(p)
            repeat(20) { moveBy(Offset(0f, 20f)); advanceEventTime(16) }
            up()
        }
        shot("5-one-finger-zoom")
    }

    @Test
    fun rotateOnePageAndSave() {
        val file = pdf("rotate")
        var saved = false
        val edit = EditState(file.path, external = false, count = 3)
        compose.setContent {
            PagesScreen(edit, saving = false, PageActions({}, {}, {}, {}), onClose = {}, onSave = {
                PdfEdit.write(context, file, edit.pages, file)
                saved = true
            })
        }
        compose.waitForIdle()
        Thread.sleep(500)
        compose.onAllNodesWithContentDescription("Повернути вправо")[1].performClick()
        compose.onAllNodesWithContentDescription("Повернути вліво")[2].performClick()
        compose.onAllNodesWithContentDescription("Повернути вліво")[2].performClick()
        shot("6-pages")
        compose.onNodeWithText("Зберегти").performClick()
        compose.waitUntil(5000) { saved }
        assertTrue(saved)
        assertEquals(listOf(0, 90, 180), PdfWriter.rotations(file))
    }

    @Test
    fun moveAndDeletePages() {
        val file = pdf("order")
        val second = PdfWriter.image(file, 1)!!
        val third = PdfWriter.image(file, 2)!!
        val edit = EditState(file.path, external = false, count = 3)
        compose.setContent {
            PagesScreen(edit, saving = false, PageActions({}, {}, {}, {}), onClose = {}, onSave = { PdfEdit.write(context, file, edit.pages, file) })
        }
        compose.waitUntil(5000) { compose.onAllNodesWithContentDescription("Сторінка 3").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Сторінка 3").performClick()
        shot("7-page-menu")
        compose.onNodeWithText("Перемістити раніше").performClick()
        compose.waitForIdle()
        assertEquals(listOf(0, 2, 1), edit.pages.map { it.origin })
        compose.onNodeWithContentDescription("Сторінка 1").performClick()
        compose.onNodeWithText("Видалити сторінку").performClick()
        shot("8-deleted")
        compose.onNodeWithText("Зберегти").performClick()
        compose.waitForIdle()
        assertEquals(2, PdfWriter.rotations(file)!!.size)
        assertTrue(third.contentEquals(PdfWriter.image(file, 0)))
        assertTrue(second.contentEquals(PdfWriter.image(file, 1)))
    }

    @Test
    fun renameInViewer() {
        val file = pdf("name")
        var title: String? = null
        compose.setContent { ViewerScreen(file, onBack = {}, onShare = {}, onPrint = {}, onRename = { title = it }, onPages = {}, onCrop = {}) }
        compose.onNodeWithText("name").performClick()
        compose.onNodeWithText("Зберегти").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextReplacement("Акт №5")
        compose.onNodeWithText("Зберегти").performClick()
        compose.waitForIdle()
        assertEquals("Акт №5", title)
    }

    @Test
    fun selectSeveralDocuments() {
        val docs = listOf("a", "b", "c").map { Doc(pdf(it), 3, System.currentTimeMillis()) }
        var shared: List<Doc> = emptyList()
        var archived: Triple<Int, ArchiveFormat, Boolean>? = null
        var deleted: List<Doc> = emptyList()
        compose.setContent {
            ListScreen(
                docs = docs, saving = false, onScan = {}, appVersion = "1", onShareApk = {}, onShareLink = {}, onCheckUpdate = {}, onOpen = {},
                onShare = { shared = it }, onPrint = {}, onRename = { _, _ -> }, onDelete = { deleted = it },
                onArchive = { list, _, format, send -> archived = Triple(list.size, format, send) },
            )
        }
        compose.onNodeWithText("a").performTouchInput { longClick() }
        compose.onNodeWithText("c").performClick()
        compose.onNodeWithText("Вибрано: 2").assertIsDisplayed()
        shot("9-selection")
        compose.onNodeWithContentDescription("Поширити вибрані").performClick()
        assertEquals(listOf("a", "c"), shared.map { it.title })
        compose.onNodeWithContentDescription("В архів").performClick()
        compose.onNodeWithText("7Z").performClick()
        shot("10-archive")
        compose.onNodeWithText("Надіслати").performClick()
        assertEquals(Triple(2, ArchiveFormat.SevenZ, true), archived)
        // Після архіву вибір скинуто; знову — всі, і видалити.
        compose.onNodeWithText("b").performTouchInput { longClick() }
        compose.onNodeWithContentDescription("Вибрати всі").performClick()
        compose.onNodeWithContentDescription("Видалити вибрані").performClick()
        shot("11-delete")
        compose.onNodeWithText("Видалити").performClick()
        assertEquals(3, deleted.size)
    }
}
