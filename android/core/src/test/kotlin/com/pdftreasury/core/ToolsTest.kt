package com.pdftreasury.core

import com.pdftreasury.core.convert.ConvertOptions
import com.pdftreasury.core.convert.ConvertRegistry
import com.pdftreasury.core.convert.Fmt
import com.pdftreasury.core.convert.OfficeConverters
import com.pdftreasury.core.convert.Quality
import com.pdftreasury.core.office.Docx
import com.pdftreasury.core.office.Heading
import com.pdftreasury.core.office.Para
import com.pdftreasury.core.office.Pptx
import com.pdftreasury.core.office.Sheet
import com.pdftreasury.core.office.TextFormats
import com.pdftreasury.core.office.XCell
import com.pdftreasury.core.office.Xlsx
import com.pdftreasury.core.translate.Cache
import com.pdftreasury.core.translate.Detect
import com.pdftreasury.core.translate.DocTranslator
import com.pdftreasury.core.translate.Detection
import com.pdftreasury.core.translate.Detector
import com.pdftreasury.core.translate.Engine
import com.pdftreasury.core.translate.Languages
import com.pdftreasury.core.translate.TranslateSession
import com.pdftreasury.core.translate.Translator
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.abs
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolsTest {
    companion object {
        @BeforeClass @JvmStatic fun load() { TestSupport.ensureLoaded(); OfficeConverters.register() }
    }

    @get:Rule val tmp = TemporaryFolder()

    private fun res(name: String): File =
        File(tmp.root, name).also { f -> javaClass.getResourceAsStream("/office/$name")!!.use { f.outputStream().use { o -> it.copyTo(o) } } }

    // ---- ranges (Split) ------------------------------------------------------------
    @Test fun rangesParseAndExplainErrors() {
        assertEquals(listOf(listOf(0, 1, 2), listOf(4), listOf(7, 8, 9)), Ranges.parse("1-3, 5, 8-10", 10))
        assertEquals(listOf(listOf(8, 9)), Ranges.parse("9-end", 10))
        for ((text, msg) in listOf("" to "Enter page ranges", "2-x" to "is not a page or range", "0" to "start at 1",
                                  "12" to "only has 10 page", "5-3" to "goes backwards")) {
            val e = assertFailsWith<RangeException> { Ranges.parse(text, 10) }
            assertContains(e.message!!, msg)
        }
        assertEquals(listOf(listOf(0, 1), listOf(2, 3), listOf(4)), Ranges.everyN(5, 2))
    }

    // ---- book mode: spread split + dewarp ---------------------------------------------
    private fun spread(): Triple<Mat, Mat, Mat> {
        val l = TestSupport.textPage(1, 150.0); val r = TestSupport.textPage(2, 150.0)
        val both = Mat(); Core.hconcat(listOf(l, r), both)
        val h = both.rows(); val w = both.cols(); val gut = l.cols()
        val curve = FloatArray(w) { (40 * Math.exp(-Math.pow((it - gut) / (0.25 * l.cols()), 2.0))).toFloat() }
        val mx = Mat(h, w, CvType.CV_32F); val my = Mat(h, w, CvType.CV_32F)
        val rx = FloatArray(w) { it.toFloat() }; val ry = FloatArray(w)
        for (y in 0 until h) { for (x in 0 until w) ry[x] = y - curve[x]; mx.put(y, 0, rx); my.put(y, 0, ry) }
        val warped = Mat()
        Imgproc.remap(both, warped, mx, my, Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, org.opencv.core.Scalar(255.0, 255.0, 255.0))
        // dark gutter shadow
        val shade = FloatArray(w) { (1 - 0.55 * Math.exp(-Math.pow((it - gut) / (0.04 * l.cols()), 2.0))).toFloat() }
        val sh = Mat(1, w, CvType.CV_32F); sh.put(0, 0, shade)
        val shFull = Mat(); Core.repeat(sh, h, 1, shFull)
        val f = Mat(); warped.convertTo(f, CvType.CV_32FC3)
        val sh3 = Mat(); Core.merge(listOf(shFull, shFull, shFull), sh3)
        Core.multiply(f, sh3, f)
        val out = Mat(); f.convertTo(out, CvType.CV_8UC3)
        return Triple(out, l, r)
    }

    private fun fingerprint(m: Mat): Mat {
        val g = Mat(); Imgproc.resize(Scanner.toGray(m), g, Size(85.0, 110.0), 0.0, 0.0, Imgproc.INTER_AREA)
        val f = Mat(); g.convertTo(f, CvType.CV_32F)
        Core.subtract(f, Core.mean(f), f)
        Core.normalize(f, f)
        return f
    }

    private fun corr(a: Mat, b: Mat) = a.dot(b)

    @Test fun spreadSplitsLeftRightInOrderAndFlattens() {
        val (img, l, r) = spread()
        val (x, conf) = BookSpread.findGutter(img)
        assertTrue(abs(x - l.cols()) < l.cols() * 0.02, "gutter at $x, expected ${l.cols()}")
        assertTrue(conf > 0.5)
        val (left, right, _) = BookSpread.splitSpread(img)
        val fl = fingerprint(left); val fr = fingerprint(right); val rl = fingerprint(l); val rr = fingerprint(r)
        assertTrue(corr(fl, rl) > corr(fl, rr) && corr(fr, rr) > corr(fr, rl), "pages in the right order")
        val before = BookSpread.estimateCurl(Scanner.toGray(right))!!
        val after = BookSpread.estimateCurl(Scanner.toGray(BookSpread.dewarp(right)))
        val b = before.maxOf { abs(it) }; val a = after?.maxOf { abs(it) } ?: 0f
        assertTrue(b > 20 && a < 0.5 * b, "curl $b -> $a")
        val lighter = BookSpread.lightenGutter(right, 'R')
        assertEquals(right.size(), lighter.size())
    }

    // ---- per-page budget -------------------------------------------------------------
    @Test fun perPageBudget() {
        val pages = (1..3L).map { TestSupport.scanned(TestSupport.textPage(it), ScanMode.BW) }
        val r = Compressor.compressPerPage(pages, 40 * 1024, CompressSettings(cachePixels = false))
        assertTrue(r.ok && r.perPageBudget)
        assertTrue(r.pages.all { it.nbytes + Compressor.PAGE_OVERHEAD <= 40 * 1024 })
        val impossible = Compressor.compressPerPage(pages, 3 * 1024)
        assertFalse(impossible.ok)
        assertEquals(listOf(1, 2, 3), impossible.overBudget)
    }

    @Test fun searchRuleLowersQualityBeforeDpi() {
        // fits only at dpi <= 200 with q <= 60
        val r = Compressor.searchDpiQuality(listOf(300, 250, 200, 150), 40, 95) { d, q -> d <= 200 && q <= 60 }
        assertEquals(200 to 60, r)
        assertNull(Compressor.searchDpiQuality(listOf(300, 150), 40, 95) { _, _ -> false })
    }

    // ---- office formats ----------------------------------------------------------------
    @Test fun readsWordExcelPowerPointMadeByOtherSoftware() {
        val doc = Docx.read(res("report.docx"))
        assertEquals("Quarterly report", (doc.blocks[0] as Heading).text)
        val p = doc.blocks[1] as Para
        assertEquals(listOf(false, true, false), p.runs.map { it.bold })
        assertEquals(2, doc.tables.size)
        val t = doc.tables[0]
        assertEquals("Item", t.rows[0][0].text); assertTrue(t.rows[0][0].bold)
        assertEquals(2, t.rows[3][0].colSpan)                         // merged cell
        val sheets = Xlsx.read(res("book.xlsx"))
        assertEquals(listOf("Sheet 1", "Sheet 2", "Sheet 3"), sheets.map { it.name })
        val s1 = sheets[0]
        assertEquals("1,234.50", s1.rows[1][1].display)               // #,##0.00
        assertEquals("10%", s1.rows[1][2].display)                    // 0%
        assertEquals("2026-01-01", s1.rows[1][3].display)             // yyyy-mm-dd
        assertTrue(s1.rows[0][0].bold)
        assertEquals("=SUM(B2:B6)", s1.rows[6][1].formula)
        assertEquals(1, s1.merges.size)
        val deck = Pptx.read(res("deck.pptx"))
        val text = deck.plainText()
        assertContains(text, "Slide 1: Project status"); assertContains(text, "Budget approved for the next quarter")
        assertEquals("1200", deck.tables[0].rows[1][1].text)
    }

    @Test fun docxXlsxRoundTripWithTwoTables() {
        val out = tmp.newFolder("o")
        val x = ConvertRegistry.convert(res("report.docx"), Fmt.XLSX, out)
        val sheets = Xlsx.read(x.output)
        assertEquals(listOf("Table 1", "Table 2", "Text"), sheets.map { it.name })
        val t1 = sheets[0]
        assertEquals(listOf("Item", "Quantity", "Price"), t1.rows[0].map { it.display })
        assertTrue(t1.rows[0].all { it.bold })
        assertEquals(10.0, t1.rows[1][1].value); assertEquals(12.5, t1.rows[1][2].value)
        assertTrue(t1.merges.any { it.contentEquals(intArrayOf(3, 0, 3, 1)) })
        assertTrue(sheets[2].rows.any { it[0].display == "Please review the summary below before the meeting." })
        assertTrue(x.notes.any { "merged" in it })
        val back = ConvertRegistry.convert(x.output, Fmt.DOCX, out)
        val d = Docx.read(back.output)
        assertEquals(3, d.tables.size)
        assertEquals("Item", d.tables[0].rows[0][0].text); assertTrue(d.tables[0].rows[0][0].bold)
        assertEquals("12.5", d.tables[0].rows[1][2].text)
    }

    @Test fun xlsxToDocxThreeSheetsAndWideLandscape() {
        val out = tmp.newFolder("o")
        val r = ConvertRegistry.convert(res("book.xlsx"), Fmt.DOCX, out)
        val d = Docx.read(r.output)
        assertEquals(listOf("Sheet 1", "Sheet 2", "Sheet 3"), d.blocks.filterIsInstance<Heading>().map { it.text })
        val t = d.tables[0]
        assertEquals("Name", t.rows[0][0].text); assertTrue(t.rows[0][0].bold)
        assertEquals("1,234.50", t.rows[1][1].text); assertEquals("10%", t.rows[1][2].text); assertEquals("2026-01-01", t.rows[1][3].text)
        assertTrue(r.notes.any { "formula" in it })
        // a 25-column sheet goes landscape
        val wide = File(tmp.root, "wide.xlsx")
        Xlsx.write(listOf(Sheet("Wide", listOf((0 until 25).map { XCell("Col $it", "Col $it") }))), wide)
        val w = ConvertRegistry.convert(wide, Fmt.DOCX, out)
        assertTrue(w.notes.any { "wider than 20 columns" in it })
        val xml = String(ZipFile(w.output).use { z -> z.getInputStream(z.getEntry("word/document.xml")).readBytes() })
        assertContains(xml, "w:orient=\"landscape\"")
    }

    @Test fun csvMarkdownHtmlPptx() {
        val out = tmp.newFolder("o")
        val x = ConvertRegistry.convert(res("data.csv"), Fmt.XLSX, out)
        assertEquals(listOf<Any?>("Bob", 3400.5), Xlsx.read(x.output)[0].rows[2].map { it.value })
        val back = ConvertRegistry.convert(x.output, Fmt.CSV, out)
        assertContains(back.output.readText(), "Bob,3400.5")
        val md = Docx.read(ConvertRegistry.convert(res("readme.md"), Fmt.DOCX, out).output)
        assertEquals("Project", (md.blocks[0] as Heading).text)
        assertTrue(md.blocks.filterIsInstance<Para>().flatMap { it.runs }.any { it.text == "bold" && it.bold })
        assertEquals(1, md.tables.size)
        val html = Docx.read(ConvertRegistry.convert(res("page.html"), Fmt.DOCX, out).output)
        assertEquals("2.50", html.tables[0].rows[1][1].text)
        val pp = Docx.read(ConvertRegistry.convert(res("deck.pptx"), Fmt.DOCX, out).output)
        assertContains(pp.plainText(), "Budget approved")
    }

    @Test fun registryLabelsAndDirectConvertersWin() {
        val docx = ConvertRegistry.targets(Fmt.DOCX).associateBy { it.dst }
        assertTrue(Fmt.XLSX in docx && Fmt.TXT in docx && Fmt.MD in docx && Fmt.HTML in docx)
        assertEquals(1, ConvertRegistry.routes(Fmt.PPTX).getValue(Fmt.DOCX).steps.size)   // direct, not chained
        val csvToDocx = ConvertRegistry.routes(Fmt.CSV).getValue(Fmt.DOCX)
        assertEquals(2, csvToDocx.steps.size); assertContains(csvToDocx.label, " via ")
        assertEquals(Quality.Exact, ConvertRegistry.routes(Fmt.CSV).getValue(Fmt.XLSX).quality)
        val e = assertFailsWith<IllegalArgumentException> { ConvertRegistry.convert(File(tmp.root, "old.doc").apply { writeText("x") }, Fmt.PDF, tmp.root) }
        assertContains(e.message!!, "LibreOffice")
    }

    @Test fun everyOfficePairProducesAValidFile() {
        val inputs = listOf("report.docx", "book.xlsx", "deck.pptx", "data.csv", "readme.md", "page.html", "notes.txt").map { res(it) }
        val out = tmp.newFolder("matrix")
        var n = 0
        val failures = mutableListOf<String>()
        for (f in inputs) for (route in ConvertRegistry.targets(Fmt.detect(f.name)!!)) {
            n++
            try {
                val r = ConvertRegistry.convert(f, route.dst, File(out, f.name), ConvertOptions())
                assertTrue(r.output.length() > 0)
                when (route.dst) {
                    Fmt.DOCX -> Docx.read(r.output)
                    Fmt.XLSX -> Xlsx.read(r.output)
                    Fmt.TXT, Fmt.MD, Fmt.HTML -> assertTrue(r.output.readText().isNotBlank())
                    Fmt.CSV -> if (r.output.extension == "zip") ZipFile(r.output).use { assertTrue(it.size() > 0) } else assertTrue(TextFormats.parseCsv(r.output.readText()).isNotEmpty())
                    else -> {}
                }
                // also kept for the Python validator (python-docx / openpyxl open them)
                r.output.copyTo(File(TestSupport.outDir, "office/${f.nameWithoutExtension}_to_${route.dst.ext}.${r.output.extension}"), overwrite = true)
            } catch (e: Exception) { failures += "${f.name} -> ${route.dst}: ${e.message}" }
        }
        println("$n office conversions")
        assertTrue(n >= 30, "only $n routes")
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    // ---- translate (fake engine) ------------------------------------------------------------
    class FakeEngine : Engine {
        override val key = "fake"
        var calls = 0
        override fun translateBatch(texts: List<String>, src: String, tgt: String): List<String> { calls++; return texts.map { "[$tgt]" + it.trim() } }
    }

    private val englishDetector = Detector { t -> if (t.any { it in 'ऀ'..'ॿ' }) Detection("hi", 0.95) else Detection("en", 0.9) }

    private fun session(src: String? = "en", tgt: String = "hi") =
        TranslateSession(FakeEngine(), englishDetector, tgt, src, Cache(null), null, null)

    @Test fun cachingBatchingAndSpaces() {
        val e = FakeEngine(); val cache = Cache(tmp.newFolder("cache"))
        val texts = (0 until 70).map { "Sentence number $it" } + listOf("Sentence number 1", "123", "  ")
        val out = Translator.translate(e, texts, "en", "hi", cache)
        assertEquals("[hi]Sentence number 0", out[0]); assertEquals("123", out[71]); assertEquals("  ", out[72])
        assertEquals(3, e.calls)                                      // 70 unique / batch of 32
        val e2 = FakeEngine()
        assertEquals(out, Translator.translate(e2, texts, "en", "hi", cache)); assertEquals(0, e2.calls)
        assertEquals("  [hi]x ", Translator.keepSpaces("  x ", "[hi]x"))
    }

    @Test fun detectionPerParagraphForMixedDocs() {
        val det = Detect.segments(listOf("This is a long English paragraph about the budget and the meeting.",
            "यह बजट और बैठक के बारे में एक लंबा हिंदी अनुच्छेद है और इसे पढ़ें।", "Item"), englishDetector)
        assertEquals("en", det.overall!!.code); assertTrue(det.mixed)
        assertEquals(listOf("en", "hi", null), det.perSegment.map { it?.code })
        assertEquals(Languages.PINNED, Languages.ordered().take(11).map { it.code })
    }

    @Test fun translateDocxKeepsTableAndBold() {
        val s = session()
        val out = File(tmp.root, "r_hi.docx")
        DocTranslator.docx(res("report.docx"), out, s)
        val d = Docx.read(out)
        val p = d.blocks[1] as Para
        assertEquals(listOf(false, true, false), p.runs.map { it.bold })
        assertEquals("[hi]important", p.runs[1].text)
        assertEquals("[hi]Product 1", d.tables[0].rows[1][0].text)
        assertEquals("10", d.tables[0].rows[1][1].text)               // numbers untouched
        assertTrue(d.tables[0].rows[0][0].bold)
    }

    @Test fun translateXlsxTextCellsOnly() {
        val out = File(tmp.root, "b_ta.xlsx")
        DocTranslator.xlsx(res("book.xlsx"), out, session(tgt = "ta"))
        val sh = Xlsx.read(out)[0]
        assertEquals("[ta]Name", sh.rows[0][0].display); assertEquals("[ta]Customer 1", sh.rows[1][0].display)
        assertEquals(1234.5, sh.rows[1][1].value); assertEquals("=SUM(B2:B6)", sh.rows[6][1].formula)
    }

    @Test fun translatePptxShrinksLongerText() {
        val s = session()
        val out = File(tmp.root, "d_hi.pptx")
        DocTranslator.pptx(res("deck.pptx"), out, s)
        assertContains(Pptx.read(out).plainText(), "[hi]Project status")
        assertTrue(s.report.notes.any { "shrunk" in it })
    }

    @Test fun translatePastedText() {
        assertEquals("[hi]First paragraph.\n\n[hi]Second one.", DocTranslator.text("First paragraph.\n\nSecond one.", session()))
        val s = session(src = null)
        DocTranslator.text("The budget was approved by the manager yesterday.", s)
        assertNotNull(s.detection); assertEquals("en", s.sourceUsed)
    }

}
