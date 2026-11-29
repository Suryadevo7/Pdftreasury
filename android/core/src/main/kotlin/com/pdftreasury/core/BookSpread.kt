package com.pdftreasury.core

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Open-book photos: find the spine, split into left/right pages, flatten the
 * page curl and lighten the gutter shadow. Port of desktop/app/core/bookspread.py.
 */
object BookSpread {

    private fun rowFloats(m: Mat): FloatArray {
        val f = Mat(); m.convertTo(f, CvType.CV_32F)
        val out = FloatArray(f.total().toInt())
        f.get(0, 0, out)
        return out
    }

    /** Per-column brightness of the paper (80th percentile, ignoring top/bottom 10%). */
    private fun columnPaper(gray: Mat, pct: Double): FloatArray {
        val h = gray.rows(); val w = gray.cols()
        val band = gray.submat((h * 0.1).toInt(), max((h * 0.9).toInt(), (h * 0.1).toInt() + 1), 0, w)
        val buf = ByteArray(band.total().toInt())
        band.clone().get(0, 0, buf)
        val bh = band.rows()
        val col = FloatArray(w)
        val v = IntArray(bh)
        for (x in 0 until w) {
            for (y in 0 until bh) v[y] = buf[y * w + x].toInt() and 0xFF
            v.sort()
            col[x] = v[min(bh - 1, (pct / 100.0 * (bh - 1)).roundToInt())].toFloat()
        }
        return col
    }

    private fun smooth(a: FloatArray, k: Int): FloatArray {
        val m = Mat(1, a.size, CvType.CV_32F); m.put(0, 0, a)
        val o = Mat()
        Imgproc.GaussianBlur(m, o, Size(k.toDouble(), 1.0), 0.0)
        return rowFloats(o)
    }

    /** (x of the spine in full-resolution pixels, confidence 0..1). */
    fun findGutter(img: Mat, from: Double = 0.35, to: Double = 0.65): Pair<Int, Double> {
        val (small, s) = Scanner.resizeMax(Scanner.toGray(img), 1200)
        val w = small.cols()
        val col = smooth(columnPaper(small, 80.0), max(3, (w / 80) or 1))
        val lo = (w * from).toInt(); val hi = (w * to).toInt()
        var x = lo
        for (i in lo until hi) if (col[i] < col[x]) x = i
        val sides = (col.slice(0 until lo) + col.slice(hi until w)).sorted()
        val paper = if (sides.isEmpty()) 1f else max(1f, sides[sides.size / 2])
        val depth = (paper - col[x]) / paper
        val conf = (depth / 0.15).coerceIn(0.0, 1.0)
        if (conf < 0.2) x = w / 2
        return (x / s).roundToInt() to conf
    }

    /** (left page, right page, spine x). A thin strip at the spine is trimmed. */
    fun splitSpread(img: Mat, margin: Double = 0.01): Triple<Mat, Mat, Int> {
        val (x, _) = findGutter(img)
        val w = img.cols()
        val m = (w * margin).roundToInt()
        val left = img.submat(0, img.rows(), 0, max(1, x - m)).clone()
        val right = img.submat(0, img.rows(), min(w - 1, x + m), w).clone()
        return Triple(left, right, x)
    }

    /** Vertical displacement of the text lines across the width (pixels per
     *  column), tracked strip by strip from the centre; null if flat. */
    fun estimateCurl(gray: Mat, strips: Int = 24, maxShift: Double = 0.04): FloatArray? {
        val (small, s) = Scanner.resizeMax(gray, 1400)
        val h = small.rows(); val w = small.cols()
        val ink = Mat()
        Imgproc.threshold(small, ink, 0.0, 1.0, Imgproc.THRESH_BINARY_INV + Imgproc.THRESH_OTSU)
        if (Core.mean(ink).`val`[0] < 0.005) return null
        val sw = w / strips
        val profiles = Array(strips) { i ->
            val strip = ink.submat(0, h, i * sw, (i + 1) * sw)
            val red = Mat()
            Core.reduce(strip, red, 1, Core.REDUCE_SUM, CvType.CV_32F)
            val sm = Mat()
            Imgproc.GaussianBlur(red, sm, Size(1.0, 5.0), 1.5)
            rowFloats(sm)
        }
        val centers = DoubleArray(strips) { (it + 0.5) * sw }
        val sums = profiles.map { it.sum() }
        var refI = strips / 3
        for (i in strips / 3 until 2 * strips / 3) if (sums[i] > sums[refI]) refI = i
        // line period from the autocorrelation of the reference strip
        val r0 = profiles[refI].let { p -> val mu = p.average().toFloat(); FloatArray(h) { p[it] - mu } }
        fun ac(lag: Int): Double { var v = 0.0; for (y in 0 until h - lag) v += r0[y] * r0[y + lag]; return v }
        val ac0 = ac(0)
        var period = 0
        var prev = ac(3); var cur = ac(4)
        for (lag in 4 until min(h / 4, 400)) {
            val next = ac(lag + 1)
            if (cur > prev && cur >= next && cur > 0.2 * ac0) { period = lag; break }
            prev = cur; cur = next
        }
        val step = if (period > 0) max(2, (0.45 * period).toInt()) else max(2, (h * 0.01).toInt())
        fun bestShift(a: FloatArray, b: FloatArray, limit: Int): Int {
            val ma = a.average().toFloat(); val mb = b.average().toFloat()
            var bd = 0; var bv = Double.NEGATIVE_INFINITY
            for (d in -limit..limit) {
                var v = 0.0
                val y0 = max(0, -d); val y1 = min(h, h - d)
                for (y in y0 until y1) v += (a[y + d] - ma) * (b[y] - mb)
                if (v > bv) { bv = v; bd = d }
            }
            return bd
        }
        val ok = BooleanArray(strips) { sums[it] >= 0.2 * sums[refI] }
        val shift = HashMap<Int, Int>().apply { put(refI, 0) }
        for (dir in intArrayOf(-1, 1)) {
            var prevI = refI; var acc = 0
            var i = refI + dir
            while (i in 0 until strips) {
                if (ok[i]) { acc += bestShift(profiles[prevI], profiles[i], step); shift[i] = acc; prevI = i }
                i += dir
            }
        }
        if (shift.size < 6) return null
        val keys = shift.keys.sorted()
        val xs = keys.map { centers[it] }.toDoubleArray()
        val ys = keys.map { -shift[it]!!.toDouble() }.toDoubleArray()
        val ws = keys.map { sqrt(sums[it].toDouble()) }.toDoubleArray()
        if (ys.maxOf { abs(it) } > h * maxShift * 2) return null
        val coef = polyfit(xs, ys, ws, 3)
        val base = poly(coef, centers[refI])
        val curve = FloatArray(w) { (poly(coef, it.toDouble()) - base).toFloat() }
        if (curve.maxOf { abs(it) } < 1.5f) return null
        // to full resolution
        val full = FloatArray(gray.cols()) { x ->
            val sx = (x * s).coerceIn(0.0, w - 1.0)
            val i0 = sx.toInt(); val i1 = min(w - 1, i0 + 1); val t = (sx - i0).toFloat()
            ((curve[i0] * (1 - t) + curve[i1] * t) / s).toFloat()
        }
        return full
    }

    private fun poly(c: DoubleArray, x: Double): Double { var y = 0.0; for (k in c.indices.reversed()) y = y * x + c[k]; return y }

    /** Weighted least squares polynomial fit (coefficients low -> high degree). */
    private fun polyfit(x: DoubleArray, y: DoubleArray, w: DoubleArray, deg: Int): DoubleArray {
        val n = deg + 1
        val scale = x.maxOf { abs(it) }.takeIf { it > 0 } ?: 1.0
        val a = Array(n) { DoubleArray(n) }; val b = DoubleArray(n)
        for (i in x.indices) {
            val xi = x[i] / scale
            val pw = DoubleArray(2 * n) { 1.0 }
            for (k in 1 until 2 * n) pw[k] = pw[k - 1] * xi
            for (r in 0 until n) { b[r] += w[i] * w[i] * y[i] * pw[r]; for (c in 0 until n) a[r][c] += w[i] * w[i] * pw[r + c] }
        }
        // Gaussian elimination
        for (col in 0 until n) {
            var piv = col
            for (r in col + 1 until n) if (abs(a[r][col]) > abs(a[piv][col])) piv = r
            val t = a[col]; a[col] = a[piv]; a[piv] = t
            val tb = b[col]; b[col] = b[piv]; b[piv] = tb
            if (abs(a[col][col]) < 1e-12) continue
            for (r in 0 until n) if (r != col) {
                val f = a[r][col] / a[col][col]
                for (c in col until n) a[r][c] -= f * a[col][c]
                b[r] -= f * b[col]
            }
        }
        return DoubleArray(n) { k -> (if (abs(a[k][k]) < 1e-12) 0.0 else b[k] / a[k][k]) / Math.pow(scale, k.toDouble()) }
    }

    /** Straighten curved text lines (a few passes, each removes most of the rest). */
    fun dewarp(img: Mat): Mat {
        var cur = img
        repeat(3) {
            val curve = estimateCurl(Scanner.toGray(cur)) ?: return cur
            cur = applyCurve(cur, curve)
        }
        return cur
    }

    private fun applyCurve(img: Mat, curve: FloatArray): Mat {
        val h = img.rows(); val w = img.cols()
        val mapX = Mat(h, w, CvType.CV_32F); val mapY = Mat(h, w, CvType.CV_32F)
        val rx = FloatArray(w) { it.toFloat() }
        val ry = FloatArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) ry[x] = y + curve[x]
            mapX.put(y, 0, rx); mapY.put(y, 0, ry)
        }
        val out = Mat()
        val border = if (img.channels() == 1) Scalar(255.0) else Scalar(255.0, 255.0, 255.0)
        Imgproc.remap(img, out, mapX, mapY, Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, border)
        return out
    }

    /** Even out the dark shadow along the spine edge. side 'L' = spine on the right. */
    fun lightenGutter(img: Mat, side: Char): Mat {
        val gray = Scanner.toGray(img)
        val w = gray.cols()
        val col = smooth(columnPaper(gray, 85.0), max(3, (w / 40) or 1))
        val target = col.sorted()[w / 2]
        val gain = FloatArray(w) { x ->
            val g = (target / max(col[x], 1f)).coerceIn(1f, 3f)
            val ramp = if (side == 'L') x / (w - 1f) else 1f - x / (w - 1f)
            1f + (g - 1f) * ((ramp - 0.66f) / 0.34f).coerceIn(0f, 1f)
        }
        val gainRow = Mat(1, w, CvType.CV_32F); gainRow.put(0, 0, gain)
        val gainMat = Mat()
        Core.repeat(gainRow, img.rows(), 1, gainMat)
        val f = Mat(); img.convertTo(f, CvType.CV_32F)
        val gm = if (img.channels() == 3) Mat().also { Core.merge(listOf(gainMat, gainMat, gainMat), it) } else gainMat
        Core.multiply(f, gm, f)
        val out = Mat(); f.convertTo(out, img.type())
        return out
    }
}
