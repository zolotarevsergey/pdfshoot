package uk.mwms1488.pdfshoot

import org.junit.Assert.assertEquals
import org.junit.Test

class OcrSearchTest {
    // Слова в рядок по 0.1 ширини сторінки кожне.
    private fun line(vararg words: String) = words.mapIndexed { i, w -> OcrWord(w, Box(i * 0.1f, 0.2f, i * 0.1f + 0.08f, 0.25f)) }

    @Test
    fun findsWordsIgnoringCaseApostrophesAndLookalikes() {
        // «Договір» з латинськими «o» і «p» — так OCR інколи читає кирилицю.
        val pages = listOf(line("Договір", "оренди"), null, line("сім'я", "ДОГОВІР", "Kyiv"))
        assertEquals(listOf(0, 2), Ocr.search(pages, "договір").map { it.page })
        assertEquals(listOf(0, 2), Ocr.search(listOf(line("Дoгoвip"), null, line("договір")), "Договір").map { it.page })
        assertEquals(1, Ocr.search(pages, "сім’я").size)
        assertEquals(1, Ocr.search(pages, "kyiv").size)
        assertEquals(0, Ocr.search(pages, "   ").size)
    }

    @Test
    fun phraseAcrossWordsHighlightsEachWordPart() {
        val hits = Ocr.search(listOf(line("Договір", "оренди", "квартири")), "  ір   оренди  ")
        assertEquals(1, hits.size)
        val boxes = hits[0].boxes
        assertEquals(2, boxes.size)
        // «ір» — останні 2 з 7 літер першого слова.
        assertEquals(0.08f * 5 / 7, boxes[0].left, 1e-4f)
        assertEquals(0.08f, boxes[0].right, 1e-4f)
        assertEquals(Box(0.1f, 0.2f, 0.18f, 0.25f), boxes[1])
    }

    @Test
    fun everyOccurrenceIsAHit() {
        assertEquals(2, Ocr.search(listOf(line("ааа", "а")), "аа").size) // і ті, що перекриваються
        assertEquals(4, Ocr.search(listOf(line("ааа", "а")), "а").size)
    }

    @Test
    fun blankPagesSkipOcr() {
        val w = 2000
        val h = 2828
        val paper = ByteArray(w * h) { (235 + it % 7).toByte() } // папір із дрібним шумом
        assertEquals(true, Ocr.blank(Gray(paper, w, h)))
        // Одне коротке слово: смужка 200×30 темних точок.
        val word = paper.copyOf().also { for (y in 1000 until 1030) for (x in 500 until 700) it[y * w + x] = 30 }
        assertEquals(false, Ocr.blank(Gray(word, w, h)))
    }
}
