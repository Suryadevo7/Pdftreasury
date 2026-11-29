package com.pdftreasury.core

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The "scan" step: turn a raw page render or phone photo into a clean scan.
 * Port of desktop/app/scanner.py. Colour images are RGB (3 channels), gray
 * images are 1 channel, bi-level images are 1 channel 0 (ink) / 255 (paper).
 */
enum class ScanMode(val label: String) {
    BW("B&W Document"), GRAY("Grayscale"), COLOR("Color");

    companion object {
        fun fromName(s: String?): ScanMode = entries.firstOrNull { it.name == s } ?: BW
    }
}

class ScanResult(val base: Mat, val mode: ScanMode, val dpi: Double, val skewAngle: Double) {
    /** Final pixels at [dpi] (never above the base DPI). B&W is thresholded
     *  *after* resampling, from the gray base - never from a 1-bit image. */
    fun render(dpi: Double = this.dpi): Mat {
        val d = min(dpi, this.dpi)
        val img = Scanner.resizeToDpi(base, this.dpi, d)
        if (mode == ScanMode.BW) return Scanner.binarize(img, d)
        // callers may release() what they get, so never hand out the base itself
        return if (img === base) base.clone() else img
    }
}

object Scanner {
    const val BASE_DPI = 300.0
    const val A4_LONG_IN = 11.69

    // ---- helpers ----------------------------------------------------------
    fun toGray(img: Mat): Mat {
        if (img.channels() == 1) return img
        val g = Mat()
        Imgproc.cvtColor(img, g, if (img.channels() == 4) Imgproc.COLOR_RGBA2GRAY else Imgproc.COLOR_RGB2GRAY)
        return g
    }

    fun toRgb(img: Mat): Mat {
        return when (img.channels()) {
            3 -> img
            4 -> Mat().also { Imgproc.cvtColor(img, it, Imgproc.COLOR_RGBA2RGB) }
            else -> Mat().also { Imgproc.cvtColor(img, it, Imgproc.COLOR_GRAY2RGB) }
        }
    }

    /** Downscale so the longest side is <= maxSide. Never upscales. */
    fun resizeMax(img: Mat, maxSide: Int): Pair<Mat, Double> {
        val s = min(1.0, maxSide / max(img.rows(), img.cols()).toDouble())
        if (s >= 1.0) return img to 1.0
        val out = Mat()
        Imgproc.resize(img, out, Size(max(1.0, (img.cols() * s).roundToInt().toDouble()),
            max(1.0, (img.rows() * s).roundToInt().toDouble())), 0.0, 0.0, Imgproc.INTER_AREA)
        return out to s
    }

    /** Resample from srcDpi to dstDpi. Never upscales. */
    fun resizeToDpi(img: Mat, srcDpi: Double, dstDpi: Double): Mat {
        if (dstDpi >= srcDpi - 1e-6) return img
        val s = dstDpi / srcDpi
        val out = Mat()
        Imgproc.resize(img, out, Size(max(1.0, Math.round(img.cols() * s).toDouble()),
            max(1.0, Math.round(img.rows() * s).toDouble())), 0.0, 0.0, Imgproc.INTER_AREA)
        return out
    }

    /** Rotate clockwise by 90 degrees * quarterTurns. */
    fun rotate90(img: Mat, quarterTurns: Int): Mat {
        val k = ((quarterTurns % 4) + 4) % 4
        if (k == 0) return img
        val out = Mat()
        Core.rotate(img, out, when (k) {
            1 -> Core.ROTATE_90_CLOCKWISE
            2 -> Core.ROTATE_180
            else -> Core.ROTATE_90_COUNTERCLOCKWISE
        })
        return out
    }

    // ---- document edges + perspective warp --------------------------------
    /** Order 4 points as top-left, top-right, bottom-right, bottom-left. */
    fun orderCorners(pts: List<Point>): List<Point> {
        require(pts.size == 4)
        val tl = pts.minBy { it.x + it.y }
        val br = pts.maxBy { it.x + it.y }
        val tr = pts.minBy { it.y - it.x }
        val bl = pts.maxBy { it.y - it.x }
        return listOf(tl, tr, br, bl)
    }

    fun fullImageCorners(w: Int, h: Int): List<Point> = listOf(
        Point(0.0, 0.0), Point(w - 1.0, 0.0), Point(w - 1.0, h - 1.0), Point(0.0, h - 1.0))

    /** Returns (corners in full-resolution pixels, found). */
    fun detectDocumentCorners(img: Mat): Pair<List<Point>, Boolean> {
        val (small, s) = resizeMax(img, 1000)
        val gray = toGray(small).clone()
        Imgproc.GaussianBlur(gray, gray, Size(5.0, 5.0), 0.0)
        val areaImg = gray.rows().toDouble() * gray.cols()

        val edges = Mat()
        Imgproc.Canny(gray, edges, 50.0, 150.0)
        Imgproc.dilate(edges, edges, Mat.ones(3, 3, CvType.CV_8U), Point(-1.0, -1.0), 2)
        val otsu = Mat()
        Imgproc.threshold(gray, otsu, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
        Imgproc.morphologyEx(otsu, otsu, Imgproc.MORPH_CLOSE, Mat.ones(9, 9, CvType.CV_8U))

        val candidates = mutableListOf<Pair<Double, List<Point>>>()
        for (emap in listOf(edges, otsu)) {
            val contours = mutableListOf<MatOfPoint>()
            Imgproc.findContours(emap, contours, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            for (c in contours.sortedByDescending { Imgproc.contourArea(it) }.take(5)) {
                val area = Imgproc.contourArea(c)
                if (area < 0.2 * areaImg) continue
                val c2f = MatOfPoint2f(*c.toArray())
                val peri = Imgproc.arcLength(c2f, true)
                var found = false
                for (eps in doubleArrayOf(0.02, 0.03, 0.05)) {
                    val approx = MatOfPoint2f()
                    Imgproc.approxPolyDP(c2f, approx, eps * peri, true)
                    val pts = approx.toArray()
                    if (pts.size == 4 && Imgproc.isContourConvex(MatOfPoint(*pts))) {
                        candidates += Imgproc.contourArea(approx) to pts.toList()
                        found = true
                        break
                    }
                }
                if (!found && area > 0.3 * areaImg) {
                    val rect = Imgproc.minAreaRect(c2f)
                    val box = arrayOfNulls<Point>(4)
                    rect.points(box)
                    candidates += area * 0.9 to box.map { it!! }
                }
            }
        }
        val good = candidates.filter { it.first <= 0.98 * areaImg }
        if (good.isEmpty()) return fullImageCorners(img.cols(), img.rows()) to false
        val best = good.maxBy { it.first }.second
        val corners = orderCorners(best.map { Point(it.x / s, it.y / s) }).map {
            Point(it.x.coerceIn(0.0, img.cols() - 1.0), it.y.coerceIn(0.0, img.rows() - 1.0))
        }
        return corners to true
    }

    /** Perspective-flatten the quad given by corners (TL, TR, BR, BL). */
    fun warpDocument(img: Mat, corners: List<Point>): Mat {
        val c = orderCorners(corners)
        val (tl, tr, br, bl) = c
        val w = max(16, max(dist(tr, tl), dist(br, bl)).roundToInt())
        val h = max(16, max(dist(bl, tl), dist(br, tr)).roundToInt())
        val src = MatOfPoint2f(*c.toTypedArray())
        val dst = MatOfPoint2f(Point(0.0, 0.0), Point(w - 1.0, 0.0), Point(w - 1.0, h - 1.0), Point(0.0, h - 1.0))
        val m = Imgproc.getPerspectiveTransform(src, dst)
        val out = Mat()
        Imgproc.warpPerspective(img, out, m, Size(w.toDouble(), h.toDouble()), Imgproc.INTER_CUBIC, Core.BORDER_REPLICATE)
        // trim a hair off each edge so no sliver of table survives
        val inset = (0.006 * min(w, h)).roundToInt()
        if (inset > 0 && w > 4 * inset && h > 4 * inset) {
            return out.submat(inset, h - inset, inset, w - inset).clone()
        }
        return out
    }

    private fun dist(a: Point, b: Point) = hypot(a.x - b.x, a.y - b.y)

    /** Flatten a photo; normalise to <= 300 DPI on an A4-long-side page.
     *  Returns (image, effective dpi). Only ever downscales. */
    fun photoToPage(img: Mat, corners: List<Point>?): Pair<Mat, Double> {
        val flat = if (corners != null) warpDocument(img, corners) else img
        val longPx = max(flat.rows(), flat.cols())
        val targetLong = (A4_LONG_IN * BASE_DPI).toInt()
        if (longPx > targetLong) return resizeMax(flat, targetLong).first to BASE_DPI
        return flat to longPx / A4_LONG_IN
    }

    // ---- deskew -----------------------------------------------------------
    /** Skew in degrees (rotate CCW by this to fix), projection-profile search. */
    fun estimateSkew(gray: Mat, maxAngle: Double = 8.0): Double {
        val (small, _) = resizeMax(gray, 1200)
        val bw = Mat()
        Imgproc.threshold(small, bw, 0.0, 255.0, Imgproc.THRESH_BINARY_INV + Imgproc.THRESH_OTSU)
        if (Core.mean(bw).`val`[0] < 0.5) return 0.0
        val center = Point(bw.cols() / 2.0, bw.rows() / 2.0)
        val rot = Mat()
        val prof = Mat()
        val mean = org.opencv.core.MatOfDouble()
        val std = org.opencv.core.MatOfDouble()
        fun score(angle: Double): Double {
            val m = Imgproc.getRotationMatrix2D(center, angle, 1.0)
            Imgproc.warpAffine(bw, rot, m, bw.size(), Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, Scalar(0.0))
            Core.reduce(rot, prof, 1, Core.REDUCE_SUM, CvType.CV_64F)
            Core.meanStdDev(prof, mean, std)
            val sd = std.toArray()[0]
            return sd * sd
        }
        var best = 0.0
        var bestS = score(0.0)
        for ((step, span) in listOf(1.0 to maxAngle, 0.2 to 1.0, 0.05 to 0.2)) {
            val c = best
            var a = c - span
            while (a <= c + span + 1e-9) {
                val s = score(a)
                if (s > bestS) { bestS = s; best = a }
                a += step
            }
        }
        return best
    }

    fun rotateBound(img: Mat, angle: Double): Mat {
        val m = Imgproc.getRotationMatrix2D(Point(img.cols() / 2.0, img.rows() / 2.0), angle, 1.0)
        val out = Mat()
        Imgproc.warpAffine(img, out, m, img.size(), Imgproc.INTER_CUBIC, Core.BORDER_CONSTANT,
            Scalar(255.0, 255.0, 255.0))
        return out
    }

    fun deskew(img: Mat): Pair<Mat, Double> {
        val angle = estimateSkew(toGray(img))
        if (abs(angle) < 0.1) return img to 0.0
        return rotateBound(img, angle) to angle
    }

    // ---- lighting / contrast ---------------------------------------------
    private fun background(channel: Mat): Mat {
        val (small, _) = resizeMax(channel, 800)
        val k = max(3, (min(small.rows(), small.cols()) / 60.0).roundToInt() or 1)
        val bg = Mat()
        Imgproc.dilate(small, bg, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(k.toDouble(), k.toDouble())))
        Imgproc.medianBlur(bg, bg, max(3, (k * 3) or 1))
        Imgproc.GaussianBlur(bg, bg, Size(0.0, 0.0), k.toDouble())
        val full = Mat()
        Imgproc.resize(bg, full, channel.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
        Core.max(full, Scalar(1.0), full)
        return full
    }

    /** Background division: shadows and uneven light become flat white paper. */
    fun removeShadows(img: Mat): Mat {
        val chans = mutableListOf<Mat>()
        Core.split(img, chans)
        val out = chans.map { ch ->
            val bg = background(ch)
            val f = Mat(); val b = Mat(); val r = Mat()
            ch.convertTo(f, CvType.CV_32F)
            bg.convertTo(b, CvType.CV_32F)
            Core.divide(f, b, r, 255.0)
            val u = Mat()
            r.convertTo(u, CvType.CV_8U)   // saturating
            u
        }
        if (out.size == 1) return out[0]
        val merged = Mat()
        Core.merge(out, merged)
        return merged
    }

    private fun percentile(gray: Mat, pct: Double): Double {
        val n = gray.total().toInt()
        val buf = ByteArray(n)
        val cont = if (gray.isContinuous) gray else gray.clone()
        cont.get(0, 0, buf)
        val hist = IntArray(256)
        for (b in buf) hist[b.toInt() and 0xFF]++
        val target = pct / 100.0 * (n - 1)
        var acc = 0L
        for (v in 0 until 256) {
            acc += hist[v]
            if (acc > target) return v.toDouble()
        }
        return 255.0
    }

    /** Stretch: darkest ink -> black, paper -> pure white. */
    fun boostContrast(img: Mat, lowPct: Double = 1.0, whitePoint: Int = 235): Mat {
        val lo = min(percentile(toGray(img), lowPct), 120.0)
        val hi = whitePoint.toDouble()
        if (hi - lo < 10) return img
        val lut = Mat(1, 256, CvType.CV_8U)
        val data = ByteArray(256)
        for (i in 0 until 256) {
            val v = ((i - lo) * 255.0 / (hi - lo)).coerceIn(0.0, 255.0)
            data[i] = (255.0 * (v / 255.0).pow(1.1)).toInt().coerceIn(0, 255).toByte()
        }
        lut.put(0, 0, data)
        val out = Mat()
        Core.LUT(img, lut, out)
        return out
    }

    // ---- mode specific finishing -----------------------------------------
    /** Sauvola adaptive threshold -> 255 = paper, 0 = ink. */
    fun sauvola(gray: Mat, dpi: Double = BASE_DPI, k: Double = 0.2, r: Double = 128.0): Mat {
        val win = max(7, (25 * dpi / 300.0).roundToInt() or 1).toDouble()
        val g = Mat(); gray.convertTo(g, CvType.CV_32F)
        val mean = Mat(); val sq = Mat(); val g2 = Mat()
        Imgproc.boxFilter(g, mean, CvType.CV_32F, Size(win, win), Point(-1.0, -1.0), true, Core.BORDER_REPLICATE)
        Core.multiply(g, g, g2)
        Imgproc.boxFilter(g2, sq, CvType.CV_32F, Size(win, win), Point(-1.0, -1.0), true, Core.BORDER_REPLICATE)
        val m2 = Mat(); Core.multiply(mean, mean, m2)
        val variance = Mat(); Core.subtract(sq, m2, variance)
        Core.max(variance, Scalar(0.0), variance)
        val std = Mat(); Core.sqrt(variance, std)
        // thresh = mean * (1 + k*(std/r - 1)) = mean * ((1-k) + (k/r)*std)
        val t = Mat()
        std.convertTo(t, CvType.CV_32F, k / r, 1.0 - k)
        Core.multiply(mean, t, t)
        val white = Mat()
        Core.compare(g, t, white, Core.CMP_GT)
        return white
    }

    /** Remove isolated ink specks of <= maxArea pixels. */
    fun despeckle(white: Mat, maxArea: Int): Mat {
        if (maxArea <= 0) return white
        val ink = Mat()
        Core.bitwise_not(white, ink)
        val labels = Mat(); val stats = Mat(); val cent = Mat()
        val n = Imgproc.connectedComponentsWithStats(ink, labels, stats, cent, 8, CvType.CV_32S)
        if (n <= 1) return white
        val areas = IntArray(n * stats.cols())
        stats.get(0, 0, areas)
        val small = BooleanArray(n) { i -> i != 0 && areas[i * stats.cols() + Imgproc.CC_STAT_AREA] <= maxArea }
        if (small.none { it }) return white
        val lab = IntArray(labels.total().toInt())
        labels.get(0, 0, lab)
        val px = ByteArray(white.total().toInt())
        white.get(0, 0, px)
        for (i in lab.indices) if (small[lab[i]]) px[i] = 255.toByte()
        val out = Mat(white.rows(), white.cols(), CvType.CV_8U)
        out.put(0, 0, px)
        return out
    }

    fun binarize(gray: Mat, dpi: Double): Mat =
        despeckle(sauvola(gray, dpi), (2 * (dpi / 300.0).pow(2)).roundToInt())

    fun finishGray(gray: Mat): Mat {
        val out = Mat()
        Imgproc.medianBlur(gray, out, 3)
        val mask = Mat()
        Core.compare(out, Scalar(245.0), mask, Core.CMP_GT)
        out.setTo(Scalar(255.0), mask)
        return out
    }

    fun finishColor(rgb: Mat): Mat {
        val out = if (max(rgb.rows(), rgb.cols()) <= 4000) {
            Mat().also { Imgproc.bilateralFilter(rgb, it, 5, 20.0, 5.0) }
        } else rgb.clone()
        val ch = mutableListOf<Mat>()
        Core.split(out, ch)
        val mn = Mat()
        Core.min(ch[0], ch[1], mn)
        Core.min(mn, ch[2], mn)
        val mask = Mat()
        Core.compare(mn, Scalar(240.0), mask, Core.CMP_GT)
        out.setTo(Scalar(255.0, 255.0, 255.0), mask)
        return out
    }

    /** Run the scan pipeline on a raw RGB (or gray) page image. */
    fun scanPage(raw: Mat, mode: ScanMode, dpi: Double = BASE_DPI, doDeskew: Boolean = true): ScanResult {
        var img = if (mode == ScanMode.COLOR) toRgb(raw) else toGray(raw)
        var angle = 0.0
        if (doDeskew) {
            val r = deskew(img); img = r.first; angle = r.second
        }
        img = removeShadows(img)
        img = boostContrast(img)
        img = when (mode) {
            ScanMode.GRAY -> finishGray(img)
            ScanMode.COLOR -> finishColor(toRgb(img))
            ScanMode.BW -> img
        }
        return ScanResult(img, mode, dpi, angle)
    }

}
