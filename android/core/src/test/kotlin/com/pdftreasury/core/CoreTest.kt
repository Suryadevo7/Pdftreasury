package com.pdftreasury.core

import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgcodecs.Imgcodecs
import java.io.File
import kotlin.math.abs
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoreTest {
    companion object {
        @BeforeClass @JvmStatic fun load() = TestSupport.ensureLoaded()
        private const val TARGET = 100 * 1024
    }

    // ---- JBIG2: byte-identical to the desktop encoder ---------------------
    @Test fun jbig2MatchesDesktopEncoderByteForByte() {
        val names = listOf("random_dense", "random_sparse", "blank", "text_page_150dpi")
        for (name in names) {
            val png = File(javaClass.getResource("/golden/$name.png")!!.toURI())
            val img = Imgcodecs.imread(png.absolutePath, Imgcodecs.IMREAD_GRAYSCALE)
            val bl = Encoders.bilevelOf(img)
            for (tpgd in listOf(true, false)) {
                val expected = javaClass.getResourceAsStream("/golden/$name.tpgd${if (tpgd) 1 else 0}.jb2")!!.readBytes()
                val got = Jbig2.encodePdfStream(bl, tpgd)
                assertContentEquals(expected, got, "$name tpgd=$tpgd")
            }
        }
    }

    // ---- scanner -----------------------------------------------------------
    @Test fun deskewRecoversAngle() {
        val page = Scanner.toGray(TestSupport.textPage(1))
        for (angle in listOf(2.5, -4.0)) {
            val est = Scanner.estimateSkew(Scanner.rotateBound(page, angle))
            assertTrue(abs(est + angle) < 0.3, "angle $angle estimated $est")
        }
    }

    @Test fun phonePhotoCornersAreFound() {
        val (photo, truth) = TestSupport.phonePhoto()
        val (corners, found) = Scanner.detectDocumentCorners(photo)
        assertTrue(found)
        val ordered = Scanner.orderCorners(truth)
        for (i in 0 until 4) {
            assertTrue(abs(corners[i].x - ordered[i].x) < 30 && abs(corners[i].y - ordered[i].y) < 30,
                "corner $i: ${corners[i]} vs ${ordered[i]}")
        }
        val (flat, dpi) = Scanner.photoToPage(photo, corners)
        assertTrue(dpi <= 300.0)
        val page = TestSupport.scanned(flat, ScanMode.BW, dpi)
        val r = Compressor.compress(listOf(page))
        assertTrue(r.ok, "phone photo ${r.sizeKb} KB")
        File(TestSupport.outDir, "phone_photo.pdf").writeBytes(r.data)
    }

    @Test fun flatImageFallsBackToFullFrame() {
        val flat = Mat(400, 300, CvType.CV_8UC3, Scalar(128.0, 128.0, 128.0))
        val (c, found) = Scanner.detectDocumentCorners(flat)
        assertFalse(found)
        assertEquals(Scanner.fullImageCorners(300, 400), c)
    }

    @Test fun shadowRemovalFlattensBackground() {
        val img = Mat(600, 500, CvType.CV_8U)
        val row = ByteArray(500) { (90 + 160 * it / 499).toByte() }
        for (y in 0 until 600) img.put(y, 0, row)
        val out = Scanner.removeShadows(img)
        val mean = org.opencv.core.MatOfDouble(); val sd = org.opencv.core.MatOfDouble()
        org.opencv.core.Core.meanStdDev(out, mean, sd)
        assertTrue(mean.toArray()[0] > 235 && sd.toArray()[0] < 8, "mean ${mean.toArray()[0]} sd ${sd.toArray()[0]}")
    }

    // ---- end-to-end size targets -------------------------------------------
    @Test fun onePageTextFits100KbAt300Dpi() {
        val page = TestSupport.scanned(TestSupport.textPage(1), ScanMode.BW)
        val r = Compressor.compress(listOf(page))
        println("1 page: ${"%.1f".format(r.sizeKb)} KB ${r.summary()}")
        assertTrue(r.ok && r.size <= TARGET)
        assertEquals(300, r.bwDpi)
        assertEquals(EncodedPage.Kind.JBIG2, r.pages[0].kind)
        File(TestSupport.outDir, "text_1page.pdf").writeBytes(r.data)
    }

    @Test fun fivePageTextFits100Kb() {
        val pages = (1..5L).map { TestSupport.scanned(TestSupport.textPage(it), ScanMode.BW) }
        val r = Compressor.compress(pages)
        println("5 pages: ${"%.1f".format(r.sizeKb)} KB ${r.summary()}")
        assertTrue(r.ok && r.size <= TARGET)
        assertTrue(r.bwDpi!! >= 150)
        File(TestSupport.outDir, "text_5page.pdf").writeBytes(r.data)
    }

    @Test fun strictSizeAlwaysMeetsTheTarget() {
        // the same photo that can't be readable in 100 KB: strict mode goes below the floor
        val photo = TestSupport.scanned(TestSupport.photo(2400, 3000), ScanMode.COLOR)
        val r = Compressor.compress(listOf(photo), CompressSettings(strict = true))
        println("strict photo: ${"%.1f".format(r.sizeKb)} KB ${r.summary()} below=${r.belowReadable}")
        assertTrue(r.ok && r.size <= TARGET && r.belowReadable)
        // and keeps as much quality as fits: one step better would not fit
        val gray = TestSupport.scanned(TestSupport.photo(2400, 3000, 3), ScanMode.GRAY)
        val tiny = Compressor.compress(listOf(gray), CompressSettings(targetKb = 20.0, strict = true))
        println("strict gray 20 KB: ${"%.1f".format(tiny.sizeKb)} KB ${tiny.summary()}")
        assertTrue(tiny.ok && tiny.size <= 20 * 1024)
        // per-page: every page under its own budget, even B&W text at a tiny budget
        val pages = (1..3L).map { TestSupport.scanned(TestSupport.textPage(it), ScanMode.BW) } + photo
        val pp = Compressor.compressPerPage(pages, 12 * 1024, CompressSettings(strict = true))
        println("strict per-page 12 KB: ${pp.pages.map { it.nbytes / 1024 }} below=${pp.belowReadable}")
        assertTrue(pp.ok && pp.overBudget.isEmpty() && pp.pages.all { it.nbytes <= 12 * 1024 })
        // readable results are not touched by strict mode
        val easy = Compressor.compress(pages.take(1), CompressSettings(strict = true))
        assertTrue(easy.ok && !easy.belowReadable && easy.bwDpi!! >= 150)
    }

    @Test fun photoPageReportsSmallestReadableSize() {
        val page = TestSupport.scanned(TestSupport.photo(2400, 3000), ScanMode.COLOR)
        val r = Compressor.compress(listOf(page))
        println("photo: ${"%.1f".format(r.sizeKb)} KB ${r.summary()}")
        assertFalse(r.ok)
        assertTrue(r.size > TARGET)
        assertEquals(150, r.lossyDpi)
        assertEquals(40, r.quality)
        File(TestSupport.outDir, "photo_smallest.pdf").writeBytes(r.data)
    }

    @Test fun lowersQualityBeforeDpi() {
        val page = TestSupport.scanned(TestSupport.photo(2400, 3000), ScanMode.COLOR)
        val r = Compressor.compress(listOf(page), CompressSettings(targetKb = 450.0))
        assertTrue(r.ok)
        if (r.lossyDpi!! < 300) {
            val higher = Compressor.compress(listOf(page), CompressSettings(targetKb = 450.0, minDpi = r.lossyDpi!! + 25))
            assertFalse(higher.ok, "a higher DPI would have fit")
        }
        if (r.quality!! < 95) {
            val ep = PdfWriter.build(listOf(EncodedPage(EncodedPage.Kind.JPEG,
                Encoders.jpeg(page.pixels(r.lossyDpi!!.toDouble()), r.quality!! + 1),
                1, 1, true, 612.0, 792.0, 0.0)))
            assertTrue(ep.size > 450 * 1024, "a higher quality would have fit")
        }
    }

    @Test fun grayAndRotationAndFlateFallback() {
        val page = TestSupport.scanned(TestSupport.textPage(2), ScanMode.GRAY, rotation = 1)
        assertEquals(792.0, page.pageSizePt.first, 0.5)          // rotated to landscape
        val r = Compressor.compress(listOf(page), CompressSettings(targetKb = 400.0))
        assertTrue(r.ok)
        File(TestSupport.outDir, "gray_rotated.pdf").writeBytes(r.data)
        val bw = TestSupport.scanned(TestSupport.textPage(3), ScanMode.BW)
        val f = Compressor.compress(listOf(bw), CompressSettings(targetKb = 1000.0, useJbig2 = false))
        assertEquals(EncodedPage.Kind.FLATE_1BIT, f.pages[0].kind)
        File(TestSupport.outDir, "flate_1bit.pdf").writeBytes(f.data)
        // reference pixels for the validator script
        Imgcodecs.imwrite(File(TestSupport.outDir, "flate_1bit.expected.png").absolutePath, bw.pixels(300.0))
        val jb = Compressor.compress(listOf(bw), CompressSettings(targetKb = 1000.0))
        File(TestSupport.outDir, "jbig2.pdf").writeBytes(jb.data)
        Imgcodecs.imwrite(File(TestSupport.outDir, "jbig2.expected.png").absolutePath, bw.pixels(300.0))
    }

    @Test fun neverUpscales() {
        val small = Mat(500, 380, CvType.CV_8UC3, Scalar(255.0, 255.0, 255.0))
        val (img, dpi) = Scanner.photoToPage(small, null)
        assertTrue(dpi < 300)
        val page = TestSupport.scanned(img, ScanMode.BW, dpi)
        val r = Compressor.compress(listOf(page))
        assertTrue(r.pages.all { it.dpi <= dpi + 1e-6 })
    }

    // ---- similarity (same numbers as Python difflib) ------------------------
    @Test fun similarityMatchesDifflib() {
        assertEquals(1.0, TextSimilarity.similarity("Hello, World!", "hello world"), 1e-9)
        // difflib.SequenceMatcher(None, "a b c d".split(), "a x c d".split()).ratio() == 0.75
        assertEquals(0.75, TextSimilarity.similarity("a b c d", "a x c d"), 1e-9)
        // ratio(['the','cat','sat','on','mat'], ['the','mat','sat','on','cat']) == 0.6
        assertEquals(0.6, TextSimilarity.similarity("the cat sat on mat", "the mat sat on cat"), 1e-9)
        assertEquals(0.0, TextSimilarity.similarity("abc", "xyz"), 1e-9)
    }
}
