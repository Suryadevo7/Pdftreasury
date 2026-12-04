package com.pdftreasury.core

import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.Random
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Auto-crop ("document mode") on photos with different backgrounds. */
class DetectTest {
    companion object {
        @BeforeClass @JvmStatic fun load() { TestSupport.ensureLoaded(); DocDetect.debug = { println(it) } }
        const val W = 3024
        const val H = 4032
        val QUAD = listOf(Point(W * 0.16, H * 0.12), Point(W * 0.86, H * 0.15), Point(W * 0.92, H * 0.88), Point(W * 0.10, H * 0.85))
    }

    private fun background(kind: String): Mat {
        val r = Random(11)
        return when (kind) {
            "dark" -> TestSupport.photo(W, H, 17).also { Core.multiply(it, Scalar(0.35, 0.35, 0.35), it); Core.add(it, Scalar(30.0, 30.0, 30.0), it) }
            "light" -> Mat(H, W, CvType.CV_8UC3, Scalar(206.0, 200.0, 190.0))       // pale desk, low contrast
            "wood" -> {
                val m = Mat(H, W, CvType.CV_8UC3)
                val row = ByteArray(W * 3)
                for (y in 0 until H) {
                    for (x in 0 until W) {
                        val v = 25 * sin(y / 23.0 + 3 * sin(x / 410.0)) + 10 * sin(y / 5.0)
                        row[3 * x] = (165 + v).toInt().coerceIn(0, 255).toByte()
                        row[3 * x + 1] = (110 + v * 0.7).toInt().coerceIn(0, 255).toByte()
                        row[3 * x + 2] = (60 + v * 0.4).toInt().coerceIn(0, 255).toByte()
                    }
                    m.put(y, 0, row)
                }
                m
            }
            "clutter" -> Mat(H, W, CvType.CV_8UC3, Scalar(150.0, 150.0, 155.0)).also { m ->
                repeat(14) {
                    val x = r.nextInt(W - 400); val y = r.nextInt(H - 400)
                    Imgproc.rectangle(m, Rect(x, y, 150 + r.nextInt(500), 150 + r.nextInt(500)),
                        Scalar(r.nextInt(255).toDouble(), r.nextInt(255).toDouble(), r.nextInt(255).toDouble()), -1)
                }
            }
            else -> error(kind)
        }.also { m ->                                        // sensor noise
            val noise = Mat(m.size(), m.type()); Core.randn(noise, 0.0, 6.0)
            val n16 = Mat(); noise.convertTo(n16, CvType.CV_16SC3)
            val m16 = Mat(); m.convertTo(m16, CvType.CV_16SC3); Core.add(m16, n16, m16); m16.convertTo(m, CvType.CV_8UC3)
        }
    }

    /** A text page warped onto [bg] at [quad], with a soft shadow across the photo. */
    private fun scene(bg: Mat, quad: List<Point>, darkBlock: Boolean = false): Mat {
        val page = TestSupport.textPage(5, 220.0)
        if (darkBlock) Imgproc.rectangle(page, Rect(40, page.rows() / 3, page.cols() / 2, page.rows() / 4), Scalar(20.0, 20.0, 20.0), -1)
        val src = MatOfPoint2f(Point(0.0, 0.0), Point(page.cols() - 1.0, 0.0), Point(page.cols() - 1.0, page.rows() - 1.0), Point(0.0, page.rows() - 1.0))
        val m = Imgproc.getPerspectiveTransform(src, MatOfPoint2f(*quad.toTypedArray()))
        val warped = Mat(); Imgproc.warpPerspective(page, warped, m, Size(W.toDouble(), H.toDouble()))
        val mask = Mat(); Imgproc.warpPerspective(Mat(page.rows(), page.cols(), CvType.CV_8U, Scalar(255.0)), mask, m, Size(W.toDouble(), H.toDouble()))
        Core.compare(mask, Scalar(128.0), mask, Core.CMP_GT)
        warped.copyTo(bg, mask)
        val shade = Mat(H, W, CvType.CV_32F); val row = FloatArray(W)
        for (y in 0 until H) { for (x in 0 until W) row[x] = (0.7 + 0.3 * ((x + 0.6 * y) / (W + 0.6 * H))).toFloat(); shade.put(y, 0, row) }
        val f = Mat(); bg.convertTo(f, CvType.CV_32FC3)
        val s3 = Mat(); Core.merge(listOf(shade, shade, shade), s3); Core.multiply(f, s3, f)
        val out = Mat(); f.convertTo(out, CvType.CV_8UC3)
        Imgproc.GaussianBlur(out, out, Size(3.0, 3.0), 0.0)      // camera softness
        return out
    }

    private fun errors(got: List<Point>, truth: List<Point>) =
        Scanner.orderCorners(truth).zip(got).map { (t, g) -> hypot(t.x - g.x, t.y - g.y) }

    private fun save(name: String, img: Mat, corners: List<Point>) {
        val vis = img.clone()
        for (i in 0 until 4) Imgproc.line(vis, corners[i], corners[(i + 1) % 4], Scalar(0.0, 90.0, 255.0), 9)
        val (small, _) = Scanner.resizeMax(vis, 900)
        val bgr = Mat(); Imgproc.cvtColor(small, bgr, Imgproc.COLOR_RGB2BGR)
        Imgcodecs.imwrite(File(TestSupport.outDir, "detect_$name.jpg").absolutePath, bgr)
    }

    @Test fun findsThePageOnEveryBackground() {
        val diag = hypot(W.toDouble(), H.toDouble())
        val report = StringBuilder()
        for (kind in listOf("dark", "light", "wood", "clutter")) {
            val img = scene(background(kind), QUAD)
            println("== $kind")
            val t0 = System.currentTimeMillis()
            val r = DocDetect.detect(img)
            val ms = System.currentTimeMillis() - t0
            save(kind, img, r.corners)
            val e = errors(r.corners, QUAD)
            report.append("$kind: found=${r.found} conf=${"%.2f".format(r.confidence)} max err ${"%.1f".format(e.max())} px (${"%.2f".format(100 * e.max() / diag)}% of diagonal) in $ms ms\n")
            assertTrue(r.found, "$kind: not found\n$report")
            assertTrue(e.max() < 0.004 * diag, "$kind: corners off by ${e.map { it.toInt() }}\n$report")
        }
        println(report)
    }

    @Test fun pageWithDarkPictureNearItsEdge() {
        val img = scene(background("light"), QUAD, darkBlock = true)
        val r = DocDetect.detect(img)
        save("dark_block", img, r.corners)
        val e = errors(r.corners, QUAD)
        assertTrue(r.found && e.max() < 0.004 * hypot(W.toDouble(), H.toDouble()), "errors $e")
    }

    @Test fun cornerCutOffByTheFrame() {
        val quad = listOf(Point(W * 0.10, H * 0.08), Point(W * 1.06, H * 0.10), Point(W * 0.93, H * 0.90), Point(W * 0.07, H * 0.88))
        val img = scene(background("dark"), quad)
        val r = DocDetect.detect(img)
        save("cut_corner", img, r.corners)
        val e = errors(r.corners, quad)
        println("cut corner: found=${r.found} errors ${e.map { it.toInt() }}")
        assertTrue(r.found)
        // the three corners inside the photo are exact; the cut one is on the frame edge
        assertTrue(e[0] < 20 && e[2] < 20 && e[3] < 20, "errors $e")
        assertTrue(r.corners[1].x > W - 5)
    }

    @Test fun nothingToFindMeansFullFrame() {
        val flat = Mat(1200, 900, CvType.CV_8UC3, Scalar(128.0, 128.0, 128.0))
        assertFalse(DocDetect.detect(flat).found)
        val texture = background("wood")
        val r = DocDetect.detect(texture)
        assertFalse(r.found, "found a page in plain wood: ${r.corners}")
    }

    @Test fun flatScanIsLeftAlone() {
        // a page that already fills the image (a flatbed scan / an already-cropped photo)
        val page = TestSupport.textPage(2, 150.0)
        val r = DocDetect.detect(page)
        val area = Imgproc.contourArea(MatOfPoint2f(*r.corners.toTypedArray())) / (page.cols().toDouble() * page.rows())
        assertTrue(!r.found || area > 0.9, "cropped into a full page: $area")
        println("flat scan: found=${r.found} area=${"%.2f".format(area)} max side ${max(page.cols(), page.rows())}")
    }
}
