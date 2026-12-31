package uk.mwms1488.pdfshoot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.geometry.Offset
import java.io.File
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc

/** Як покращувати сторінку. */
enum class Filter(val label: String) {
    Auto("Авто"),        // колір, рівне освітлення без тіней, білий папір, різкість
    Gray("Ч/Б"),         // відтінки сірого з сильним контрастом — для тексту
    Original("Оригінал"), // лише обрізка й вирівнювання
}

/** Чотири кути документа в частках кадру (0..1), за годинниковою від лівого верхнього. */
data class Quad(val tl: Offset, val tr: Offset, val br: Offset, val bl: Offset) {
    val corners: List<Offset> get() = listOf(tl, tr, br, bl)

    fun with(index: Int, p: Offset): Quad {
        val c = Offset(p.x.coerceIn(0f, 1f), p.y.coerceIn(0f, 1f))
        return when (index) {
            0 -> copy(tl = c)
            1 -> copy(tr = c)
            2 -> copy(br = c)
            else -> copy(bl = c)
        }
    }

    /** Опуклий чотирикутник: лише такий можна вирівняти. */
    fun isConvex(): Boolean {
        val p = corners
        var sign = 0
        for (i in 0 until 4) {
            val a = p[i]; val b = p[(i + 1) % 4]; val c = p[(i + 2) % 4]
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            val s = if (cross > 0) 1 else if (cross < 0) -1 else 0
            if (s == 0) return false
            if (sign == 0) sign = s else if (s != sign) return false
        }
        return true
    }

    /** Поворот на 90° за годинниковою разом із кадром (кути лишаються в тому самому порядку). */
    fun rotated(degrees: Int): Quad {
        fun r(p: Offset): Offset = when (((degrees % 360) + 360) % 360) {
            90 -> Offset(1 - p.y, p.x)
            180 -> Offset(1 - p.x, 1 - p.y)
            270 -> Offset(p.y, 1 - p.x)
            else -> p
        }
        return order(corners.map(::r))
    }

    companion object {
        val Full = Quad(Offset(0f, 0f), Offset(1f, 0f), Offset(1f, 1f), Offset(0f, 1f))

        /** Розставляє чотири точки за годинниковою, першою — найближчу до лівого верхнього кута. */
        fun order(points: List<Offset>): Quad {
            val cx = points.map { it.x }.average().toFloat()
            val cy = points.map { it.y }.average().toFloat()
            val sorted = points.sortedBy { atan2(it.y - cy, it.x - cx) } // при осі y донизу — за годинниковою
            val start = sorted.indices.minBy { sorted[it].x + sorted[it].y }
            val p = List(4) { sorted[(start + it) % 4] }
            return Quad(p[0], p[1], p[2], p[3])
        }
    }
}

/**
 * Уся робота з пікселями — OpenCV (нативний код): пошук країв документа, вирівнювання перспективи
 * на повній роздільності, вирівнювання освітлення й контрасту, різкість, JPEG високої якості.
 */
object DocImage {
    /** Довша сторона готової сторінки: A4 при 300 dpi — 3508 px, із запасом. */
    private const val MAX_SIDE = 4200

    /** Довша сторона кадру, з яким працюємо взагалі (50-Мп знімки з галереї зменшуються до такого). */
    private const val MAX_SOURCE = 6000

    private const val JPEG_QUALITY = 93

    init {
        check(OpenCVLoader.initLocal()) { "OpenCV не завантажився" }
    }

    /** Викликати заздалегідь у фоні, щоб перший знімок не чекав на завантаження бібліотеки. */
    fun warmUp() = Unit

    // ---------- Читання й запис ----------

    /** Знімок як матриця BGR, повернутий рівно. [maxSide] — орієнтовна межа (зменшення кратне 2). */
    fun decode(file: File, rotation: Int, maxSide: Int = MAX_SOURCE): Mat {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val longSide = max(bounds.outWidth, bounds.outHeight)
        var reduce = 1
        while (reduce < 8 && longSide / (reduce * 2) >= maxSide) reduce *= 2
        val mode = when (reduce) {
            2 -> Imgcodecs.IMREAD_REDUCED_COLOR_2
            4 -> Imgcodecs.IMREAD_REDUCED_COLOR_4
            8 -> Imgcodecs.IMREAD_REDUCED_COLOR_8
            else -> Imgcodecs.IMREAD_COLOR
        }
        // Поворот беремо з камери (чи EXIF галереї) самі, тож власний поворот декодера вимикаємо.
        val mat = Imgcodecs.imread(file.path, mode or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
        require(!mat.empty()) { "Не вдалося прочитати знімок" }
        return rotate(mat, rotation)
    }

    private fun rotate(mat: Mat, degrees: Int): Mat {
        val code = when (((degrees % 360) + 360) % 360) {
            90 -> Core.ROTATE_90_CLOCKWISE
            180 -> Core.ROTATE_180
            270 -> Core.ROTATE_90_COUNTERCLOCKWISE
            else -> return mat
        }
        val out = Mat()
        Core.rotate(mat, out, code)
        mat.release()
        return out
    }

    private fun encode(mat: Mat): ByteArray {
        val params = if (mat.channels() == 1) {
            MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, JPEG_QUALITY, Imgcodecs.IMWRITE_JPEG_OPTIMIZE, 1)
        } else {
            // 4:4:4 — колір без зменшення: червоні печатки й кольоровий текст лишаються чіткими.
            MatOfInt(
                Imgcodecs.IMWRITE_JPEG_QUALITY, JPEG_QUALITY,
                Imgcodecs.IMWRITE_JPEG_OPTIMIZE, 1,
                Imgcodecs.IMWRITE_JPEG_SAMPLING_FACTOR, Imgcodecs.IMWRITE_JPEG_SAMPLING_FACTOR_444,
            )
        }
        val buffer = MatOfByte()
        check(Imgcodecs.imencode(".jpg", mat, buffer, params)) { "Не вдалося стиснути сторінку" }
        return buffer.toArray().also { buffer.release() }
    }

    /** Зменшена копія для екрана. */
    fun toBitmap(mat: Mat, maxSide: Int): Bitmap {
        val f = min(1.0, maxSide.toDouble() / max(mat.cols(), mat.rows()))
        val small = Mat()
        if (f < 1.0) Imgproc.resize(mat, small, Size(), f, f, Imgproc.INTER_AREA) else mat.copyTo(small)
        val rgba = Mat()
        Imgproc.cvtColor(small, rgba, if (small.channels() == 1) Imgproc.COLOR_GRAY2RGBA else Imgproc.COLOR_BGR2RGBA)
        val bitmap = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, bitmap)
        small.release(); rgba.release()
        return bitmap
    }

    fun preview(file: File, rotation: Int, maxSide: Int): Bitmap {
        val mat = decode(file, rotation, maxSide)
        return toBitmap(mat, maxSide).also { mat.release() }
    }

    // ---------- Сторінка ----------

    /** Готова сторінка (JPEG): вирівняна за [quad], повернута на [turn], покращена [filter]. */
    fun process(source: File, rotation: Int, quad: Quad, turn: Int, filter: Filter): ByteArray {
        val src = decode(source, rotation)
        var page = warp(src, quad)
        src.release()
        page = rotate(page, turn)
        val out = when (filter) {
            Filter.Original -> page
            Filter.Auto -> enhanceColor(page).also { page.release() }
            Filter.Gray -> enhanceGray(page).also { page.release() }
        }
        return encode(out).also { out.release() }
    }

    /** Кути документа на знімку; null — документ не знайдено. */
    fun detect(file: File, rotation: Int): Quad? {
        val mat = decode(file, rotation, maxSide = 1200)
        return detect(mat).also { mat.release() }
    }

    /** Готова сторінка без смужок сторонніх речей уздовж країв; [Quad.Full] — їх немає. */
    fun leftovers(file: File, rotation: Int): Quad {
        val mat = decode(file, rotation, maxSide = 1200)
        return trim(mat, Quad.Full).also { mat.release() }
    }

    /**
     * Краї аркуша на сторінці готового PDF; null — вона вже обрізана. На такій сторінці найпомітніші
     * краї — рамка таблиці, тож знайдене береться, лише коли навколо нього не той самий білий папір.
     */
    fun detectInPage(file: File, rotation: Int): Quad? {
        val mat = decode(file, rotation, maxSide = 1200)
        try {
            trim(mat, Quad.Full).let { if (it != Quad.Full) return it }
            val quad = detect(mat) ?: return null
            val gray = Mat()
            Imgproc.resize(mat, gray, Size(200.0, 200.0), 0.0, 0.0, Imgproc.INTER_AREA)
            if (gray.channels() != 1) Imgproc.cvtColor(gray, gray, Imgproc.COLOR_BGR2GRAY)
            val mask = Mat.zeros(gray.size(), CvType.CV_8U)
            val shape = MatOfPoint(*quad.corners.map { Point(it.x * 200.0, it.y * 200.0) }.toTypedArray())
            Imgproc.fillConvexPoly(mask, shape, Scalar.all(255.0))
            val light = bytes(gray); val inside = bytes(mask)
            gray.release(); mask.release(); shape.release()
            // Яскравість паперу — верхня чверть: текст і лінії на неї не впливають.
            fun paper(within: Boolean) = light.indices.filter { (inside[it].toInt() != 0) == within }
                .map { light[it].toInt() and 0xFF }.sorted().let { if (it.isEmpty()) 0 else it[it.size * 3 / 4] }
            return quad.takeIf { paper(false) < 0.9 * paper(true) }
        } finally {
            mat.release()
        }
    }

    private fun warp(src: Mat, quad: Quad): Mat {
        val w = src.cols().toDouble()
        val h = src.rows().toDouble()
        val p = quad.corners.map { Point(it.x * w, it.y * h) }
        val edgeW = max(dist(p[0], p[1]), dist(p[3], p[2]))
        val edgeH = max(dist(p[0], p[3]), dist(p[1], p[2]))
        // Справжні пропорції аркуша, а не довжини сторін на знімку: при нахилі вони брешуть.
        val aspect = trueAspect(p, w, h) ?: (edgeW / edgeH)
        // Розмір — щоб жодна сторона не стала дрібнішою, ніж на знімку: роздільність не губиться.
        val height = max(edgeH, edgeW / aspect)
        val width = height * aspect
        val scale = min(1.0, MAX_SIDE / max(width, height))
        val outW = (width * scale).roundToInt().coerceAtLeast(16)
        val outH = (height * scale).roundToInt().coerceAtLeast(16)
        val from = MatOfPoint2f(*p.toTypedArray())
        val to = MatOfPoint2f(
            Point(0.0, 0.0), Point(outW - 1.0, 0.0), Point(outW - 1.0, outH - 1.0), Point(0.0, outH - 1.0),
        )
        val m = Imgproc.getPerspectiveTransform(from, to)
        val out = Mat()
        // Кубічна інтерполяція: при вирівнюванні текст лишається чіткішим, ніж з лінійною.
        Imgproc.warpPerspective(src, out, m, Size(outW.toDouble(), outH.toDouble()), Imgproc.INTER_CUBIC, Core.BORDER_REPLICATE)
        from.release(); to.release(); m.release()
        return out
    }

    /**
     * Ширина/висота аркуша за чотирма кутами на знімку (Zhang & He, «Whiteboard scanning»): з
     * перспективи відновлюються фокусна відстань і справжні пропорції. Головна точка — центр кадру.
     * Близьке до A4 стає рівно A4. null — геометрія вироджена (знято майже прямо), тоді вистачає сторін.
     */
    private fun trueAspect(p: List<Point>, w: Double, h: Double): Double? {
        val cx = w / 2
        val cy = h / 2
        fun v(pt: Point) = doubleArrayOf(pt.x - cx, pt.y - cy, 1.0)
        fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
            a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0],
        )
        fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
        // Позначення статті: m1 — лівий верхній, m2 — правий верхній, m3 — лівий нижній, m4 — правий нижній.
        val m1 = v(p[0]); val m2 = v(p[1]); val m4 = v(p[2]); val m3 = v(p[3])
        val c14 = cross(m1, m4)
        val k2 = dot(c14, m3) / dot(cross(m2, m4), m3)
        val k3 = dot(c14, m2) / dot(cross(m3, m4), m2)
        val n2 = DoubleArray(3) { k2 * m2[it] - m1[it] }
        val n3 = DoubleArray(3) { k3 * m3[it] - m1[it] }
        val edgeAspect = (dist(p[0], p[1]) + dist(p[3], p[2])) / (dist(p[0], p[3]) + dist(p[1], p[2]))
        val f2 = -(n2[0] * n3[0] + n2[1] * n3[1]) / (n2[2] * n3[2])
        var aspect = if (f2.isFinite() && f2 > 0 && abs(n2[2] * n3[2]) > 1e-9) {
            sqrt((n2[0] * n2[0] / f2 + n2[1] * n2[1] / f2 + n2[2] * n2[2]) / (n3[0] * n3[0] / f2 + n3[1] * n3[1] / f2 + n3[2] * n3[2]))
        } else {
            return null
        }
        // Фокус, неможливий для телефона (поле зору за межами ~25°…120°), — оцінка ненадійна.
        val f = sqrt(f2)
        val diag = hypot(w, h)
        if (f < diag * 0.3 || f > diag * 4) return null
        if (!aspect.isFinite() || aspect / edgeAspect !in 0.6..1.6) return null
        for (paper in listOf(1 / sqrt(2.0), sqrt(2.0))) {
            if (abs(aspect - paper) / paper < 0.04) aspect = paper
        }
        return aspect
    }

    // ---------- Покращення ----------

    /**
     * Освітлення паперу: знімок без тексту й дрібних деталей (розмита «максимум-карта»). Поділ
     * знімка на неї вирівнює тіні й нерівне світло, а папір робить білим і нейтральним.
     */
    private fun background(img: Mat): Mat {
        val f = 320.0 / max(img.cols(), img.rows())
        val small = Mat()
        Imgproc.resize(img, small, Size(), f, f, Imgproc.INTER_AREA)
        // Дрібне ядро стирає лише текст і точно повторює тіні. Гладка поверхня, підігнана тільки
        // під папір, не бачить і великих фото чи заливок.
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(9.0, 9.0))
        val dilated = Mat()
        Imgproc.dilate(small, dilated, kernel) // світле «з'їдає» темне, вужче за ядро
        val wide = Mat()
        Imgproc.GaussianBlur(dilated, wide, Size(0.0, 0.0), 6.0)
        wide.convertTo(wide, CvType.CV_32F)
        val coarse = paperSurface(wide)
        // Сама лише «максимум-карта» розсуває світле: вузька темніша смуга між двома відблисками
        // спалаху для неї майже не існувала й лишалась на папері сірою плямою. Тож світле повертаємо
        // на місце (ерозія тим самим ядром), залишки щільного тексту й печаток прибирає медіана.
        val framed = Mat()
        Core.copyMakeBorder(dilated, framed, 9, 9, 9, 9, Core.BORDER_REPLICATE)
        Imgproc.erode(framed, framed, kernel)
        kernel.release()
        val fine = Mat()
        framed.submat(9, 9 + dilated.rows(), 9, 9 + dilated.cols()).copyTo(fine)
        framed.release()
        Imgproc.medianBlur(fine, fine, 9)
        Imgproc.GaussianBlur(fine, fine, Size(0.0, 0.0), 2.5)
        fine.convertTo(fine, CvType.CV_32F)
        // Де дрібна оцінка набагато темніша за велику — там вміст (фото), а не тінь: беремо велику,
        // і фото лишається фото, а не вибілюється.
        val weight = Mat()
        Core.add(coarse, Scalar.all(1.0), weight)
        Core.divide(wide, weight, weight)
        Core.subtract(weight, Scalar.all(0.62), weight)
        Core.multiply(weight, Scalar.all(1 / 0.15), weight)
        Core.min(weight, Scalar.all(1.0), weight)
        Core.max(weight, Scalar.all(0.0), weight)
        // Але глибока тінь від руки чи телефона теж набагато темніша за папір. Її видає межа: тінь
        // світлішає поступово, а фото й заливка мають різкий край. Тіні повертаємо дрібну оцінку.
        keepShadows(weight, dilated)
        dilated.release()
        // Біля краю фото дрібна оцінка — суміш паперу й фото, і край висвітлювався б обідком:
        // зону вмісту розширюємо на розмір ядра, перехід розмиваємо.
        val grow = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(17.0, 17.0))
        Imgproc.erode(weight, weight, grow)
        grow.release()
        Imgproc.GaussianBlur(weight, weight, Size(0.0, 0.0), 4.0)
        val bg32 = Mat()
        Core.subtract(fine, coarse, bg32)
        Core.multiply(bg32, weight, bg32)
        Core.add(bg32, coarse, bg32)
        val bgSmall = Mat()
        Core.max(bg32, Scalar.all(1.0), bg32)
        bg32.convertTo(bgSmall, CvType.CV_8U)
        val bg = Mat()
        Imgproc.resize(bgSmall, bg, img.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
        listOf(small, wide, fine, coarse, weight, bg32, bgSmall).forEach { it.release() }
        return bg
    }

    /**
     * Ділянки, де [weight] < 1 («вміст»), розрізані по різких краях і поділені на зв'язні області.
     * Різкий край — де яскравість ([dilated]: зменшений кадр, тексту вже немає) на 2 пікселі падає
     * щонайменше на 30%: так обриваються фото й заливки, а тінь світлішає поступово. Область, межа
     * якої здебільшого різка, — фото чи заливка; решта — тінь, і отримує вагу 1: її вирівнює дрібна
     * оцінка, як і решту паперу. Розрізання потрібне, бо тінь, що накриває фото, зливається з ним.
     */
    private fun keepShadows(weight: Mat, dilated: Mat) {
        val cols = weight.cols()
        val rows = weight.rows()
        val n = cols * rows
        val w = Mat()
        if (weight.channels() == 1) weight.copyTo(w) else Imgproc.cvtColor(weight, w, Imgproc.COLOR_BGR2GRAY)
        val wa = FloatArray(n).also { w.get(0, 0, it) }
        val g = Mat()
        if (dilated.channels() == 1) dilated.copyTo(g) else Imgproc.cvtColor(dilated, g, Imgproc.COLOR_BGR2GRAY)
        g.convertTo(g, CvType.CV_32F)
        val k3 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        val hi = Mat(); val lo = Mat()
        Imgproc.dilate(g, hi, k3)
        Imgproc.erode(g, lo, k3)
        val ha = FloatArray(n).also { hi.get(0, 0, it) }
        val la = FloatArray(n).also { lo.get(0, 0, it) }
        val sharp = Mat(rows, cols, CvType.CV_8U)
        sharp.put(0, 0, ByteArray(n) { if ((ha[it] - la[it]) / (ha[it] + 8) > 0.3f) 1 else 0 })
        Imgproc.dilate(sharp, sharp, k3)
        val sa = ByteArray(n).also { sharp.get(0, 0, it) }
        val area = Mat(rows, cols, CvType.CV_8U)
        area.put(0, 0, ByteArray(n) { if (wa[it] < 0.98f && sa[it].toInt() == 0) 1 else 0 })
        val labels = Mat()
        val count = Imgproc.connectedComponents(area, labels, 4, CvType.CV_32S)
        val lab = IntArray(n).also { labels.get(0, 0, it) }
        listOf(w, g, k3, hi, lo, sharp, area, labels).forEach { it.release() }
        if (count <= 1) return

        val hasCore = BooleanArray(count)
        for (i in 0 until n) if (lab[i] > 0 && wa[i] < 0.5f) hasCore[lab[i]] = true
        // Межа області — пікселі поза областями в радіусі 2 від неї: яка їх частка на різкому краї.
        val border = IntArray(count)
        val sharpBorder = IntArray(count)
        val seen = IntArray(25)
        for (y in 0 until rows) for (x in 0 until cols) {
            val i = y * cols + x
            if (lab[i] != 0) continue
            var k = 0
            for (dy in -2..2) {
                val yy = y + dy
                if (yy < 0 || yy >= rows) continue
                for (dx in -2..2) {
                    val xx = x + dx
                    if (xx < 0 || xx >= cols) continue
                    val l = lab[yy * cols + xx]
                    if (l == 0) continue
                    var dup = false
                    for (j in 0 until k) if (seen[j] == l) { dup = true; break }
                    if (dup) continue
                    seen[k++] = l
                    border[l]++
                    if (sa[i].toInt() != 0) sharpBorder[l]++
                }
            }
        }
        val shadow = BooleanArray(count) { l ->
            l != 0 && (!hasCore[l] || border[l] == 0 || sharpBorder[l] < 0.5 * border[l])
        }
        if (shadow.none { it }) return
        val ch = weight.channels()
        val data = FloatArray(n * ch).also { weight.get(0, 0, it) }
        for (i in 0 until n) if (shadow[lab[i]]) for (c in 0 until ch) data[i * ch + c] = 1f
        weight.put(0, 0, data)
    }

    /**
     * Освітлення паперу як гладка поверхня (многочлен 3-го степеня від x, y), підігнана до точок
     * паперу: точки, помітно темніші за поверхню (фото, заливки, текст), відкидаються, і підгонка
     * повторюється. Так велике фото на аркуші не вважається «тінню» і не вибілюється.
     */
    private fun paperSurface(fine: Mat): Mat {
        val cols = fine.cols()
        val rows = fine.rows()
        val ch = fine.channels()
        val data = FloatArray(cols * rows * ch)
        fine.get(0, 0, data)
        val step = 6
        val xs = ArrayList<Double>(); val ys = ArrayList<Double>(); val idx = ArrayList<Int>()
        for (y in step / 2 until rows step step) for (x in step / 2 until cols step step) {
            xs += x * 2.0 / cols - 1; ys += y * 2.0 / rows - 1; idx += (y * cols + x) * ch
        }
        val n = idx.size
        fun gray(i: Int): Double { var s = 0.0; for (c in 0 until ch) s += data[idx[i] + c]; return s / ch }
        val g = DoubleArray(n) { gray(it) }
        var inlier = BooleanArray(n) { true }
        var coef = fit(xs, ys, inlier) { g[it] }
        repeat(4) {
            val next = BooleanArray(n) { g[it] >= 0.9 * poly(coef, xs[it], ys[it]) }
            if (next.count { it } < 30) return@repeat
            inlier = next
            coef = fit(xs, ys, inlier) { g[it] }
        }
        val out = Mat(rows, cols, fine.type())
        val surface = FloatArray(cols * rows * ch)
        for (c in 0 until ch) {
            val k = fit(xs, ys, inlier) { data[idx[it] + c].toDouble() }
            for (y in 0 until rows) {
                val yn = y * 2.0 / rows - 1
                for (x in 0 until cols) surface[(y * cols + x) * ch + c] = poly(k, x * 2.0 / cols - 1, yn).toFloat()
            }
        }
        out.put(0, 0, surface)
        return out
    }

    private fun terms(x: Double, y: Double) = doubleArrayOf(1.0, x, y, x * x, x * y, y * y, x * x * x, x * x * y, x * y * y, y * y * y)

    private fun poly(k: DoubleArray, x: Double, y: Double): Double {
        val t = terms(x, y); var s = 0.0
        for (i in t.indices) s += k[i] * t[i]
        return s
    }

    /** Найменші квадрати: нормальні рівняння 10×10, метод Гаусса з вибором головного елемента. */
    private fun fit(xs: List<Double>, ys: List<Double>, use: BooleanArray, value: (Int) -> Double): DoubleArray {
        val m = 10
        val a = Array(m) { DoubleArray(m + 1) }
        for (i in xs.indices) {
            if (!use[i]) continue
            val t = terms(xs[i], ys[i]); val v = value(i)
            for (r in 0 until m) {
                for (c in 0 until m) a[r][c] += t[r] * t[c]
                a[r][m] += t[r] * v
            }
        }
        for (r in 0 until m) a[r][r] += 1e-6 // на випадок мало точок у куті
        for (col in 0 until m) {
            val pivot = (col until m).maxBy { abs(a[it][col]) }
            val tmp = a[col]; a[col] = a[pivot]; a[pivot] = tmp
            for (r in 0 until m) {
                if (r == col) continue
                val f = a[r][col] / a[col][col]
                for (c in col..m) a[r][c] -= f * a[col][c]
            }
        }
        return DoubleArray(m) { a[it][m] / a[it][it] }
    }

    /** Чорна точка [black] стає 0, біла [white] — 255. */
    private fun levels(img: Mat, black: Double, white: Double) {
        val alpha = 255.0 / (white - black)
        img.convertTo(img, -1, alpha, -black * alpha)
    }

    private fun sharpen(img: Mat, amount: Double, sigma: Double) {
        val blurred = Mat()
        Imgproc.GaussianBlur(img, blurred, Size(0.0, 0.0), sigma)
        Core.addWeighted(img, 1 + amount, blurred, -amount, 0.0, img)
        blurred.release()
    }

    private fun enhanceColor(src: Mat): Mat {
        val bg = background(src)
        val out = Mat()
        Core.divide(src, bg, out, 255.0)
        bg.release()
        levels(out, black = 20.0, white = 242.0)
        return finish(out, amount = 0.6, sigma = 1.1)
    }

    private fun enhanceGray(src: Mat): Mat {
        val gray = Mat()
        Imgproc.cvtColor(src, gray, Imgproc.COLOR_BGR2GRAY)
        val bg = background(gray)
        val out = Mat()
        Core.divide(gray, bg, out, 255.0)
        gray.release(); bg.release()
        levels(out, black = 55.0, white = 232.0)
        return finish(out, amount = 0.8, sigma = 1.0)
    }

    /** Сторінка з уже білим папером: чисті краї, рівні лінії, різкість. */
    private fun finish(page: Mat, amount: Double, sigma: Double): Mat {
        cleanEdges(page)
        val straight = Straighten.apply(page)
        if (straight != null) page.release()
        return (straight ?: page).also { sharpen(it, amount, sigma) }
    }

    /**
     * Вузька смуга вздовж країв сторінки: край столу, тінь аркуша, торець пачки паперів під ним — усе,
     * що торкається краю сторінки й не заходить углиб, — стає білим. Те, що йде далі вглиб (таблиця до
     * краю, підпис), — вміст, його не чіпаємо.
     */
    private fun cleanEdges(page: Mat) {
        val f = 1600.0 / max(page.cols(), page.rows())
        val small = Mat()
        Imgproc.resize(page, small, Size(), f, f, Imgproc.INTER_AREA)
        if (small.channels() != 1) Imgproc.cvtColor(small, small, Imgproc.COLOR_BGR2GRAY)
        val dark = Mat()
        Imgproc.threshold(small, dark, 242.0, 255.0, Imgproc.THRESH_BINARY_INV)
        small.release()
        val kill = Mat.zeros(dark.size(), CvType.CV_8U)
        val band = (0.035 * 1600).roundToInt()
        val join = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 13.0))
        for (turn in 0 until 4) {
            // Кожен край по черзі стає верхнім: сторінка й маска обертаються разом.
            val cols = dark.cols()
            val labels = Mat()
            val count = Imgproc.connectedComponents(dark, labels, 8, CvType.CV_32S)
            val lab = IntArray(band * cols).also { labels.get(0, 0, it) }
            labels.release()
            val deep = BooleanArray(count)
            for (x in 0 until cols) deep[lab[(band - 1) * cols + x]] = true
            val strip = Mat(band, cols, CvType.CV_8U)
            strip.put(0, 0, ByteArray(band * cols) { if (lab[it] != 0 && !deep[lab[it]]) -1 else 0 })
            Imgproc.morphologyEx(strip, strip, Imgproc.MORPH_CLOSE, join)
            val parts = Mat(); val stats = Mat(); val centers = Mat()
            val n = Imgproc.connectedComponentsWithStats(strip, parts, stats, centers, 8, CvType.CV_32S)
            val s = IntArray(n * 5).also { stats.get(0, 0, it) }
            val p = IntArray(band * cols).also { parts.get(0, 0, it) }
            val bad = BooleanArray(n) { i ->
                val top = s[i * 5 + 1]; val w = s[i * 5 + 2]; val h = s[i * 5 + 3]
                val streak = w > 0.02 * cols && w < 0.6 * cols && h <= 5 + 0.03 * w
                i != 0 && (top <= 2 || streak)
            }
            if (bad.any { it }) {
                val mask = Mat(band, cols, CvType.CV_8U)
                mask.put(0, 0, ByteArray(band * cols) { if (bad[p[it]]) -1 else 0 })
                val area = kill.submat(0, band, 0, cols)
                Core.bitwise_or(area, mask, area)
                area.release(); mask.release()
            }
            listOf(strip, parts, stats, centers).forEach { it.release() }
            Core.rotate(dark, dark, Core.ROTATE_90_CLOCKWISE)
            Core.rotate(kill, kill, Core.ROTATE_90_CLOCKWISE)
        }
        join.release(); dark.release()
        if (Core.countNonZero(kill) > 0) {
            val grow = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
            Imgproc.dilate(kill, kill, grow)
            grow.release()
            val full = Mat()
            Imgproc.resize(kill, full, page.size(), 0.0, 0.0, Imgproc.INTER_NEAREST)
            page.setTo(Scalar.all(255.0), full)
            full.release()
        }
        kill.release()
    }

    // ---------- Пошук документа ----------

    /**
     * Кути документа на кадрі (BGR або сірий); null — не знайдено.
     *
     * Кандидати — з контурів і з довгих прямих (коли на аркуші чи впритул до нього лежить щось іще,
     * суцільного контуру немає). Перемагає той, чиї сторони лежать на справжніх краях, усередині
     * якого — папір, а одразу зовні — щось інше: стіл, клавіатура, інший аркуш. Рамка таблиці теж
     * має чіткі краї, але по обидва боки від неї той самий папір.
     *
     * [thorough] = false — для рамки наживо: без перебору прямих, утричі швидше.
     */
    fun detect(image: Mat, thorough: Boolean = true): Quad? {
        val f = 480.0 / max(image.cols(), image.rows())
        val small = Mat()
        Imgproc.resize(image, small, Size(), f, f, Imgproc.INTER_AREA)
        val planes = ArrayList<Mat>()
        if (small.channels() == 1) {
            planes += small
        } else {
            val gray = Mat()
            Imgproc.cvtColor(small, gray, Imgproc.COLOR_BGR2GRAY)
            planes += gray
            // Найтемніший із каналів: папір світлий у всіх трьох, а дерево, картон, кольорові речі —
            // ні. Так видно край жовтого столу, однаково яскравого з папером.
            val bgr = ArrayList<Mat>()
            Core.split(small, bgr)
            val low = Mat()
            Core.min(bgr[0], bgr[1], low)
            Core.min(low, bgr[2], low)
            bgr.forEach { it.release() }
            small.release()
            planes += low
        }
        val w = planes[0].cols()
        val h = planes[0].rows()
        // «Закриття» стирає темний текст на світлому папері, а краї аркуша лишає.
        val close = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 9.0))
        val k3 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        val candidates = ArrayList<List<Point>>()
        val minArea = w * h * 0.12
        val support = Mat.zeros(h, w, CvType.CV_8U)
        val thin = Mat.zeros(h, w, CvType.CV_8U)
        // Краї ще до «закриття»: між аркушем і білою річчю під ним видно лише тоненьку тінь, а
        // «закриття» стирає її разом із текстом. Звідси беремо тільки довгі прямі.
        val fine = Mat.zeros(h, w, CvType.CV_8U)
        for (plane in planes) {
            Imgproc.GaussianBlur(plane, plane, Size(5.0, 5.0), 0.0)
            val edges0 = Mat()
            Imgproc.Canny(plane, edges0, 12.0, 36.0)
            Core.bitwise_or(fine, edges0, fine)
            edges0.release()
            Imgproc.morphologyEx(plane, plane, Imgproc.MORPH_CLOSE, close)
            for ((lo, hi) in listOf(15.0 to 45.0, 30.0 to 90.0, 60.0 to 180.0)) {
                val edges = Mat()
                Imgproc.Canny(plane, edges, lo, hi)
                if (lo == 30.0) Core.bitwise_or(thin, edges, thin)
                Imgproc.dilate(edges, edges, k3)
                if (lo == 30.0) Core.bitwise_or(support, edges, support)
                quadsFrom(edges, minArea, candidates)
                edges.release()
            }
            // Світлий аркуш на темнішому тлі: поріг Оцу дає його контур навіть із нечіткими краями.
            val binary = Mat()
            Imgproc.threshold(plane, binary, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
            quadsFrom(binary, minArea, candidates)
            // Світлі речі впритул до аркуша (клавіатура, чашка) відриваються від нього «відкриттям».
            val wide = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(25.0, 25.0))
            Imgproc.morphologyEx(binary, binary, Imgproc.MORPH_OPEN, wide)
            wide.release()
            quadsFrom(binary, minArea, candidates)
            binary.release()
        }
        val lines = if (thorough) longLines(thin, fine) else emptyList()
        for (l in lines) for (part in l.parts) { // довга пряма — теж край
            Imgproc.line(support, part.first, part.second, Scalar.all(255.0), 3)
        }
        Imgproc.dilate(fine, fine, k3)
        close.release(); k3.release()

        val view = View(w, h, bytes(support), planes.map(::bytes), bytes(fine), lines)
        fine.release()
        val hough = ArrayList<List<Point>>()
        quadsFromLines(lines, w, h, minArea, hough)
        // Прямих буває багато, а їх четвірок — тисячі: спершу швидкий відбір за кількома точками сторін.
        val likely = hough.sortedByDescending { view.quick(it) }.take(120)
        candidates += likely.map { it to view.score(it) }.filter { it.second > 0 }.sortedByDescending { it.second }.take(16).map { it.first }

        // Сторони кандидатів — точніше, за самими краями: аркуш часто трохи вигнутий, і пряма між
        // грубо знайденими кутами йде повз край, тож справжній аркуш не проходив перевірку.
        val edgePoints = Mat()
        Core.findNonZero(thin, edgePoints)
        val ep = IntArray((edgePoints.total() * 2).toInt()) // CV_32SC2: x, y парами
        if (ep.isNotEmpty()) edgePoints.get(0, 0, ep)
        edgePoints.release(); thin.release(); support.release()
        planes.forEach { it.release() }

        var best: List<Point>? = null
        var bestScore = 0.0
        for (c in candidates) {
            val refined = refineSides(c, ep, w.toDouble(), h.toDouble())
            for (q in listOfNotNull(refined, c)) {
                // Підігнані сторони точніші: груба рамка перемагає, лише коли вона помітно краща.
                val score = view.score(q) + if (q === refined) 0.15 else 0.0
                if (score > bestScore) {
                    bestScore = score
                    best = q
                }
            }
        }
        val quad = best?.let { pts -> inset(Quad.order(pts.map { Offset((it.x / w).toFloat(), (it.y / h).toFloat()) })) }
        return if (quad != null && thorough) trim(image, quad) else quad
    }

    /**
     * Смужка сторонньої речі вздовж краю знайденого аркуша: під білим аркушем лежить щось таке саме
     * біле (клавіатура, інший папір), і на зменшеному кадрі їх межі не видно. На вирівняному аркуші
     * ця межа — пряма від одного краю сторінки до іншого; ні текст, ні лінії таблиць так далеко не
     * сягають. Усе за нею відрізається.
     */
    internal fun trim(image: Mat, quad: Quad): Quad {
        val w = image.cols().toDouble(); val h = image.rows().toDouble()
        val p = quad.corners.map { Point(it.x * w, it.y * h) }
        val across = max(dist(p[0], p[1]), dist(p[3], p[2]))
        val down = max(dist(p[0], p[3]), dist(p[1], p[2]))
        val f = 900 / max(across, down)
        val pw = (across * f).roundToInt(); val ph = (down * f).roundToInt()
        val corners = listOf(Point(0.0, 0.0), Point(pw - 1.0, 0.0), Point(pw - 1.0, ph - 1.0), Point(0.0, ph - 1.0))
        val from = MatOfPoint2f(*p.toTypedArray()); val to = MatOfPoint2f(*corners.toTypedArray())
        val there = Imgproc.getPerspectiveTransform(from, to); val back = Imgproc.getPerspectiveTransform(to, from)
        val page = Mat()
        Imgproc.warpPerspective(image, page, there, Size(pw.toDouble(), ph.toDouble()), Imgproc.INTER_AREA)
        from.release(); to.release(); there.release()
        if (page.channels() != 1) Imgproc.cvtColor(page, page, Imgproc.COLOR_BGR2GRAY)

        // Відступи від країв: для кожної сторони (низ, праворуч, верх, ліворуч) — на її двох кінцях.
        val cut = Array(4) {
            strip(page).also { Core.rotate(page, page, Core.ROTATE_90_CLOCKWISE) } // далі внизу — сторона праворуч
        }
        page.release()
        if (cut.all { it == null }) { back.release(); return quad }
        fun line(side: Int): Pair<Point, Point> {
            // Сторона, коли вона внизу, йде зліва направо; у системі сторінки — проти годинникової стрілки від низу.
            val (a, b) = cut[side] ?: (0.0 to 0.0)
            val r = pw - 1.0; val d = ph - 1.0
            return when (side) {
                0 -> Point(0.0, d - a) to Point(r, d - b)
                1 -> Point(r - a, d) to Point(r - b, 0.0)
                2 -> Point(r, a) to Point(0.0, b)
                else -> Point(a, 0.0) to Point(b, d)
            }
        }
        fun cross(m: Pair<Point, Point>, n: Pair<Point, Point>): Point {
            val (a, b) = m; val (c, e) = n
            val det = (b.x - a.x) * (e.y - c.y) - (b.y - a.y) * (e.x - c.x)
            val t = ((c.x - a.x) * (e.y - c.y) - (c.y - a.y) * (e.x - c.x)) / det
            return Point(a.x + t * (b.x - a.x), a.y + t * (b.y - a.y))
        }
        val src = MatOfPoint2f(*(0 until 4).map { cross(line(it), line((it + 1) % 4)) }.toTypedArray())
        val dst = MatOfPoint2f()
        Core.perspectiveTransform(src, dst, back)
        val result = Quad.order(dst.toList().map { Offset((it.x / w).toFloat().coerceIn(0f, 1f), (it.y / h).toFloat().coerceIn(0f, 1f)) })
        src.release(); dst.release(); back.release()
        return if (result.isConvex()) result else quad
    }

    /** Де вздовж низу [page] закінчується аркуш: відступ від низу на лівому й правому кінцях; null — чисто. */
    private fun strip(page: Mat): Pair<Double, Double>? {
        val found = fullLine(page, 0.0, 0.12) ?: return null
        // Такі самі прямі й глибше на сторінці — це її власне оформлення (таблиця на весь аркуш).
        if (fullLine(page, 0.13, 0.45) != null) return null
        val (a, b) = found
        // За межею має бути щось таке саме світле. Контрастну смугу прибрав би вже пошук країв, тож
        // вона — частина самого аркуша (кольорова плашка внизу бланка).
        val w = page.cols(); val h = page.rows()
        fun level(from: Int, to: Int): Double {
            if (to - from < 2) return -1.0
            val part = page.submat(from, to, 0, w)
            val v = ByteArray(part.rows() * part.cols())
            val copy = part.clone().also { it.get(0, 0, v) }
            copy.release(); part.release()
            return v.map { it.toInt() and 0xFF }.sorted().let { it[it.size / 2].toDouble() }
        }
        val middle = h - ((a + b) / 2).toInt()
        val outside = level(min(h, middle + 4), h); val inside = level(max(0, middle - h / 5), middle - 6)
        if (outside >= 0 && outside < 0.6 * inside) return null
        return a + 3.0 to b + 3.0 // разом із самою тінню межі
    }

    /**
     * Майже горизонтальна пряма від лівого до правого краю [page], не ближче [near] і не далі [far]
     * (частки висоти) від низу: відступи її кінців; з кількох — найдальша від низу.
     */
    private fun fullLine(page: Mat, near: Double, far: Double): Pair<Double, Double>? {
        val w = page.cols(); val h = page.rows()
        val top = max(0, h - (far * h).toInt() - 12); val bottom = h - (near * h).toInt()
        val part = page.submat(top, bottom, 0, w)
        val blur = Mat(); val dy = Mat(); val dx = Mat()
        Imgproc.GaussianBlur(part, blur, Size(5.0, 5.0), 0.0)
        Imgproc.Sobel(blur, dy, CvType.CV_16S, 0, 1)
        Imgproc.Sobel(blur, dx, CvType.CV_16S, 1, 0)
        val rows = bottom - top
        val gy = ShortArray(rows * w).also { dy.get(0, 0, it) }
        val gx = ShortArray(rows * w).also { dx.get(0, 0, it) }
        part.release(); blur.release(); dy.release(); dx.release()
        val n = 200
        val xs = IntArray(n) { (3 + (w - 7.0) * it / (n - 1)).roundToInt() }
        // Чи є в стовпці на цій висоті (±1 px) край, що йде вздовж.
        val on = Array(rows) { y ->
            BooleanArray(n) { i ->
                (max(0, y - 1)..min(rows - 1, y + 1)).any { r ->
                    val v = abs(gy[r * w + xs[i]].toInt())
                    v > 10 && v > 1.5 * abs(gx[r * w + xs[i]].toInt())
                }
            }
        }
        val slope = (0.04 * w).toInt()
        val t = DoubleArray(n) { xs[it] / (w - 1.0) }
        var best: Pair<Double, Double>? = null
        var bestScore = 0.0
        val parts = IntArray(10)
        for (a in 12 until rows - 5) for (b in max(12, a - slope)..min(rows - 6, a + slope)) {
            parts.fill(0)
            var hit = 0
            for (i in 0 until n) if (on[(a + (b - a) * t[i]).roundToInt()][i]) { hit++; parts[i / 20]++ }
            // Суцільна, і саме біля обох країв сторінки теж.
            if (hit < 0.85 * n || parts.min() < 10 || parts[0] < 15 || parts[9] < 15) continue
            val score = hit.toDouble() / n - 0.002 * (a + b) + 10
            if (score > bestScore) { bestScore = score; best = (h - (top + a)).toDouble() to (h - (top + b)).toDouble() }
        }
        return best
    }

    private fun bytes(m: Mat) = ByteArray((m.total() * m.channels()).toInt()).also { m.get(0, 0, it) }

    /**
     * Зменшений кадр, за яким оцінюються кандидати: [edges] — краї, [planes] — яскравість без тексту,
     * [fine] — усі краї, навіть слабкі, [lines] — довгі прямі.
     */
    private class View(
        val w: Int, val h: Int, val edges: ByteArray, val planes: List<ByteArray>, val fine: ByteArray, val lines: List<Side>,
    )

    /**
     * Скільки сторін [q] тягнуться далі за свій кут: край аркуша там не закінчився, тож кут — не кут
     * (сусідня сторона лягла на лінію таблиці, а не на край).
     */
    private fun View.overrun(q: List<Offset>): Int {
        var n = 0
        for (i in 0 until 4) for ((a, b) in listOf(q[i] to q[(i + 1) % 4], q[(i + 1) % 4] to q[i])) {
            val d = (b - a) / (b - a).getDistance() // за кутом b
            var hit = 0; var total = 0
            for (s in 6..30) {
                val x = b.x + d.x * s; val y = b.y + d.y * s
                if (x < 7 || y < 7 || x > w - 8 || y > h - 8) break
                total++
                if (edges[y.roundToInt() * w + x.roundToInt()].toInt() == 0) continue
                val x1 = (x - d.y * 6).roundToInt(); val y1 = (y + d.x * 6).roundToInt()
                val x2 = (x + d.y * 6).roundToInt(); val y2 = (y - d.x * 6).roundToInt()
                if (planes.indices.any { abs(at(it, x1, y1) - at(it, x2, y2)) > max(9.0, 0.06 * at(it, x1, y1)) }) hit++
            }
            if (total >= 12 && hit > 0.8 * total) n++
        }
        return n
    }

    /** Пряма: нормаль (кут [theta]) і відстань [rho] від центру кадру; [parts] — її знайдені уламки. */
    private class Side(val theta: Double, val rho: Double, var length: Double, val parts: ArrayList<Pair<Point, Point>>) {
        val flat get() = abs(Math.sin(theta)) >= Math.sqrt(0.5)
    }

    /**
     * Скільки країв ділять чотирикутник [q] наскрізь, від сторони до сторони: тоді це не аркуш, а аркуш
     * разом із чимось під ним. Лінії таблиць до країв аркуша не доходять — на них це не спрацьовує.
     */
    private fun View.split(q: List<Offset>): Int = lines.count { l ->
        val n = Offset(Math.cos(l.theta).toFloat(), Math.sin(l.theta).toFloat())
        fun side(p: Offset) = (p.x - w / 2f) * n.x + (p.y - h / 2f) * n.y - l.rho.toFloat()
        // Точка перетину зі стороною a–b, не ближче 5% до її кінців.
        fun cut(a: Offset, b: Offset): Offset? {
            val da = side(a); val db = side(b)
            if (da * db >= 0) return null
            val t = da / (da - db)
            return if (t in 0.05f..0.95f) a + (b - a) * t else null
        }
        val (from, to) = if (l.flat) cut(q[0], q[3]) to cut(q[1], q[2]) else cut(q[0], q[1]) to cut(q[3], q[2])
        if (from == null || to == null) return@count false
        val steps = 100
        var hit = 0; var ends = 0
        for (s in 2..steps - 2) {
            val at = from + (to - from) * (s.toFloat() / steps)
            val x = at.x.roundToInt().coerceIn(0, w - 1); val y = at.y.roundToInt().coerceIn(0, h - 1)
            if (fine[y * w + x].toInt() == 0) continue
            hit++
            if (s <= 4 || s >= steps - 4) ends++
        }
        hit > 65 && ends >= 5 // із 6 точок біля самих сторін: поля сторінки ширші
    }

    /** Наскільки чотирикутник схожий на аркуш; 0 — не він. */
    private fun View.score(p: List<Point>): Double {
        if (!reasonable(p, w.toDouble(), h.toDouble())) return 0.0
        val q = Quad.order(p.map { Offset(it.x.toFloat(), it.y.toFloat()) }).corners
        // Яскравість самого паперу — верхня чверть того, що всередині.
        val inside = ArrayList<Int>()
        for (i in 1..11) for (j in 1..11) {
            val u = i / 12f; val v = j / 12f
            val top = q[0] + (q[1] - q[0]) * u
            val bottom = q[3] + (q[2] - q[3]) * u
            val at = top + (bottom - top) * v
            inside += at(0, at.x.roundToInt(), at.y.roundToInt())
        }
        inside.sort()
        val paper = inside[inside.size * 3 / 4]

        val cx = q.map { it.x }.average().toFloat(); val cy = q.map { it.y }.average().toFloat()
        var hit = 0; var total = 0; var all = 0
        var foreign = 0; var checked = 0
        var sum = 0.0; var worst = 1.0; var sides = 0
        for (i in 0 until 4) {
            var sideHit = 0; var sideFine = 0; var sideTotal = 0; var differs = 0; var compared = 0
            val a = q[i]; val b = q[(i + 1) % 4]
            val len = hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()
            var nx = -(b.y - a.y) / len; var ny = (b.x - a.x) / len // нормаль усередину
            if ((cx - a.x) * nx + (cy - a.y) * ny < 0) { nx = -nx; ny = -ny }
            val steps = max(8, len.toInt())
            for (s in 0..steps) {
                val t = s.toFloat() / steps
                val fx = a.x + (b.x - a.x) * t; val fy = a.y + (b.y - a.y) * t
                val x = fx.roundToInt(); val y = fy.roundToInt()
                all++
                // Межа кадру: аркуш, що виходить за край, краю там не має — ці точки не рахуємо зовсім.
                if (x <= 2 || y <= 2 || x >= w - 3 || y >= h - 3) continue
                sideTotal++
                if (edges[y * w + x].toInt() != 0) sideHit++
                if (fine[y * w + x].toInt() != 0) sideFine++
                if (s % 3 != 0 || t < 0.04f || t > 0.96f) continue
                compared++
                val ix = (fx + nx * 6).roundToInt(); val iy = (fy + ny * 6).roundToInt()
                val ox = (fx - nx * 6).roundToInt(); val oy = (fy - ny * 6).roundToInt()
                if (at(0, ix, iy) < 0.45 * paper) foreign++ // темне одразу за межею: туди потрапив стіл
                if (planes.indices.any { abs(at(it, ix, iy) - at(it, ox, oy)) > max(9.0, 0.06 * at(it, ix, iy)) }) differs++
            }
            // Суцільний, хоч і слабкий край (тоненька тінь аркуша на іншому білому) — теж край.
            if (sideFine > 0.85 * sideTotal) sideHit = max(sideHit, (0.9 * sideFine).toInt())
            hit += sideHit; total += sideTotal; checked += compared
            sides++
            // Сторона, що майже вся на межі кадру: чи скінчився там аркуш, не видно.
            if (sideTotal < 0.35 * steps || compared == 0) {
                sum += 0.6
                worst = min(worst, 0.6)
                continue
            }
            val side = 0.6 * sideHit / sideTotal + 0.4 * differs / compared
            sum += side
            worst = min(worst, side)
        }
        // Чотирикутник, що здебільшого лежить на межі кадру, — це сам кадр, а не документ.
        if (total < all * 0.35 || checked == 0) return 0.0
        val edge = hit.toDouble() / total
        if (edge < 0.55) return 0.0
        // Найгірша сторона важить окремо: три справжні краї й четвертий навмання через текст — не аркуш.
        return sum / sides + 0.8 * worst + 0.3 * polygonArea(p) / (w * h) - 0.8 * foreign / checked -
            (split(q).let { if (it == 0) 0.0 else 0.2 + 0.15 * min(it, 3) }) - 0.15 * overrun(q)
    }

    private fun View.quick(p: List<Point>): Double {
        var worst = 24; var sum = 0
        for (i in 0 until 4) {
            val a = p[i]; val b = p[(i + 1) % 4]
            var hit = 0
            for (s in 0 until 24) {
                val t = (s + 0.5) / 24
                val x = (a.x + (b.x - a.x) * t).roundToInt(); val y = (a.y + (b.y - a.y) * t).roundToInt()
                if (x <= 2 || y <= 2 || x >= w - 3 || y >= h - 3 || edges[y * w + x].toInt() != 0) hit++
            }
            sum += hit
            worst = min(worst, hit)
        }
        return sum / 96.0 + worst / 24.0 + 0.3 * polygonArea(p) / (w * h)
    }

    private fun View.at(plane: Int, x: Int, y: Int): Int =
        planes[plane][y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)].toInt() and 0xFF

    /** Довгі прямі на картах країв [maps]; уламки однієї прямої складено разом. */
    private fun longLines(vararg maps: Mat): List<Side> {
        val ox = maps[0].cols() / 2.0; val oy = maps[0].rows() / 2.0
        val shortSide = min(maps[0].cols(), maps[0].rows())
        val raw = maps.flatMap { map ->
            val found = Mat()
            Imgproc.HoughLinesP(map, found, 1.0, Math.PI / 180, 40, shortSide * 0.12, 12.0)
            val v = IntArray((found.total() * 4).toInt())
            if (v.isNotEmpty()) found.get(0, 0, v)
            found.release()
            (0 until v.size / 4).map { i ->
                val a = Point(v[i * 4].toDouble(), v[i * 4 + 1].toDouble()); val b = Point(v[i * 4 + 2].toDouble(), v[i * 4 + 3].toDouble())
                val len = dist(a, b)
                var nx = -(b.y - a.y) / len; var ny = (b.x - a.x) / len
                if (if (abs(ny) >= abs(nx)) ny < 0 else nx < 0) { nx = -nx; ny = -ny }
                Side(atan2(ny, nx), nx * (a.x - ox) + ny * (a.y - oy), len, arrayListOf(a to b))
            }
        }.sortedByDescending { it.length }
        val lines = ArrayList<Side>()
        for (s in raw) {
            val same = lines.firstOrNull { abs(it.theta - s.theta) < 0.05 && abs(it.rho - s.rho) < 5 }
            if (same != null) { same.length += s.length; same.parts += s.parts } else lines += s
        }
        return lines.filter { it.length > 0.25 * shortSide }
    }

    /** Чотирикутники з довгих прямих: дві ближчі до горизонталі, дві — до вертикалі. */
    private fun quadsFromLines(lines: List<Side>, w: Int, h: Int, minArea: Double, out: MutableList<List<Point>>) {
        val ox = w / 2.0; val oy = h / 2.0
        val shortSide = min(w, h)
        // Найдовші — і ще крайні: межа аркуша, перекрита речами, може бути коротшою за лінії таблиці.
        fun top(flat: Boolean): List<Side> {
            val all = lines.filter { it.flat == flat }
            val byRho = all.sortedBy { it.rho }
            return (all.sortedByDescending { it.length }.take(8) + byRho.take(3) + byRho.takeLast(3)).distinct().sortedBy { it.rho }
        }
        fun cross(a: Side, b: Side): Point? {
            val det = Math.cos(a.theta) * Math.sin(b.theta) - Math.sin(a.theta) * Math.cos(b.theta)
            if (abs(det) < 0.2) return null
            return Point(
                (a.rho * Math.sin(b.theta) - b.rho * Math.sin(a.theta)) / det + ox,
                (b.rho * Math.cos(a.theta) - a.rho * Math.cos(b.theta)) / det + oy,
            )
        }
        // Дві протилежні сторони цілком: кути — там, де вони закінчуються. Так знаходиться аркуш, чия
        // третя сторона ледь видна (біле на білому).
        for (isFlat in listOf(true, false)) {
            val ends = lines.filter { it.flat == isFlat }.flatMap { it.parts }
                .filter { dist(it.first, it.second) > shortSide * 0.35 }
                .map { (a, b) -> if (if (isFlat) a.x <= b.x else a.y <= b.y) a to b else b to a }
                .sortedByDescending { dist(it.first, it.second) }.take(14)
            for (i in ends.indices) for (j in i + 1 until ends.size) {
                val (a, b) = ends[i]; val (d, c) = ends[j]
                if (min(dist(a, d), dist(b, c)) < shortSide * 0.25) continue
                val p = listOf(a, b, c, d)
                if (polygonArea(p) >= minArea) out += p
            }
        }
        val flat = top(true); val steep = top(false)
        for (i in flat.indices) for (j in i + 1 until flat.size) {
            if (flat[j].rho - flat[i].rho < shortSide * 0.25) continue
            for (k in steep.indices) for (l in k + 1 until steep.size) {
                if (steep[l].rho - steep[k].rho < shortSide * 0.25) continue
                val p = listOf(
                    cross(flat[i], steep[k]) ?: continue, cross(flat[i], steep[l]) ?: continue,
                    cross(flat[j], steep[l]) ?: continue, cross(flat[j], steep[k]) ?: continue,
                )
                if (p.any { it.x < -0.02 * w || it.y < -0.02 * h || it.x > 1.02 * w || it.y > 1.02 * h }) continue
                val c = p.map { Point(it.x.coerceIn(0.0, w - 1.0), it.y.coerceIn(0.0, h - 1.0)) }
                if (polygonArea(c) >= minArea) out += c
            }
        }
    }

    /**
     * Знайдений край лежить на межі аркуша й тла з точністю до пікселя зменшеного кадру: трохи
     * всередину, щоб у PDF не потрапила смужка столу.
     */
    private fun inset(q: Quad): Quad {
        val c = q.corners
        val cx = c.map { it.x }.average().toFloat()
        val cy = c.map { it.y }.average().toFloat()
        return Quad.order(c.map { Offset(it.x + (cx - it.x) * 0.012f, it.y + (cy - it.y) * 0.012f) })
    }

    private fun quadsFrom(binary: Mat, minArea: Double, out: MutableList<List<Point>>) {
        val contours = ArrayList<MatOfPoint>()
        val hierarchy = Mat()
        Imgproc.findContours(binary, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
        hierarchy.release()
        val big = contours.map { it to Imgproc.contourArea(it) }.sortedByDescending { it.second }.take(6)
        for ((contour, _) in big) {
            val hullIdx = MatOfInt()
            Imgproc.convexHull(contour, hullIdx)
            val pts = contour.toArray()
            val hull = MatOfPoint2f(*hullIdx.toArray().map { pts[it] }.toTypedArray())
            hullIdx.release()
            if (Imgproc.contourArea(hull) >= minArea) {
                val perimeter = Imgproc.arcLength(hull, true)
                // Що грубіше спрощення, то менше кутів; беремо перше, де їх рівно чотири.
                for (k in 1..12) {
                    val approx = MatOfPoint2f()
                    Imgproc.approxPolyDP(hull, approx, perimeter * 0.008 * k, true)
                    val n = approx.total()
                    if (n == 4L) out += approx.toList()
                    approx.release()
                    if (n <= 4L) break
                }
            }
            hull.release()
        }
        contours.forEach { it.release() }
    }

    /**
     * Кожна сторона — пряма, підігнана (стійко, Huber) до точок країв [edges] (x, y парами) у смузі
     * ±12 px навколо неї (на кожен піксель сторони — найглибша точка), без околів кутів; кути — перетини сусідніх прямих. Сторона, біля якої країв
     * замало (край кадру, розмитий край), лишається як була. null — геометрія зламалась.
     */
    private fun refineSides(p: List<Point>, edges: IntArray, w: Double, h: Double): List<Point>? {
        val q = Quad.order(p.map { Offset(it.x.toFloat(), it.y.toFloat()) }).corners.map { Point(it.x.toDouble(), it.y.toDouble()) }
        val cx = q.sumOf { it.x } / 4
        val cy = q.sumOf { it.y } / 4
        // Пряма: точка й одиничний напрям.
        val lines = (0 until 4).map { i ->
            val a = q[i]; val b = q[(i + 1) % 4]
            val len = dist(a, b)
            val ux = (b.x - a.x) / len; val uy = (b.y - a.y) / len
            // Нормаль усередину чотирикутника.
            var nx = -uy; var ny = ux
            if ((cx - a.x) * nx + (cy - a.y) * ny < 0) { nx = -nx; ny = -ny }
            // Уздовж сторони, на кожен піксель — найглибший (найближчий до середини) край у смузі:
            // поруч з аркушем часто лежить ще край (пачка паперів, тінь, файл), і він ззовні.
            val depth = DoubleArray(len.toInt() + 1) { Double.NaN }
            val px = IntArray(depth.size); val py = IntArray(depth.size)
            var k = 0
            while (k < edges.size) {
                val ex = edges[k]; val ey = edges[k + 1]
                k += 2
                val rx = ex - a.x; val ry = ey - a.y
                val t = rx * ux + ry * uy
                if (t < 0.08 * len || t > 0.92 * len) continue
                val s = rx * nx + ry * ny
                if (abs(s) >= 12) continue
                val bin = t.toInt()
                if (depth[bin].isNaN() || s > depth[bin]) { depth[bin] = s; px[bin] = ex; py[bin] = ey }
            }
            val near = depth.indices.filter { !depth[it].isNaN() }.map { Point(px[it].toDouble(), py[it].toDouble()) }
            if (near.size < 0.3 * len) return@map doubleArrayOf(a.x, a.y, ux, uy)
            val pts = MatOfPoint2f(*near.toTypedArray())
            val line = Mat()
            Imgproc.fitLine(pts, line, Imgproc.DIST_HUBER, 0.0, 0.01, 0.01)
            val v = FloatArray(4).also { line.get(0, 0, it) }
            pts.release(); line.release()
            doubleArrayOf(v[2].toDouble(), v[3].toDouble(), v[0].toDouble(), v[1].toDouble())
        }
        val out = (0 until 4).map { i ->
            val l1 = lines[(i + 3) % 4]; val l2 = lines[i]
            // l1.p + s·l1.d = l2.p + t·l2.d
            val det = l1[2] * -l2[3] - l1[3] * -l2[2]
            if (abs(det) < 1e-6) return null
            val dx = l2[0] - l1[0]; val dy = l2[1] - l1[1]
            val s = (dx * -l2[3] - dy * -l2[2]) / det
            Point(l1[0] + s * l1[2], l1[1] + s * l1[3])
        }
        if (out.any { it.x < -0.02 * w || it.y < -0.02 * h || it.x > 1.02 * w || it.y > 1.02 * h }) return null
        return out.map { Point(it.x.coerceIn(0.0, w - 1), it.y.coerceIn(0.0, h - 1)) }
    }

    /** Опуклий, кути між 40° і 140°, не надто вузький. */
    private fun reasonable(p: List<Point>, w: Double, h: Double): Boolean {
        val q = Quad.order(p.map { Offset((it.x / w).toFloat(), (it.y / h).toFloat()) })
        if (!q.isConvex()) return false
        val c = q.corners.map { Point(it.x * w, it.y * h) }
        for (i in 0 until 4) {
            val a = c[(i + 3) % 4]; val b = c[i]; val d = c[(i + 1) % 4]
            val v1x = a.x - b.x; val v1y = a.y - b.y
            val v2x = d.x - b.x; val v2y = d.y - b.y
            val cos = (v1x * v2x + v1y * v2y) / (hypot(v1x, v1y) * hypot(v2x, v2y))
            val angle = Math.toDegrees(acos(cos.coerceIn(-1.0, 1.0)))
            if (angle < 40 || angle > 140) return false
        }
        val sides = (0 until 4).map { dist(c[it], c[(it + 1) % 4]) }
        return sides.min() > 0.12 * min(w, h)
    }

    private fun polygonArea(p: List<Point>): Double {
        var s = 0.0
        for (i in p.indices) {
            val a = p[i]; val b = p[(i + 1) % p.size]
            s += a.x * b.y - b.x * a.y
        }
        return abs(s) / 2
    }

    private fun dist(a: Point, b: Point) = sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y))

    /** Кадр аналізу камери (лише яскравість, Y): швидкий пошук для рамки на екрані. */
    fun detectLuma(bytes: ByteArray, width: Int, height: Int): Quad? {
        val mat = Mat(height, width, CvType.CV_8UC1)
        mat.put(0, 0, bytes)
        return detect(mat, thorough = false).also { mat.release() }
    }
}
