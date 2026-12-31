package uk.mwms1488.pdfshoot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Рівні лінії таблиць і рядки тексту. Аркуш на столі майже завжди трохи вигнутий (згин, хвиля,
 * піднятий край), і вирівнювання перспективи цього не бере: лінії таблиць лишаються дугами.
 *
 * На зменшеній сторінці знаходяться лінії таблиць (вздовж і впоперек) і рядки тексту; далі
 * підбирається гладке зміщення (сітка [N]×[N] вузлів), після якого кожна горизонтальна лінія лежить
 * на сталій висоті, а кожна вертикальна — на сталій абсцисі. Де ліній немає, зміщення плавно згасає
 * в найпростіше. Другий прохід добирає те, що лишилось від першого.
 */
object Straighten {
    /** Довша сторона сторінки, на якій шукаємо лінії. */
    private const val WORK = 1600
    private const val N = 17
    /** Крок (px робочої сторінки), з яким рахується готове зміщення. */
    private const val CELL = 8
    /** Більше зміщення (частка довшої сторони) — вже не вигин аркуша, а помилка: сторінку не чіпаємо. */
    private const val LIMIT = 0.06

    /** Точки лінії: [along] — уздовж неї, [across] — відхилення впоперек. */
    private class Line(val along: DoubleArray, val across: DoubleArray)

    private class Found(val horizontal: List<Line>, val vertical: List<Line>, val text: List<Line>)

    /** Зміщення «звідки брати піксель» на рівній сітці з кроком [CELL]. */
    private class Field(val cols: Int, val rows: Int, val dx: FloatArray, val dy: FloatArray) {
        fun at(a: FloatArray, x: Double, y: Double): Double {
            val gx = (x / CELL).coerceIn(0.0, cols - 1.001)
            val gy = (y / CELL).coerceIn(0.0, rows - 1.001)
            val i = gx.toInt(); val j = gy.toInt()
            val u = gx - i; val v = gy - j
            val k = j * cols + i
            return (1 - v) * ((1 - u) * a[k] + u * a[k + 1]) + v * ((1 - u) * a[k + cols] + u * a[k + cols + 1])
        }
    }

    /**
     * Сторінка [page] (вже з білим папером, BGR або сіра) з рівними лініями; null — ліній замало чи
     * вони й так рівні. Що виходить за край знімка, стає білим.
     */
    fun apply(page: Mat): Mat? {
        val f = min(1.0, WORK.toDouble() / max(page.cols(), page.rows()))
        val small = Mat()
        Imgproc.resize(page, small, Size(), f, f, Imgproc.INTER_AREA)
        if (small.channels() != 1) Imgproc.cvtColor(small, small, Imgproc.COLOR_BGR2GRAY)
        try {
            val first = field(small) ?: return null
            val flat = remap(small, first, 1.0)
            val second = field(flat)
            flat.release()
            val total = if (second == null) first else compose(first, second)
            val limit = LIMIT * max(small.cols(), small.rows())
            val most = max(total.dx.maxOf { abs(it) }, total.dy.maxOf { abs(it) })
            if (most > limit || most < 0.7) return null
            return remap(page, total, f)
        } finally {
            small.release()
        }
    }

    /** Спершу [second], потім [first]: як одне зміщення — сторінка перераховується лише раз. */
    private fun compose(first: Field, second: Field): Field {
        val dx = FloatArray(first.dx.size); val dy = FloatArray(first.dy.size)
        for (j in 0 until first.rows) for (i in 0 until first.cols) {
            val k = j * first.cols + i
            val x = i * CELL + second.dx[k].toDouble()
            val y = j * CELL + second.dy[k].toDouble()
            dx[k] = (second.dx[k] + first.at(first.dx, x, y)).toFloat()
            dy[k] = (second.dy[k] + first.at(first.dy, x, y)).toFloat()
        }
        return Field(first.cols, first.rows, dx, dy)
    }

    private fun remap(page: Mat, field: Field, f: Double): Mat {
        val w = page.cols(); val h = page.rows()
        // Координати вузлів для кожного пікселя — рядок і стовпець, розмножені на всю сторінку.
        val rowX = Mat(1, w, CvType.CV_32F).apply { put(0, 0, FloatArray(w) { it.toFloat() }) }
        val colY = Mat(h, 1, CvType.CV_32F).apply { put(0, 0, FloatArray(h) { it.toFloat() }) }
        val x = Mat(); val y = Mat()
        Core.repeat(rowX, h, 1, x)
        Core.repeat(colY, 1, w, y)
        rowX.release(); colY.release()
        val nodeX = Mat(); val nodeY = Mat()
        x.convertTo(nodeX, CvType.CV_32F, f / CELL, (0.5 * f - 0.5) / CELL)
        y.convertTo(nodeY, CvType.CV_32F, f / CELL, (0.5 * f - 0.5) / CELL)
        for ((values, target) in listOf(field.dx to x, field.dy to y)) {
            val grid = Mat(field.rows, field.cols, CvType.CV_32F).apply { put(0, 0, values) }
            val full = Mat()
            Imgproc.remap(grid, full, nodeX, nodeY, Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            Core.scaleAdd(full, 1 / f, target, target)
            grid.release(); full.release()
        }
        nodeX.release(); nodeY.release()
        val out = Mat()
        Imgproc.remap(page, out, x, y, Imgproc.INTER_CUBIC, Core.BORDER_CONSTANT, Scalar.all(255.0))
        x.release(); y.release()
        return out
    }

    // ---------- Лінії на сторінці ----------

    private fun find(gray: Mat): Found {
        val ink = Mat()
        Imgproc.adaptiveThreshold(gray, ink, 255.0, Imgproc.ADAPTIVE_THRESH_MEAN_C, Imgproc.THRESH_BINARY_INV, 31, 18.0)
        val turned = Mat()
        Core.transpose(ink, turned)
        val found = Found(rulings(ink), rulings(turned), textLines(ink))
        ink.release(); turned.release()
        return found
    }

    private fun kernel(w: Int, h: Int) = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(w.toDouble(), h.toDouble()))

    private fun morph(src: Mat, op: Int, w: Int, h: Int): Mat {
        val k = kernel(w, h)
        val out = Mat()
        Imgproc.morphologyEx(src, out, op, k)
        k.release()
        return out
    }

    /** Зв'язна частина [labels] з номером [id]: де в її рамці є чорнило. */
    private inline fun components(mask: Mat, ink: Mat, accept: (x: Int, y: Int, w: Int, h: Int) -> Boolean, use: (x: Int, y: Int, w: Int, h: Int, ink: BooleanArray) -> Unit) {
        val labels = Mat(); val stats = Mat(); val centers = Mat()
        val count = Imgproc.connectedComponentsWithStats(mask, labels, stats, centers, 8, CvType.CV_32S)
        val s = IntArray(count * 5).also { stats.get(0, 0, it) }
        val cols = mask.cols()
        val lab = IntArray(mask.rows() * cols).also { labels.get(0, 0, it) }
        val on = ByteArray(mask.rows() * cols).also { ink.get(0, 0, it) }
        labels.release(); stats.release(); centers.release()
        for (id in 1 until count) {
            val x = s[id * 5]; val y = s[id * 5 + 1]; val w = s[id * 5 + 2]; val h = s[id * 5 + 3]
            if (!accept(x, y, w, h)) continue
            use(x, y, w, h, BooleanArray(w * h) {
                val k = (y + it / w) * cols + x + it % w
                lab[k] == id && on[k].toInt() != 0
            })
        }
    }

    /** Довгі тонкі лінії вздовж x (для вертикальних сторінку подають транспонованою). */
    private fun rulings(ink: Mat): List<Line> {
        val opened = morph(ink, Imgproc.MORPH_OPEN, 15, 1) // лишаються відрізки, довші за літеру
        val joined = morph(opened, Imgproc.MORPH_DILATE, 9, 3)
        opened.release()
        val width = ink.cols(); val height = ink.rows()
        val out = ArrayList<Line>()
        components(joined, ink, { _, _, w, h -> w >= 0.07 * width && h <= 0.06 * height + 0.05 * w }) { x, y, w, h, on ->
            trace(on, x, y, w, h)?.let { out += it }
        }
        joined.release()
        return out
    }

    /** Середина лінії на кожні 8 px; місця, де до неї торкається текст чи інша лінія, пропускаються. */
    private fun trace(on: BooleanArray, x: Int, y: Int, w: Int, h: Int): Line? {
        val step = 8
        val middle = DoubleArray(w) { i ->
            var top = -1; var bottom = -1; var sum = 0; var n = 0
            for (j in 0 until h) if (on[j * w + i]) { if (top < 0) top = j; bottom = j; sum += j; n++ }
            if (n == 0 || bottom - top > 9) Double.NaN else sum.toDouble() / n
        }
        val xs = ArrayList<Double>(); val ys = ArrayList<Double>()
        for (i in 0..w - step step step) {
            val v = (i until i + step).map { middle[it] }.filter { !it.isNaN() }.sorted()
            if (v.size < step / 2) continue
            xs += x + i + step / 2 - 0.5
            ys += y + (v[(v.size - 1) / 2] + v[v.size / 2]) / 2
        }
        return smooth(xs.toDoubleArray(), ys.toDoubleArray(), expected = w / step, tolerance = 1.6, share = 0.5)
    }

    /** Рядки тексту: центр ваги літер на шматках рядка, без ліній таблиць. */
    private fun textLines(ink: Mat): List<Line> {
        val text = ink.clone()
        for ((w, h) in listOf(25 to 1, 1 to 35)) {
            val line = morph(ink, Imgproc.MORPH_OPEN, w, h)
            val thick = morph(line, Imgproc.MORPH_DILATE, 5, 5)
            text.setTo(Scalar.all(0.0), thick)
            line.release(); thick.release()
        }
        val closed = morph(text, Imgproc.MORPH_CLOSE, 19, 1)
        val rows = morph(closed, Imgproc.MORPH_OPEN, 5, 3)
        closed.release()
        val width = ink.cols()
        val out = ArrayList<Line>()
        components(rows, text, { _, _, w, h -> w >= 0.09 * width && h in 8..40 && w >= 6 * h }) { x, y, w, h, on ->
            val step = max(24, h * 3 / 2)
            val xs = ArrayList<Double>(); val ys = ArrayList<Double>()
            for (i in 0..w - step step step) {
                var n = 0; var sum = 0L
                for (j in 0 until h) for (c in i until i + step) if (on[j * w + c]) { n++; sum += j }
                if (n > step) { xs += x + i + step / 2 - 0.5; ys += y + sum.toDouble() / n }
            }
            if (xs.size >= 5) {
                smooth(xs.toDoubleArray(), ys.toDoubleArray(), expected = w / step, tolerance = 1.8, share = 0.4)?.let { out += it }
            }
        }
        rows.release(); text.release()
        return out
    }

    /** Лишає точки, що лежать на плавній кривій (кубічній); null — це не лінія (підпис, печатка). */
    private fun smooth(xs: DoubleArray, ys: DoubleArray, expected: Int, tolerance: Double, share: Double): Line? {
        val n = xs.size
        if (n < 5 || n < share * expected) return null
        val span = max(1.0, xs[n - 1] - xs[0])
        val t = DoubleArray(n) { (xs[it] - xs[0]) / span * 2 - 1 }
        var keep = BooleanArray(n) { true }
        var typical = 0.0
        repeat(4) {
            val c = cubic(t, ys, keep)
            val r = DoubleArray(n) { abs(c[0] + t[it] * (c[1] + t[it] * (c[2] + t[it] * c[3])) - ys[it]) }
            typical = r.filterIndexed { i, _ -> keep[i] }.sorted().let { it[it.size / 2] }
            val next = BooleanArray(n) { r[it] < max(tolerance, 2.5 * typical) }
            if (next.count { it } < 5) return null
            keep = next
        }
        val left = keep.count { it }
        if (typical > tolerance || left < 0.7 * n) return null
        val idx = (0 until n).filter { keep[it] }
        return Line(DoubleArray(left) { xs[idx[it]] }, DoubleArray(left) { ys[idx[it]] })
    }

    private fun cubic(t: DoubleArray, v: DoubleArray, use: BooleanArray): DoubleArray {
        val a = Array(4) { DoubleArray(5) }
        for (i in t.indices) {
            if (!use[i]) continue
            val p = doubleArrayOf(1.0, t[i], t[i] * t[i], t[i] * t[i] * t[i])
            for (r in 0..3) { for (c in 0..3) a[r][c] += p[r] * p[c]; a[r][4] += p[r] * v[i] }
        }
        for (r in 0..3) a[r][r] += 1e-6
        for (c in 0..3) for (r in 0..3) {
            if (r == c) continue
            val k = a[r][c] / a[c][c]
            for (j in c..4) a[r][j] -= k * a[c][j]
        }
        return DoubleArray(4) { a[it][4] / a[it][it] }
    }

    // ---------- Зміщення ----------

    /** Зміщення, що випрямляє лінії на [gray]; null — ліній замало. */
    private fun field(gray: Mat): Field? {
        val found = find(gray)
        if (found.horizontal.size + found.vertical.size < 2 && found.text.size < 4) return null
        val w = gray.cols(); val h = gray.rows()
        // Перша підгонка — всіма лініями; друга — без довіри тим, що в неї не вклались (рядок, на який
        // наїхав підпис чи печатка).
        var nodes = solve(found, w, h, null)
        nodes = solve(found, w, h, nodes)

        val cols = (w - 1) / CELL + 2; val rows = (h - 1) / CELL + 2
        val dx = FloatArray(cols * rows); val dy = FloatArray(cols * rows)
        for (j in 0 until rows) for (i in 0 until cols) {
            val x = (i * CELL).toDouble(); val y = (j * CELL).toDouble()
            // Вузли кажуть, куди піде точка знімка; потрібне навпаки — звідки прийде точка сторінки.
            var sx = x; var sy = y
            repeat(6) {
                val ex = node(nodes, N * N, sx, sy, w, h); val ey = node(nodes, 0, sx, sy, w, h)
                sx = x - ex; sy = y - ey
            }
            dx[j * cols + i] = (sx - x).toFloat()
            dy[j * cols + i] = (sy - y).toFloat()
        }
        return Field(cols, rows, dx, dy)
    }

    private class Cell(val k: Int, val u: Double, val v: Double)

    private fun cell(x: Double, y: Double, w: Int, h: Int): Cell {
        val gx = (x / (w - 1) * (N - 1)).coerceIn(0.0, N - 1 - 1e-6)
        val gy = (y / (h - 1) * (N - 1)).coerceIn(0.0, N - 1 - 1e-6)
        return Cell(gy.toInt() * N + gx.toInt(), gx - gx.toInt(), gy - gy.toInt())
    }

    private fun node(c: DoubleArray, offset: Int, x: Double, y: Double, w: Int, h: Int): Double {
        val q = cell(x, y, w, h)
        val k = offset + q.k
        return (1 - q.v) * ((1 - q.u) * c[k] + q.u * c[k + 1]) + q.v * ((1 - q.u) * c[k + N] + q.u * c[k + N + 1])
    }

    /**
     * Найменші квадрати: невідомі — зміщення вузлів (спершу всі dy, потім dx). Кожна лінія після
     * зміщення має лежати на одному рівні (на якому — байдуже: рівень виключено відніманням середнього).
     */
    private fun solve(found: Found, w: Int, h: Int, previous: DoubleArray?): DoubleArray {
        val half = N * N
        val size = 2 * half
        val m = DoubleArray(size * size)
        val b = DoubleArray(size)

        fun add(line: Line, offset: Int, base: Double) {
            val n = line.along.size
            val cells = Array(n) { i ->
                if (offset == 0) cell(line.along[i], line.across[i], w, h) else cell(line.across[i], line.along[i], w, h)
            }
            val mean = line.across.average()
            var weight = base
            if (previous != null) {
                val left = DoubleArray(n) { i ->
                    val x = if (offset == 0) line.along[i] else line.across[i]
                    val y = if (offset == 0) line.across[i] else line.along[i]
                    line.across[i] + node(previous, offset, x, y, w, h)
                }
                val level = left.average()
                val rms = kotlin.math.sqrt(left.sumOf { (it - level) * (it - level) } / n)
                weight *= 1 / (1 + (rms / 1.5) * (rms / 1.5))
            }
            val average = HashMap<Int, Double>()
            val idx = IntArray(4); val c = DoubleArray(4)
            for (i in 0 until n) {
                val q = cells[i]
                idx[0] = q.k; idx[1] = q.k + 1; idx[2] = q.k + N; idx[3] = q.k + N + 1
                c[0] = (1 - q.u) * (1 - q.v); c[1] = q.u * (1 - q.v); c[2] = (1 - q.u) * q.v; c[3] = q.u * q.v
                val value = -(line.across[i] - mean)
                for (r in 0..3) {
                    for (s in 0..3) m[(offset + idx[r]) * size + offset + idx[s]] += weight * c[r] * c[s]
                    b[offset + idx[r]] += weight * c[r] * value
                    average[idx[r]] = (average[idx[r]] ?: 0.0) + c[r] / n
                }
            }
            for ((r, vr) in average) for ((s, vs) in average) m[(offset + r) * size + offset + s] -= weight * n * vr * vs
        }
        found.horizontal.forEach { add(it, 0, 1.0) }
        found.vertical.forEach { add(it, half, 1.0) }
        found.text.forEach { add(it, 0, 0.35) }

        fun rule(weight: Double, vararg terms: Pair<Int, Double>) {
            for ((r, vr) in terms) for ((s, vs) in terms) m[r * size + s] += weight * vr * vs
        }
        val sx = (w - 1.0) / (N - 1); val sy = (h - 1.0) / (N - 1)
        for (j in 0 until N) for (i in 0 until N) {
            val k = j * N + i
            // Гладкість: другі похідні — якомога менші.
            for (o in intArrayOf(0, half)) {
                if (i in 1 until N - 1) rule(1.0, o + k - 1 to 1.0, o + k to -2.0, o + k + 1 to 1.0)
                if (j in 1 until N - 1) rule(1.0, o + k - N to 1.0, o + k to -2.0, o + k + N to 1.0)
                if (i < N - 1 && j < N - 1) rule(2.0, o + k to 1.0, o + k + N + 1 to 1.0, o + k + 1 to -1.0, o + k + N to -1.0)
                m[(o + k) * size + o + k] += 1e-3
            }
            // Перекіс — це поворот, а не скіс: горизонталі й вертикалі повертаються разом.
            if (i < N - 1 && j < N - 1) rule(0.02, k + 1 to 1.0, k to -1.0, half + k + N to sx / sy, half + k to -sx / sy)
        }
        val a = Mat(size, size, CvType.CV_64F).apply { put(0, 0, *m) }
        val right = Mat(size, 1, CvType.CV_64F).apply { put(0, 0, *b) }
        val x = Mat()
        val ok = Core.solve(a, right, x, Core.DECOMP_CHOLESKY)
        val out = DoubleArray(size)
        if (ok) x.get(0, 0, out)
        a.release(); right.release(); x.release()
        return out
    }
}
