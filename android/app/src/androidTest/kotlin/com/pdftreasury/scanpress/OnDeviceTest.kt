package com.pdftreasury.scanpress

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Environment
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pdftreasury.core.ScanMode
import com.pdftreasury.core.convert.Fmt
import com.pdftreasury.core.office.Cell
import com.pdftreasury.core.office.Doc
import com.pdftreasury.core.office.Docx
import com.pdftreasury.core.office.Heading
import com.pdftreasury.core.office.Ooxml
import com.pdftreasury.core.office.Para
import com.pdftreasury.core.office.Pptx
import com.pdftreasury.core.office.Run
import com.pdftreasury.core.office.Table
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.util.Random

/**
 * End-to-end on a real Android system (run in CI on an emulator): the five
 * tools (Scan book, Compress, Merge/Split, Convert, Translate) on generated
 * files, plus every screen opened once, with screenshots saved for review.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class OnDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir by lazy { File(ctx.cacheDir, "test-inputs").apply { mkdirs() } }

    private val words = ("the quick brown fox jumps over lazy dog invoice payment total amount contract " +
        "agreement section clause party date signature account number address customer service delivery " +
        "order quantity price tax receipt report summary analysis result period annual quarterly budget " +
        "review approval manager department office meeting schedule").split(" ")

    @Before fun reset() {
        Session.settings.targetKb = 100
        Session.settings.minDpi = 150
        Session.settings.ocrCheck = true
        Session.settings.useJbig2 = true
        Session.settings.defaultMode = ScanMode.BW
        Session.settings.translateEngine = "mlkit"
        Session.settings.strictSize = true
        // no permission dialog covering the screens under test
        if (android.os.Build.VERSION.SDK_INT >= 33) runCatching {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(ctx.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // ---- sample generators ----------------------------------------------------
    private fun drawTextPage(c: Canvas, w: Float, h: Float, seed: Long, scale: Float) {
        val r = Random(seed)
        c.drawColor(Color.WHITE)
        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 16f * scale; typeface = Typeface.DEFAULT_BOLD; color = Color.BLACK }
        val body = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f * scale; typeface = Typeface.SERIF; color = Color.BLACK }
        c.drawText("Sample Document - Page $seed", 72f * scale, 80f * scale, title)
        var y = 115f * scale
        var n = 0
        val lh = 11f * 1.4f * scale
        while (y < h - 72f * scale) {
            val sb = StringBuilder()
            while (true) {
                val wd = if (r.nextDouble() < 0.08) (10 + r.nextInt(99990)).toString() else words[r.nextInt(words.size)]
                if (body.measureText("$sb $wd") > w - 144f * scale) break
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(wd)
            }
            c.drawText(sb.toString(), 72f * scale, y, body)
            y += lh; n++
            if (n % 6 == 0) y += lh
        }
    }

    /** A real PDF with vector text (like a typed document). */
    private fun textPdf(name: String, pages: Int): File = File(textPdfUri(name, pages).path!!)

    private fun textPdfUri(name: String, pages: Int): Uri {
        val doc = PdfDocument()
        for (i in 1..pages) {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(612, 792, i).create())
            drawTextPage(page.canvas, 612f, 792f, i.toLong(), 1f)
            doc.finishPage(page)
        }
        val f = File(dir, name)
        f.outputStream().use { doc.writeTo(it) }
        doc.close()
        return Uri.fromFile(f)
    }

    private fun noisePhoto(w: Int, h: Int, seed: Long = 7): Bitmap {
        val r = Random(seed)
        val px = IntArray(w * h)
        for (i in px.indices) {
            val x = i % w; val y = i / w
            val base = ((Math.sin(x / 37.0) * Math.cos(y / 53.0)) * 60 + 120).toInt()
            px[i] = Color.rgb((base + r.nextInt(90)).coerceIn(0, 255), (base / 2 + r.nextInt(120)).coerceIn(0, 255),
                (255 - base + r.nextInt(80)).coerceIn(0, 255))
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun photoPdf(name: String): Uri {
        val doc = PdfDocument()
        val page = doc.startPage(PdfDocument.PageInfo.Builder(612, 792, 1).create())
        page.canvas.drawBitmap(noisePhoto(2400, 3000), null, android.graphics.RectF(18f, 18f, 594f, 774f), null)
        doc.finishPage(page)
        val f = File(dir, name)
        f.outputStream().use { doc.writeTo(it) }
        doc.close()
        return Uri.fromFile(f)
    }

    /** A "phone photo": text page in perspective on a dark textured table, with a shadow. */
    private fun phonePhoto(name: String): Uri {
        val pageBmp = Bitmap.createBitmap(1870, 2420, Bitmap.Config.ARGB_8888)
        drawTextPage(Canvas(pageBmp), 1870f, 2420f, 3, 1870f / 612f)
        val W = 3024; val H = 4032
        val photo = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(photo)
        c.drawBitmap(Bitmap.createScaledBitmap(noisePhoto(756, 1008), W, H, true), 0f, 0f,
            Paint().apply { alpha = 90 })
        c.drawColor(Color.argb(140, 20, 20, 20))
        val m = Matrix()
        m.setPolyToPoly(floatArrayOf(0f, 0f, 1870f, 0f, 1870f, 2420f, 0f, 2420f), 0,
            floatArrayOf(W * .16f, H * .12f, W * .86f, H * .15f, W * .92f, H * .88f, W * .10f, H * .85f), 0, 4)
        c.drawBitmap(pageBmp, m, Paint(Paint.FILTER_BITMAP_FLAG))
        val shade = Paint().apply {
            shader = android.graphics.LinearGradient(0f, 0f, W.toFloat(), H.toFloat(),
                Color.argb(110, 0, 0, 0), Color.TRANSPARENT, android.graphics.Shader.TileMode.CLAMP)
        }
        c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), shade)
        val f = File(dir, name)
        f.outputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        return Uri.fromFile(f)
    }

    /** The exact sample PDFs the desktop tests use (desktop/app/samples.py, same seeds). */
    private fun asset(name: String): Uri {
        val f = File(dir, name)
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { inp ->
            f.outputStream().use { inp.copyTo(it) }
        }
        return Uri.fromFile(f)
    }

    // ---- helpers ----------------------------------------------------------------
    private fun file(u: Uri) = File(u.path!!)

    private fun waitFor(timeoutMs: Long = 300_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            assertTrue("timed out", System.currentTimeMillis() < end)
            Thread.sleep(100)
        }
    }

    private fun screenshot(name: String) {
        Thread.sleep(1500)
        val bmp = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val out = File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "screenshots").apply { mkdirs() }
        File(out, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun log(msg: String) = Log.i("ScanPressTest", msg)

    private fun pages(f: File) = PdfBytesRenderer(f).use { it.pageCount }

    private fun pdfText(f: File) = PdfText.pages(f).flatten().joinToString(" ") { it.text }

    private fun ocr(f: File, page: Int = 0) = PdfBytesRenderer(f).use { r -> OcrBlocking.read(r.render(page, 200.0)).text }

    private fun out(name: String) = File(ctx.cacheDir, "test-out/${System.nanoTime()}").apply { mkdirs() }.let { File(it, name) }

    /** A fake engine (no network): upper-cases the text, so the result is checkable. */
    private val upper = object : com.pdftreasury.core.translate.Engine {
        override val key = "upper"
        override fun translateBatch(texts: List<String>, src: String, tgt: String) = texts.map { it.uppercase() }
    }

    private fun session(target: String = "fr") = com.pdftreasury.core.translate.TranslateSession(upper,
        { com.pdftreasury.core.translate.Detection("en", 0.99) }, target, null, com.pdftreasury.core.translate.Cache(null), null, null)

    // ---- 1. Scan & Compress (book mode) -----------------------------------------
    @Test fun t1_bookFromTextPdf() {
        val book = Book.create(ctx, "test book")
        book.addFiles(ctx, listOf(file(asset("text_1page.pdf"))))
        val r = book.finish(ctx, 100.0, false, Session.settings.compressSettings(), null, null)
        val info = "1 page: ${r.size} bytes ${r.summary()}"
        log(info)
        assertTrue(info, r.ok && r.size <= 100 * 1024)
        val checks = book.readability(ctx, r.file!!, null, null)
        log("readability $checks")
        assertTrue("readability $checks", checks.all { it != null && it >= com.pdftreasury.core.TextSimilarity.WARN_BELOW })
    }

    /** 5 pages: fits in 100 KB, or the smallest readable size is close to it. */
    @Test fun t2_bookFivePagesTotalAndPerPage() {
        val book = Book.create(ctx, "five")
        book.addFiles(ctx, listOf(file(asset("text_5page.pdf"))))
        assertEquals(5, book.pages.size)
        val r = book.finish(ctx, 100.0, false, Session.settings.compressSettings(), null, null)
        log("5 pages total: ${r.size} ok=${r.ok} ${r.summary()}")
        if (!r.ok) { assertEquals(150, r.bwDpi); assertTrue(r.size <= 110 * 1024) }
        val pp = book.finish(ctx, 30.0, true, Session.settings.compressSettings(), null, null)
        log("5 pages per-page 30 KB: ${pp.size} ok=${pp.ok} over=${pp.overBudget}")
        assertTrue(pp.perPageBudget)
        // reorder / rotate / delete keep the book consistent
        val ids = book.pages.map { it.id }
        book.reorder(ids.reversed()); assertEquals(ids.reversed(), book.pages.map { it.id })
        book.rotate(setOf(ids[0]), 1); assertEquals(1, book.page(ids[0]).rotation)
        book.delete(setOf(ids[1])); assertEquals(4, Book.open(ctx, book.id).pages.size)
    }

    @Test fun t3_bookFromPhonePhotoAndOpenSpread() {
        val book = Book.create(ctx, "photos")
        book.addFiles(ctx, listOf(file(phonePhoto("phone.jpg"))))
        val (raw, dpi, _) = book.raw(ctx, book.pages[0])
        log("phone page ${raw.cols()}x${raw.rows()} @ $dpi")
        assertTrue("corners not found - page not flattened", raw.rows() > raw.cols())
        raw.release()
        book.addFiles(ctx, listOf(file(phonePhoto("spread.jpg"))), two = true)
        assertEquals(listOf(null, "L", "R"), book.pages.map { it.half })
        val r = book.finish(ctx, 150.0, false, Session.settings.compressSettings(), null, null)
        log("photos: ${r.size} bytes ok=${r.ok} ${r.summary()}")
        assertEquals(3, r.pages.size)
    }

    // ---- 2. Compress PDF -------------------------------------------------------------
    @Test fun t4_compressPhotoPdf() {
        val src = file(photoPdf("photo_page.pdf"))
        val dst = out("photo_small.pdf")
        val r = PdfKit.compress(src, dst, 100.0, null, null, 150, 40, null, null)
        log("compress photo: ${src.length()} -> ${r.size} ok=${r.ok} ${r.summary()} ${r.notes}")
        assertTrue(r.size < src.length())
        assertEquals(1, pages(dst))
        val text = textPdf("text_compress.pdf", 2)
        val t = PdfKit.compress(text, out("t.pdf"), 100.0, null, null, 150, 40, null, null)
        log("compress text-only: ${text.length()} -> ${t.size} ok=${t.ok} ${t.notes}")
        assertEquals("text-only PDF must stay valid", 2, pages(t.file))
        assertTrue("no images: nothing to recompress", t.imagesTotal == 0 && t.size <= text.length() + 1024)
        assertTrue(pdfText(t.file).contains("Sample Document"))
    }

    // ---- 3. PDF Tools: merge / split ---------------------------------------------------
    @Test fun t5_mergeAndSplit() {
        val a = textPdf("a.pdf", 3)
        val img = file(phonePhoto("merge.jpg"))
        val merged = out("merged.pdf")
        PdfKit.merge(ctx, listOf(PdfKit.PageRef(a, 2), PdfKit.PageRef(img, 0), PdfKit.PageRef(a, 0, 90), PdfKit.PageRef(a, 1)), merged)
        assertEquals(4, pages(merged))
        assertTrue(PdfText.pages(merged)[0].joinToString { it.text }.contains("Page 3"))
        val parts = PdfKit.split(merged, "ranges", merged.parentFile!!, "1-2, 4")
        assertEquals(listOf(2, 1), parts.map { pages(it) })
        val every = PdfKit.split(merged, "every", File(merged.parentFile, "e"), every = 3)
        assertEquals(listOf(3, 1), every.map { pages(it) })
        val zip = PdfKit.pack(every, merged.parentFile!!, "parts")
        assertTrue(zip.name.endsWith(".zip") && zip.length() > 0)
        try { PdfKit.split(merged, "ranges", merged.parentFile!!, "3-9"); throw AssertionError("expected an error") }
        catch (e: com.pdftreasury.core.RangeException) { assertTrue(e.message!!, e.message!!.contains("4 page")) }
    }

    // ---- 4. Convert --------------------------------------------------------------------
    @Test fun t6_convert() {
        val R = com.pdftreasury.core.convert.ConvertRegistry
        val dir = File(ctx.cacheDir, "conv").apply { deleteRecursively(); mkdirs() }
        val docx = File(dir, "report.docx")
        Docx.write(Doc(listOf(
            Heading(1, listOf(Run("Quarterly report"))),
            Para(listOf(Run("Hello "), Run("world", bold = true))),
            Para(listOf(Run("नमस्ते दुनिया - हिन्दी पाठ"))),
            Table(listOf(listOf(Cell.of("Item", true), Cell.of("Qty", true)),
                listOf(Cell.of("Pens"), Cell.of("12", alignRight = true)))),
        )), docx)
        val pdf = R.convert(docx, Fmt.PDF, dir).output
        val text = pdfText(pdf)
        log("docx->pdf text: $text")
        assertTrue(text, text.contains("Quarterly report") && text.contains("Pens"))
        val back = R.convert(pdf, Fmt.DOCX, File(dir, "b")).output
        assertTrue(Docx.read(back).plainText().contains("Quarterly report"))
        val xlsx = R.convert(docx, Fmt.XLSX, dir).output
        val xpdf = R.convert(xlsx, Fmt.PDF, File(dir, "x")).output
        assertTrue(pdfText(xpdf).contains("Pens"))
        val jpgs = R.convert(textPdf("pages.pdf", 2), Fmt.JPG, dir)
        assertTrue(jpgs.output.name.endsWith(".zip"))
        val png = R.convert(textPdf("one.pdf", 1), Fmt.PNG, dir).output
        assertTrue(android.graphics.BitmapFactory.decodeFile(png.path).width > 1000)
        val imgPdf = R.convert(file(phonePhoto("conv.jpg")), Fmt.PDF, dir).output
        assertEquals(1, pages(imgPdf))
        val pptx = R.convert(pdf, Fmt.PPTX, dir).output
        assertTrue(Pptx.slidePaths(Ooxml.readZip(pptx)).isNotEmpty())
        val txt = R.convert(pdf, Fmt.TXT, File(dir, "t")).output
        assertTrue(txt.readText().contains("Hello"))
        // a scanned PDF (no text layer) is read with OCR
        val scanned = R.convert(imgPdf, Fmt.TXT, File(dir, "s"))
        log("ocr text: ${scanned.output.readText().take(200)} ${scanned.notes}")
        assertTrue(scanned.notes.any { it.contains("OCR") })
        assertTrue(R.targets(Fmt.PDF).size >= 8)
        try { R.convert(File(dir, "old.doc").apply { writeText("x") }, Fmt.PDF, dir); throw AssertionError() }
        catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("LibreOffice")) }
    }

    // ---- 5. Translate --------------------------------------------------------------------
    @Test fun t7_translatePdfKeepsLayout() {
        val src = textPdf("tr.pdf", 1)
        val dst = out("tr_fr.pdf")
        val s = session()
        val notes = PdfTranslator.translate(ctx, src, dst, s, false, dst.parentFile!!)
        log("translate notes $notes")
        val t = pdfText(dst)
        assertTrue(t.take(300), t.contains("SAMPLE DOCUMENT"))
        assertFalse("original text must be removed", t.contains("Sample Document"))
        val bi = out("tr_bi.pdf")
        PdfTranslator.translate(ctx, src, bi, session(), true, bi.parentFile!!)
        PdfBytesRenderer(bi).use { r -> val p = r.render(0, 72.0); assertTrue(p.width > p.height) }
        // scanned page: OCR + painted-over boxes
        val scan = out("scan.pdf")
        PdfKit.imageDoc(ctx, file(phonePhoto("tr.jpg"))).use { it.save(scan) }
        val so = out("scan_fr.pdf")
        val n2 = PdfTranslator.translate(ctx, scan, so, session(), false, so.parentFile!!)
        log("scanned translate $n2")
        assertTrue(n2.any { it.contains("OCR") })
    }

    @Test fun t8_languageDetectionOnDevice() {
        val en = MlKitDetector.detect("This is a sentence written in plain English about the weather today.")
        val hi = MlKitDetector.detect("यह हिन्दी में लिखा गया एक वाक्य है जो मौसम के बारे में है।")
        log("detect en=$en hi=$hi")
        assertEquals("en", en?.code)
        assertEquals("hi", hi?.code)
        val docx = out("t.docx")
        Docx.write(Doc(listOf(Para(listOf(Run("Good morning everyone, the meeting starts at ten."))))), docx)
        val s = com.pdftreasury.core.translate.TranslateSession(upper, MlKitDetector, "hi", null, com.pdftreasury.core.translate.Cache(null), null, null)
        val o = out("t_hi.docx")
        com.pdftreasury.core.translate.DocTranslator.docx(docx, o, s)
        assertEquals("en", s.sourceUsed)
        assertTrue(Docx.read(o).plainText().contains("GOOD MORNING"))
    }

    // ---- screens ---------------------------------------------------------------------------
    @Test fun t9_everyScreenOpens() {
        ActivityScenario.launch(HomeActivity::class.java).use { s ->
            assertEquals(Lifecycle.State.RESUMED, s.state); screenshot("01_home")
        }
        val pdf = textPdf("screens.pdf", 3)
        val files = arrayListOf(pdf.absolutePath)
        listOf(CompressActivity::class.java to "02_compress", PdfToolsActivity::class.java to "03_pdftools",
            ConvertActivity::class.java to "05_convert", TranslateActivity::class.java to "06_translate").forEach { (cls, name) ->
            ActivityScenario.launch<ToolActivity>(Intent(ctx, cls).putStringArrayListExtra(HomeActivity.EXTRA_FILES, files)).use { s ->
                assertEquals(name, Lifecycle.State.RESUMED, s.state); screenshot(name)
            }
        }
        val book = Book.create(ctx, "screens")
        book.addFiles(ctx, listOf(file(phonePhoto("screens.jpg")), pdf))
        ActivityScenario.launch<ScanActivity>(Intent(ctx, ScanActivity::class.java).putExtra(ScanActivity.EXTRA_BOOK, book.id)).use { s ->
            assertEquals(Lifecycle.State.RESUMED, s.state); screenshot("04_scan")
        }
        val page = book.pages[0]
        ActivityScenario.launch<CornerActivity>(Intent(ctx, CornerActivity::class.java)
            .putExtra(CornerActivity.EXTRA_BOOK, book.id).putExtra(CornerActivity.EXTRA_PAGE, page.id)).use { screenshot("07_corners") }
        ActivityScenario.launch<PagePreviewActivity>(Intent(ctx, PagePreviewActivity::class.java)
            .putExtra(PagePreviewActivity.EXTRA_BOOK, book.id).putExtra(PagePreviewActivity.EXTRA_PAGE, page.id)).use {
            waitFor(120_000) { var done = false; it.onActivity { a -> done = !a.findViewById<android.widget.TextView>(R.id.info).text.startsWith("Scanning") }; done }
            screenshot("08_before_after")
        }
        ActivityScenario.launch<FinalPreviewActivity>(Intent(ctx, FinalPreviewActivity::class.java)
            .putExtra(FinalPreviewActivity.EXTRA_FILE, pdf.absolutePath)).use { screenshot("09_final_preview") }
        ActivityScenario.launch(SettingsActivity::class.java).use { screenshot("10_settings") }
    }

    @Test fun t10_shareIntentOpensTheRightTool() {
        val f = textPdf("shared.pdf", 1)
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val inst = InstrumentationRegistry.getInstrumentation()
        val monitor = inst.addMonitor(CompressActivity::class.java.name, null, false)
        val i = Intent(ctx, HomeActivity::class.java).setAction(Intent.ACTION_SEND).setType("application/pdf")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ActivityScenario.launch<HomeActivity>(i).use {
            val a = inst.waitForMonitorWithTimeout(monitor, 30_000)
            assertNotNull("Compress didn't open for a shared PDF", a)
            assertEquals("shared.pdf", File(a.intent.getStringArrayListExtra(HomeActivity.EXTRA_FILES)!![0]).name)
            a.finish()
        }
    }

    // ---- auto-crop (document mode) ----------------------------------------------------------
    @Test fun t11_autoCropPhotoAndPhotographedPdfPage() {
        val book = Book.create(ctx, "autocrop")
        val photo = file(phonePhoto("ac.jpg"))
        val photoPdf = out("photographed.pdf")
        PdfKit.imageDoc(ctx, photo).use { it.save(photoPdf) }               // a PDF made of phone photos
        val typed = textPdf("typed.pdf", 1)                                  // a normal digital PDF
        book.addFiles(ctx, listOf(file(phonePhoto("ac2.jpg")), photoPdf, typed))
        val (a, _, _) = book.raw(ctx, book.pages[0])
        val (b, _, _) = book.raw(ctx, book.pages[1])
        val (c, _, _) = book.raw(ctx, book.pages[2])
        log("auto-crop: photo ${a.cols()}x${a.rows()} ${book.pages[0].crop}, photographed pdf ${b.cols()}x${b.rows()} ${book.pages[1].crop} photo=${book.pages[1].photo}, typed ${c.cols()}x${c.rows()} '${book.pages[2].crop}' photo=${book.pages[2].photo}")
        assertEquals("cropped", book.pages[0].crop)
        assertEquals(true, book.pages[1].photo)
        assertEquals("cropped", book.pages[1].crop)
        assertEquals(false, book.pages[2].photo)
        assertEquals("", book.pages[2].crop)
        // the flattened page is the paper: portrait, and about letter-shaped (11/8.5 = 1.29)
        val ratio = b.rows().toDouble() / b.cols()
        assertTrue("ratio $ratio", ratio in 1.15..1.45)
        assertEquals(612.0, c.cols() * 72.0 / 300, 2.0)               // the typed page is untouched
        // switching auto-crop off rescans without cropping
        book.changeAutoCrop(false)
        assertTrue(book.pages.all { it.stale })
        val (b2, _, _) = book.raw(ctx, book.pages[1])
        assertTrue(b2.cols() > b.cols())
        // manual corners on a PDF page win
        book.changeAutoCrop(true)
        book.setCorners(book.pages[1], listOf(org.opencv.core.Point(0.0, 0.0), org.opencv.core.Point(1000.0, 0.0), org.opencv.core.Point(1000.0, 1400.0), org.opencv.core.Point(0.0, 1400.0)))
        val (b3, _, _) = book.raw(ctx, book.pages[1])
        log("manual corners: ${b3.cols()}x${b3.rows()}")
        assertTrue(kotlin.math.abs(b3.rows().toDouble() / b3.cols() - 1.4) < 0.05)
        listOf(a, b, c, b2, b3).forEach { it.release() }
    }

    // ---- big documents ------------------------------------------------------------------------
    /** A long PDF made quickly (vector text pages). */
    private fun longPdf(name: String, pages: Int): File {
        val doc = PdfDocument()
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13f }
        for (i in 1..pages) {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(612, 792, i).create())
            page.canvas.drawColor(Color.WHITE)
            page.canvas.drawText("Long document - page $i", 72f, 90f, p.apply { textSize = 20f })
            p.textSize = 12f
            for (l in 0 until 30) page.canvas.drawText(words.shuffled(Random(i * 100L + l)).take(9).joinToString(" "), 72f, 130f + l * 20, p)
            doc.finishPage(page)
        }
        val f = File(dir, name)
        f.outputStream().use { doc.writeTo(it) }
        doc.close()
        return f
    }

    @Test fun t12_bigBook150Pages() {
        val src = longPdf("long150.pdf", 150)
        val book = Book.create(ctx, "big")
        book.addFiles(ctx, listOf(src))
        assertEquals(150, book.pages.size)
        val t0 = System.currentTimeMillis()
        val rt = Runtime.getRuntime()
        var peak = 0L
        val r = book.finish(ctx, 40.0, true, Session.settings.compressSettings(), { _, _ ->
            peak = maxOf(peak, rt.totalMemory() - rt.freeMemory())
        }, null)
        log("150-page book: ${r.size / 1024} KB in ${(System.currentTimeMillis() - t0) / 1000}s ok=${r.ok} peak heap ${peak / 1048576} MB of ${rt.maxMemory() / 1048576} MB")
        assertNotNull(r.file)
        assertEquals(150, pages(r.file!!))
        assertTrue("heap ${peak / 1048576} MB", peak < rt.maxMemory() / 2)
        // the reopened book knows all its pages are done
        assertTrue(Book.open(ctx, book.id).pages.none { it.stale })
        // and it saves by streaming
        val (uri, _) = Output.saveFile(ctx, r.file!!, "big_test.pdf")
        val buf = ByteArray(256 * 1024)
        var n = 0L
        ctx.contentResolver.openInputStream(uri)!!.use { while (true) { val k = it.read(buf); if (k < 0) break; n += k } }
        assertEquals(r.file!!.length(), n)
    }

    @Test fun t13_compressPdfWithManyImages() {
        // 30 photo pages -> the large-PDF path (one image in memory at a time)
        val doc = PdfDocument()
        for (i in 1..30) {
            val img = noisePhoto(900, 1200, i.toLong())   // distinct images (PdfDocument shares identical bitmaps)
            val page = doc.startPage(PdfDocument.PageInfo.Builder(612, 792, i).create())
            page.canvas.drawBitmap(img, null, android.graphics.RectF(36f, 36f, 576f, 756f), null)
            page.canvas.drawText("photo page $i", 40f, 30f, Paint())
            doc.finishPage(page)
        }
        val src = File(dir, "many_images.pdf")
        src.outputStream().use { doc.writeTo(it) }
        doc.close()
        val dst = out("many_small.pdf")
        val r = PdfKit.compress(src, dst, 1500.0, null, null, 150, 40, null, null)
        log("30 images: ${src.length() / 1024} KB -> ${r.size / 1024} KB ok=${r.ok} ${r.summary()} ${r.notes}")
        assertTrue(r.notes.any { it.startsWith("large PDF") })
        assertEquals(30, pages(dst))
        assertTrue(r.size < src.length())
        if (r.ok) assertTrue(r.size <= 1500 * 1024)
        assertTrue(pdfText(dst).contains("photo page 7"))
    }

    @Test fun t14_strictSizeAlwaysMeetsTheTarget() {
        // a photographed page in grayscale at 100 KB per page (the case that used to stop at "smallest readable size")
        val book = Book.create(ctx, "strict")
        book.addFiles(ctx, listOf(file(phonePhoto("strict.jpg"))))
        book.setMode(book.pages.map { it.id }.toSet(), ScanMode.GRAY.name)
        val r = book.finish(ctx, 40.0, true, Session.settings.compressSettings(), null, null)
        log("strict book 40 KB/page: ${r.size} ok=${r.ok} below=${r.belowReadable} ${r.pages.map { it.nbytes }}")
        assertTrue(r.ok && r.pages.all { it.nbytes <= 40 * 1024 })
        // Compress PDF: photo page and a text-only PDF (fonts can't shrink: pages become images)
        val photo = PdfKit.compress(file(photoPdf("strict_photo.pdf")), out("strict_photo_small.pdf"), 60.0, null, null, 150, 40, null, null, strict = true)
        log("strict compress photo 60 KB: ${photo.size} ok=${photo.ok} ${photo.notes}")
        assertTrue(photo.ok && photo.size <= 60 * 1024)
        val text = textPdf("strict_text.pdf", 2)
        val t = PdfKit.compress(text, out("strict_text_small.pdf"), 50.0, null, null, 150, 40, null, null, strict = true)
        log("strict compress text ${text.length()} -> ${t.size} ok=${t.ok} ${t.notes}")
        assertTrue(t.ok && t.size <= 50 * 1024)
        assertEquals(2, pages(t.file))
    }
}
