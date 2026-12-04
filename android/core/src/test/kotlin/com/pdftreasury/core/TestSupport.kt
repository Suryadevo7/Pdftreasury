package com.pdftreasury.core

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.Random

object TestSupport {
    init {
        nu.pattern.OpenCV.loadLocally()
    }

    fun ensureLoaded() = Unit

    val outDir: File by lazy {
        File(System.getProperty("testOutputDir") ?: "build/test-pdfs").also { it.mkdirs() }
    }

    private val WORDS = ("the quick brown fox jumps over lazy dog invoice payment total amount " +
        "contract agreement section clause party date signature account number address customer " +
        "service delivery order quantity price tax receipt report summary analysis result period " +
        "annual quarterly budget review approval manager department office meeting schedule").split(" ")

    /** Lines of pseudo text (seeded). */
    fun lines(seed: Long, n: Int, width: Int = 80): List<String> {
        val r = Random(seed)
        val out = mutableListOf<String>()
        var cur = ""
        while (out.size < n) {
            var w = WORDS[r.nextInt(WORDS.size)]
            if (r.nextDouble() < 0.08) w = (10 + r.nextInt(99990)).toString()
            if (cur.length + w.length + 1 > width) { out += cur; cur = w } else cur = "$cur $w".trim()
        }
        return out
    }

    /** A Letter page "printed" at 300 DPI (RGB), typed-document density. */
    fun textPage(seed: Long, dpi: Double = 300.0): Mat {
        val w = (8.5 * dpi).toInt(); val h = (11 * dpi).toInt()
        val img = Mat(h, w, CvType.CV_8UC3, Scalar(255.0, 255.0, 255.0))
        val s = dpi / 300.0
        Imgproc.putText(img, "Sample Document - Page $seed", Point(300 * s, 330 * s),
            Imgproc.FONT_HERSHEY_DUPLEX, 1.6 * s, Scalar(0.0, 0.0, 0.0), (3 * s).toInt().coerceAtLeast(1), Imgproc.LINE_AA)
        var y = 480 * s
        var n = 0
        for (line in lines(seed, 200)) {
            if (y > h - 300 * s) break
            Imgproc.putText(img, line, Point(300 * s, y), Imgproc.FONT_HERSHEY_COMPLEX_SMALL, 1.55 * s,
                Scalar(20.0, 20.0, 20.0), (2 * s).toInt().coerceAtLeast(1), Imgproc.LINE_AA)
            y += 58 * s; n++
            if (n % 6 == 0) y += 58 * s
        }
        return img
    }

    /** A detailed "photograph" (multi-scale noise + shapes), compresses badly. */
    fun photo(w: Int, h: Int, seed: Long = 7): Mat {
        val r = Random(seed)
        Core.setRNGSeed(seed.toInt())          // same pixels whatever ran before (randu uses OpenCV's global RNG)
        val acc = Mat(h, w, CvType.CV_32FC3, Scalar(0.0, 0.0, 0.0))
        for ((scale, amp) in listOf(64 to 90.0, 16 to 50.0, 4 to 40.0, 2 to 35.0, 1 to 40.0)) {
            val sw = maxOf(2, w / scale); val sh = maxOf(2, h / scale)
            val noise = Mat(sh, sw, CvType.CV_32FC3)
            Core.randu(noise, 0.0, amp)
            val big = Mat()
            Imgproc.resize(noise, big, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_CUBIC)
            Core.add(acc, big, acc)
        }
        repeat(40) {
            Imgproc.circle(acc, Point(r.nextInt(w).toDouble(), r.nextInt(h).toDouble()), 10 + r.nextInt(w / 8),
                Scalar(r.nextInt(255).toDouble(), r.nextInt(255).toDouble(), r.nextInt(255).toDouble()), 2 + r.nextInt(6))
        }
        val out = Mat()
        acc.convertTo(out, CvType.CV_8UC3)
        return out
    }

    /** Fake phone photo: a text page warped onto a dark textured table with a shadow. */
    fun phonePhoto(): Pair<Mat, List<Point>> {
        val W = 3024; val H = 4032
        val page = textPage(3, 220.0)
        val bg = photo(W, H, 17)
        Core.multiply(bg, Scalar(0.35, 0.35, 0.35), bg)
        Core.add(bg, Scalar(30.0, 30.0, 30.0), bg)
        val corners = listOf(Point(W * 0.16, H * 0.12), Point(W * 0.86, H * 0.15),
            Point(W * 0.92, H * 0.88), Point(W * 0.10, H * 0.85))
        val src = MatOfPoint2f(Point(0.0, 0.0), Point(page.cols() - 1.0, 0.0),
            Point(page.cols() - 1.0, page.rows() - 1.0), Point(0.0, page.rows() - 1.0))
        val m = Imgproc.getPerspectiveTransform(src, MatOfPoint2f(*corners.toTypedArray()))
        val warped = Mat()
        Imgproc.warpPerspective(page, warped, m, Size(W.toDouble(), H.toDouble()))
        val mask = Mat()
        Imgproc.warpPerspective(Mat(page.rows(), page.cols(), CvType.CV_8U, Scalar(255.0)), mask, m, Size(W.toDouble(), H.toDouble()))
        Core.compare(mask, Scalar(128.0), mask, Core.CMP_GT)
        warped.copyTo(bg, mask)
        // shadow gradient
        val shade = Mat(H, W, CvType.CV_32F)
        val row = FloatArray(W)
        for (y in 0 until H) {
            for (x in 0 until W) row[x] = (0.55 + 0.45 * ((x + 0.6 * y) / (W + 0.6 * H) * 1.6).coerceIn(0.0, 1.0)).toFloat()
            shade.put(y, 0, row)
        }
        val f = Mat(); bg.convertTo(f, CvType.CV_32FC3)
        val shade3 = Mat(); Core.merge(listOf(shade, shade, shade), shade3)
        Core.multiply(f, shade3, f)
        val out = Mat(); f.convertTo(out, CvType.CV_8UC3)
        return out to corners
    }

    fun scanned(raw: Mat, mode: ScanMode, dpi: Double = 300.0, rotation: Int = 0): ScannedPage {
        val s = Scanner.scanPage(raw, mode, dpi)
        return ScannedPage(s, rotation, ScannedPage.sizeFor(s.base, dpi))
    }
}
