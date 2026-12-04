package com.pdftreasury.core

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * "Document mode" auto-crop: finds the sheet of paper in a photo.
 *
 *  1. Candidate outlines from several views of the image (edges of the
 *     brightness and of the colour saturation, and bright-vs-dark / grey-vs-
 *     colourful segmentations), so white paper is found on dark, light,
 *     wooden or cluttered backgrounds.
 *  2. Every 4-corner candidate is scored: how much of each side lies on a
 *     real edge, how rectangular it looks, how different inside and outside
 *     are, and how big it is. Sides along the photo border count (page cut
 *     off by the frame).
 *  3. The winner's sides are refined on a sharper image: each side is fitted
 *     to the strongest edge points next to it, and the corners become the
 *     intersections of those lines (sub-pixel, no "staircase" corners).
 */
object DocDetect {
    /** corners: inside the photo (for editing). warpCorners: may lie outside
     *  when the page was cut off by the frame (for flattening). */
    data class Result(val corners: List<Point>, val found: Boolean, val confidence: Double, val warpCorners: List<Point> = corners)

    private const val WORK = 800          // candidate search size (long side, px)
    private const val REFINE = 2000       // refinement size

    private class Cand(val pts: List<Point>, var score: Double = 0.0, var support: Double = 0.0, var minSide: Double = 0.0, var contrast: Double = 0.0) {
        override fun toString() = "score %.3f support %.2f min %.2f contrast %.2f %s".format(score, support, minSide, contrast, pts.map { "(%.0f,%.0f)".format(it.x, it.y) })
    }

    /** Set in tests to see every candidate. */
    var debug: ((String) -> Unit)? = null

    fun detect(img: Mat): Result {
        val full = Scanner.fullImageCorners(img.cols(), img.rows())
        if (img.cols() < 32 || img.rows() < 32) return Result(full, false, 0.0)
        val (small, s) = Scanner.resizeMax(img, WORK)
        val w = small.cols(); val h = small.rows()
        val areaImg = w.toDouble() * h

        val gray = Scanner.toGray(small).clone()
        Imgproc.GaussianBlur(gray, gray, Size(5.0, 5.0), 0.0)
        val sat: Mat? = if (small.channels() == 3) {
            val hsv = Mat(); Imgproc.cvtColor(small, hsv, Imgproc.COLOR_RGB2HSV)
            val ch = ArrayList<Mat>(); Core.split(hsv, ch); hsv.release()
            ch[0].release(); ch[2].release()
            Imgproc.GaussianBlur(ch[1], ch[1], Size(5.0, 5.0), 0.0); ch[1]
        } else null

        // edge map used to measure support (thin, generous thresholds)
        val support = Mat()
        Imgproc.Canny(gray, support, 20.0, 60.0)
        sat?.let { val e = Mat(); Imgproc.Canny(it, e, 20.0, 60.0); Core.bitwise_or(support, e, support); e.release() }
        Imgproc.dilate(support, support, Mat.ones(3, 3, CvType.CV_8U))
        val supportPx = ByteArray(w * h).also { support.get(0, 0, it) }

        val maps = ArrayList<Pair<Mat, Boolean>>()    // map, isEdgeMap
        for ((lo, hi) in listOf(30.0 to 90.0, 60.0 to 180.0, 15.0 to 45.0)) {
            val e = Mat(); Imgproc.Canny(gray, e, lo, hi)
            Imgproc.dilate(e, e, Mat.ones(3, 3, CvType.CV_8U), Point(-1.0, -1.0), 2)
            maps += e to true
        }
        val otsu = Mat()
        Imgproc.threshold(gray, otsu, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
        maps += clean(otsu) to false
        if (sat != null) {
            val e = Mat(); Imgproc.Canny(sat, e, 20.0, 60.0)
            Imgproc.dilate(e, e, Mat.ones(3, 3, CvType.CV_8U), Point(-1.0, -1.0), 2)
            maps += e to true
            val lowSat = Mat()
            Imgproc.threshold(sat, lowSat, 0.0, 255.0, Imgproc.THRESH_BINARY_INV + Imgproc.THRESH_OTSU)
            maps += clean(lowSat) to false
            // bright AND grey = paper
            val paper = Mat(); Core.bitwise_and(otsu, lowSat, paper)
            maps += clean(paper) to false
        }

        val cands = ArrayList<Cand>()
        for ((m, isEdge) in maps) {
            val contours = ArrayList<MatOfPoint>()
            Imgproc.findContours(m, contours, Mat(), if (isEdge) Imgproc.RETR_LIST else Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            for (c in contours.sortedByDescending { Imgproc.contourArea(it) }.take(10)) {
                if (Imgproc.contourArea(c) < 0.08 * areaImg) break
                quadsOf(c, w, h).forEach { cands += Cand(it) }
            }
            m.release()
        }

        for (c in cands) score(c, w, h, supportPx, gray, sat)
        debug?.let { d -> cands.sortedByDescending { it.score }.take(8).forEach { d("  $it") } }
        val best = cands.filter { it.score > 0 }.maxByOrNull { it.score }
        gray.release(); sat?.release(); support.release()
        if (best == null || best.support < 0.55 || best.minSide < 0.3) return Result(full, false, best?.score ?: 0.0)

        val coarse = best.pts.map { Point(it.x / s, it.y / s) }
        val refined = Scanner.orderCorners(refine(img, coarse))
        val corners = refined.map { Point(it.x.coerceIn(0.0, img.cols() - 1.0), it.y.coerceIn(0.0, img.rows() - 1.0)) }
        return Result(corners, true, best.score.coerceAtMost(1.0), refined)
    }

    private fun clean(bin: Mat): Mat {
        Imgproc.morphologyEx(bin, bin, Imgproc.MORPH_CLOSE, Mat.ones(9, 9, CvType.CV_8U))
        Imgproc.morphologyEx(bin, bin, Imgproc.MORPH_OPEN, Mat.ones(7, 7, CvType.CV_8U))
        return bin
    }

    /** Four-corner outlines for a contour (via its convex hull). */
    private fun quadsOf(c: MatOfPoint, w: Int, h: Int): List<List<Point>> {
        val idx = MatOfInt(); Imgproc.convexHull(c, idx)
        val pts = c.toArray(); val hull = idx.toArray().map { pts[it] }
        if (hull.size < 4) return emptyList()
        val out = ArrayList<List<Point>>()
        val h2f = MatOfPoint2f(*hull.toTypedArray())
        val peri = Imgproc.arcLength(h2f, true)
        var poly: Array<Point>? = null
        for (eps in doubleArrayOf(0.004, 0.007, 0.01, 0.015, 0.02, 0.03, 0.04, 0.05, 0.065, 0.08, 0.1)) {
            val approx = MatOfPoint2f()
            Imgproc.approxPolyDP(h2f, approx, eps * peri, true)
            val a = approx.toArray()
            if (a.size == 4) { out += Scanner.orderCorners(a.toList()); break }
            if (a.size < 4) break
            if (a.size <= 8 && poly == null) poly = a
        }
        // a corner cut off by the photo frame: drop the sides lying on the frame,
        // keep the 4 longest real sides and extend them to meet outside the photo
        val pg = poly ?: return out
        val n = pg.size
        fun len(i: Int) = hypot(pg[(i + 1) % n].x - pg[i].x, pg[(i + 1) % n].y - pg[i].y)
        val real = (0 until n).filter { !onBorder(pg[it], pg[(it + 1) % n], w, h) }
        if (real.size < 4) return out
        val keep = real.sortedByDescending { len(it) }.take(4).sorted()
        val quad = (0 until 4).mapNotNull { k ->
            val i = keep[k]; val j = keep[(k + 1) % 4]
            lineX(pg[i], pg[(i + 1) % n], pg[j], pg[(j + 1) % n])
        }
        if (quad.size == 4 && quad.all { it.x > -w && it.x < 2.0 * w && it.y > -h && it.y < 2.0 * h })
            runCatching { out += Scanner.orderCorners(quad) }
        return out
    }

    private fun lineX(a1: Point, a2: Point, b1: Point, b2: Point): Point? {
        val d = (a2.x - a1.x) * (b2.y - b1.y) - (a2.y - a1.y) * (b2.x - b1.x)
        if (abs(d) < 1e-9) return null
        val t = ((b1.x - a1.x) * (b2.y - b1.y) - (b1.y - a1.y) * (b2.x - b1.x)) / d
        return Point(a1.x + (a2.x - a1.x) * t, a1.y + (a2.y - a1.y) * t)
    }

    private fun angle(a: Point, b: Point, c: Point): Double {        // angle at b, degrees
        val v1x = a.x - b.x; val v1y = a.y - b.y; val v2x = c.x - b.x; val v2y = c.y - b.y
        val d = hypot(v1x, v1y) * hypot(v2x, v2y)
        if (d == 0.0) return 0.0
        return Math.toDegrees(acos(((v1x * v2x + v1y * v2y) / d).coerceIn(-1.0, 1.0)))
    }

    private fun onBorder(a: Point, b: Point, w: Int, h: Int): Boolean {
        val t = 4.0
        return (a.x < t && b.x < t) || (a.y < t && b.y < t) || (a.x > w - 1 - t && b.x > w - 1 - t) || (a.y > h - 1 - t && b.y > h - 1 - t)
    }

    private fun score(c: Cand, w: Int, h: Int, edges: ByteArray, gray: Mat, sat: Mat?) {
        val p = c.pts
        val area = Imgproc.contourArea(MatOfPoint2f(*p.toTypedArray())) / (w.toDouble() * h)
        if (area < 0.08 || area > 0.985) return
        val angles = (0 until 4).map { angle(p[(it + 3) % 4], p[it], p[(it + 1) % 4]) }
        if (angles.any { it < 45 || it > 135 }) return
        val angScore = 1.0 - angles.sumOf { abs(it - 90) } / 4 / 60.0
        // edge support per side
        val border = (0 until 4).count { onBorder(p[it], p[(it + 1) % 4], w, h) }
        if (border > 2) return                          // mostly photo frame: not a page
        val sides = (0 until 4).map { i ->
            val a = p[i]; val b = p[(i + 1) % 4]
            if (onBorder(a, b, w, h)) return@map 0.6
            var hit = 0; var inside = 0; val n = 40
            for (k in 0 until n) {
                val t = 0.08 + 0.84 * k / (n - 1)
                val x = (a.x + (b.x - a.x) * t).roundToInt(); val y = (a.y + (b.y - a.y) * t).roundToInt()
                if (x !in 2 until w - 2 || y !in 2 until h - 2) continue      // outside the photo: no evidence either way
                inside++
                if (edges[y * w + x] != 0.toByte()) hit++
            }
            if (inside < n * 0.3) 0.0 else hit.toDouble() / inside
        }
        c.support = sides.average(); c.minSide = sides.min()
        // inside vs just-outside contrast (brightness + colourfulness)
        val mask = Mat.zeros(h, w, CvType.CV_8U)
        Imgproc.fillConvexPoly(mask, MatOfPoint(*p.map { Point(it.x, it.y) }.toTypedArray()), Scalar(255.0))
        val inner = Mat(); Imgproc.erode(mask, inner, Mat.ones(15, 15, CvType.CV_8U))
        val outer = Mat(); Imgproc.dilate(mask, outer, Mat.ones(25, 25, CvType.CV_8U)); Core.subtract(outer, mask, outer)
        var contrast = 0.0
        if (Core.countNonZero(inner) > 0 && Core.countNonZero(outer) > 0) {
            contrast = abs(Core.mean(gray, inner).`val`[0] - Core.mean(gray, outer).`val`[0]) / 255.0
            if (sat != null) contrast += abs(Core.mean(sat, inner).`val`[0] - Core.mean(sat, outer).`val`[0]) / 255.0
        } else contrast = 0.15            // the page fills the frame: nothing outside to compare
        mask.release(); inner.release(); outer.release()
        if (contrast < 0.04) return       // inside looks like outside: wood grain, tiles, not a sheet
        c.contrast = contrast
        c.score = sqrt(area) * (0.25 + 0.75 * c.support) * (0.3 + 0.7 * c.minSide) * angScore * min(1.0, 0.35 + 4 * contrast)
    }

    /**
     * Fit each side to the strongest nearby edge on a sharper image; corners
     * = intersections of the fitted lines. Falls back per corner when a fit
     * is not trustworthy.
     */
    private fun refine(img: Mat, coarse: List<Point>): List<Point> {
        val (mid, s) = Scanner.resizeMax(img, REFINE)
        val g = Scanner.toGray(mid).clone()
        Imgproc.GaussianBlur(g, g, Size(3.0, 3.0), 0.0)
        val w = g.cols(); val h = g.rows()
        val px = ByteArray(w * h).also { g.get(0, 0, it) }
        g.release(); if (mid !== img) mid.release()
        fun at(x: Double, y: Double): Double {
            val xi = x.toInt().coerceIn(0, w - 2); val yi = y.toInt().coerceIn(0, h - 2)
            val fx = (x - xi).coerceIn(0.0, 1.0); val fy = (y - yi).coerceIn(0.0, 1.0)
            fun v(xx: Int, yy: Int) = (px[yy * w + xx].toInt() and 0xFF).toDouble()
            return v(xi, yi) * (1 - fx) * (1 - fy) + v(xi + 1, yi) * fx * (1 - fy) + v(xi, yi + 1) * (1 - fx) * fy + v(xi + 1, yi + 1) * fx * fy
        }
        val c = Scanner.orderCorners(coarse).map { Point(it.x * s, it.y * s) }
        val diag = hypot(w.toDouble(), h.toDouble())
        val r = max(6.0, 0.012 * diag)
        val lines = ArrayList<DoubleArray?>()        // (vx, vy, x0, y0) per side, null = keep coarse
        for (i in 0 until 4) {
            val a = c[i]; val b = c[(i + 1) % 4]
            if (onBorder(a, b, w, h)) { lines += null; continue }
            val len = hypot(b.x - a.x, b.y - a.y)
            val nx = -(b.y - a.y) / len; val ny = (b.x - a.x) / len
            val pts = ArrayList<Point>(); val strengths = ArrayList<Double>()
            val n = 80
            for (k in 0 until n) {
                val t = 0.06 + 0.88 * k / (n - 1)
                val x0 = a.x + (b.x - a.x) * t; val y0 = a.y + (b.y - a.y) * t
                if (x0 < r || y0 < r || x0 > w - 1 - r || y0 > h - 1 - r) continue
                var bestD = 0.0; var bestT = 0.0
                var d = -r
                while (d <= r) {
                    val g1 = at(x0 + nx * (d + 1), y0 + ny * (d + 1)); val g0 = at(x0 + nx * (d - 1), y0 + ny * (d - 1))
                    val grad = abs(g1 - g0)
                    if (grad > bestD) { bestD = grad; bestT = d }
                    d += 0.5
                }
                if (bestD > 12) { pts += Point(x0 + nx * bestT, y0 + ny * bestT); strengths += bestD }
            }
            if (pts.size < n / 4) { lines += null; continue }
            val line = Mat()
            Imgproc.fitLine(MatOfPoint2f(*pts.toTypedArray()), line, Imgproc.DIST_HUBER, 0.0, 0.01, 0.01)
            val f = FloatArray(4); line.get(0, 0, f)
            lines += DoubleArray(4) { f[it].toDouble() }
        }
        fun intersect(l1: DoubleArray, l2: DoubleArray): Point? {
            val (vx1, vy1, x1, y1) = l1.toList(); val (vx2, vy2, x2, y2) = l2.toList()
            val den = vx1 * vy2 - vy1 * vx2
            if (abs(den) < 1e-6) return null
            val t = ((x2 - x1) * vy2 - (y2 - y1) * vx2) / den
            return Point(x1 + vx1 * t, y1 + vy1 * t)
        }
        // corner i is between side i-1 (ending at i) and side i (starting at i)
        val out = (0 until 4).map { i ->
            val prev = lines[(i + 3) % 4]; val next = lines[i]
            val p = if (prev != null && next != null) intersect(prev, next) else null
            if (p != null && hypot(p.x - c[i].x, p.y - c[i].y) <= 2 * r) p else c[i]
        }
        return out.map { Point(it.x / s, it.y / s) }
    }
}
