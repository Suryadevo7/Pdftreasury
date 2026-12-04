package com.pdftreasury.core

import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.Mat
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Books of any length: encodings spill to disk and the PDF is streamed to a file. */
class BigDocTest {
    companion object {
        @BeforeClass @JvmStatic fun load() = TestSupport.ensureLoaded()
    }

    /** A page that renders its pixels only when asked (like the app's disk-backed pages). */
    private class LazyPage(val seed: Long, override val mode: ScanMode) : CompressiblePage {
        override val baseDpi = 150.0
        override val pageSizePt = 612.0 to 792.0
        override fun pixels(dpi: Double): Mat {
            val raw = TestSupport.textPage(seed % 7 + 1, 150.0)
            val s = Scanner.scanPage(raw, mode, 150.0, doDeskew = false)
            raw.release()
            val out = s.render(dpi)
            if (out !== s.base) s.base.release()
            return out
        }
    }

    private fun spill() = File(TestSupport.outDir, "spill-${System.nanoTime()}").apply { mkdirs() }

    @Test fun streamedPdfIsByteIdenticalToInMemory() {
        val pages = (1..6L).map { LazyPage(it, if (it % 3 == 0L) ScanMode.GRAY else ScanMode.BW) }
        val mem = Compressor.compress(pages, CompressSettings(targetKb = 300.0, cachePixels = false))
        val dir = spill()
        val out = File(dir, "streamed.pdf")
        val file = Compressor.compress(pages, CompressSettings(targetKb = 300.0, cachePixels = false, spillDir = dir), out = out)
        assertEquals(mem.ok, file.ok)
        assertEquals(out, file.file)
        assertContentEquals(mem.data, out.readBytes())
        dir.deleteRecursively()
    }

    @Test fun sizeWithoutWritingMatchesTheRealFile() {
        val enc = (1..4).map { EncodedPage(EncodedPage.Kind.JPEG, ByteArray(1000 * it) { b -> b.toByte() }, 10, 10, true, 612.0, 792.0, 150.0, 80) }
        assertEquals(PdfWriter.build(enc).size.toLong(), PdfWriter.size(enc))
        val dir = spill()
        val spilled = enc.map { it.spilled(dir) }
        assertContentEquals(PdfWriter.build(enc), PdfWriter.build(spilled))
        dir.deleteRecursively()
    }

    @Test fun sixHundredPageBookWithPerPageBudget() {
        val n = 600
        val pages = (1..n.toLong()).map { LazyPage(it, ScanMode.BW) }
        val dir = spill()
        val out = File(TestSupport.outDir, "book_600pages.pdf")
        val rt = Runtime.getRuntime()
        System.gc()
        val before = rt.totalMemory() - rt.freeMemory()
        val t0 = System.currentTimeMillis()
        val r = Compressor.compressPerPage(pages, 40 * 1024, CompressSettings(cachePixels = false, spillDir = dir), out = out)
        val ms = System.currentTimeMillis() - t0
        val after = rt.totalMemory() - rt.freeMemory()
        println("600 pages: ${out.length() / 1024} KB in ${ms / 1000}s, ok=${r.ok}, heap growth ${(after - before) / 1048576} MB, ${r.summary()}")
        assertTrue(r.ok, "over budget: ${r.overBudget.take(10)}")
        assertEquals(n, r.pages.size)
        assertEquals(out.length().toInt(), r.size)
        // every page is in the file
        val text = out.readBytes().toString(Charsets.ISO_8859_1)
        assertEquals(n, Regex("/Subtype /Image").findAll(text).count())
        assertTrue(text.endsWith("%%EOF\n"))
        dir.deleteRecursively()
    }

    @Test fun bigBookTotalBudgetFindsSmallestReadable() {
        // 120 pages can't fit in 100 KB: the answer must come quickly (floor check first) and be readable
        val pages = (1..120L).map { LazyPage(it, ScanMode.BW) }
        val dir = spill()
        val out = File(dir, "total.pdf")
        val t0 = System.currentTimeMillis()
        val r = Compressor.compress(pages, CompressSettings(targetKb = 100.0, cachePixels = false, spillDir = dir), out = out)
        println("120 pages total-budget: ${r.size / 1024} KB ok=${r.ok} evals=${r.evaluations} in ${(System.currentTimeMillis() - t0) / 1000}s")
        assertTrue(!r.ok && r.bwDpi == 150 && r.evaluations <= 3)
        dir.deleteRecursively()
    }
}
