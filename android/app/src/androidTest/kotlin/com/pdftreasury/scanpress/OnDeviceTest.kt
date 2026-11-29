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
 * End-to-end on a real Android system (run in CI on an emulator):
 * generated PDFs/photos -> scan -> compress -> save -> on-device OCR check,
 * plus every screen opened once, with screenshots saved for review.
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
        InstrumentationRegistry.getInstrumentation().runOnMainSync { Session.clear() }
        Session.settings.targetKb = 100
        Session.settings.minDpi = 150
        Session.settings.ocrCheck = true
        Session.settings.useJbig2 = true
        Session.settings.confirmCorners = false
        Session.settings.defaultMode = ScanMode.BW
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
    private fun textPdf(name: String, pages: Int): Uri {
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

    private fun noisePhoto(w: Int, h: Int): Bitmap {
        val r = Random(7)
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
    private fun waitFor(timeoutMs: Long = 300_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            assertTrue("timed out", System.currentTimeMillis() < end)
            Thread.sleep(100)
        }
    }

    private fun add(uri: Uri): Document {
        val before = Session.docs.size
        InstrumentationRegistry.getInstrumentation().runOnMainSync { Session.addFiles(listOf(uri)) {} }
        waitFor { Session.docs.size > before && !Session.run.value.running }
        return Session.docs.last()
    }

    private fun runDoc(doc: Document): DocJob {
        val previous = Session.jobs[doc.id]
        InstrumentationRegistry.getInstrumentation().runOnMainSync { Session.runOne(doc) }
        waitFor { Session.jobs[doc.id] != null && Session.jobs[doc.id] !== previous && !Session.run.value.running }
        return Session.jobs[doc.id]!!
    }

    private fun screenshot(name: String) {
        Thread.sleep(1200)
        val bmp = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val out = File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "screenshots").apply { mkdirs() }
        File(out, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun log(msg: String) = Log.i("ScanPressTest", msg)

    // ---- tests -------------------------------------------------------------------
    @Test fun t1_onePageTextPdf() {
        val job = runDoc(add(asset("text_1page.pdf")))
        val info = "1 page: ${job.result.size} bytes ${job.result.summary()} checks=${job.checks.map { it.similarity }}"
        log(info)
        assertTrue(info, job.result.ok && job.saved)
        assertTrue(info, job.result.size <= 100 * 1024)
        assertTrue(job.ocrRan)
        assertTrue("readability: ${job.warnings}", job.checks.all { it.similarity != null && !it.warn })
    }

    /** The desktop's 5-page sample. On the desktop (MuPDF rendering) it fits at
     *  98.6 KB; Android's PdfRenderer anti-aliases glyph edges a little heavier
     *  (~3%), so here it may land just above 100 KB. Either it fits, or the app
     *  must stop, offer the smallest readable size (close to the target), and
     *  that file must be readable once saved. */
    @Test fun t2_fivePageTextPdf() {
        val job = runDoc(add(asset("text_5page.pdf")))
        val info = "5 pages: ${job.result.size} bytes ${job.result.summary()} ok=${job.result.ok} " +
            "pages=${job.result.pages.map { it.nbytes }}"
        log(info)
        if (job.result.ok) {
            assertTrue(info, job.saved && job.result.size <= 100 * 1024)
        } else {
            assertFalse(info, job.saved)
            assertEquals(info, 150, job.result.bwDpi)
            assertTrue(info, job.result.size <= 110 * 1024)
            InstrumentationRegistry.getInstrumentation().runOnMainSync { Session.saveSmallest(job) }
            waitFor { job.saved && !Session.run.value.running }
        }
        log("5 pages checks=${job.checks.map { it.similarity }}")
        assertEquals(info, 5, job.checks.size)
        assertTrue("readability: ${job.warnings}", job.checks.all { it.similarity != null && !it.warn })
    }

    /** Denser pages than the sample: if they can't fit, the app must offer the
     *  smallest readable size, and saving it must give a readable file. */
    @Test fun t2b_denseFivePagesSmallestReadable() {
        val job = runDoc(add(textPdf("dense_5page.pdf", 5)))
        log("dense 5 pages: ${job.result.size} bytes ${job.result.summary()} ok=${job.result.ok}")
        if (!job.result.ok) {
            assertFalse(job.saved)
            assertEquals(150, job.result.bwDpi)
            InstrumentationRegistry.getInstrumentation().runOnMainSync { Session.saveSmallest(job) }
            waitFor { job.saved && !Session.run.value.running }
        }
        assertTrue(job.saved)
        assertEquals(5, job.checks.size)
        assertTrue("readability: ${job.warnings} ${job.checks.map { it.similarity }}",
            job.checks.all { it.similarity != null && !it.warn })
    }

    @Test fun t3_photoPageSmallestReadableSize() {
        val doc = add(photoPdf("photo_page.pdf"))
        doc.pages.forEach { it.mode = ScanMode.COLOR }
        val job = runDoc(doc)
        log("photo: ${job.result.size} bytes ${job.result.summary()}")
        assertFalse("photo unexpectedly fit: ${job.result.size}", job.result.ok)
        assertFalse(job.saved)
        assertEquals(150, job.result.lossyDpi)
        assertEquals(40, job.result.quality)
        // [Save at X KB]
        InstrumentationRegistry.getInstrumentation().runOnMainSync { Session.saveSmallest(job) }
        waitFor { job.saved && !Session.run.value.running }
        assertNotNull(job.savedUri)
        val written = ctx.contentResolver.openInputStream(job.savedUri!!)!!.use { it.readBytes() }
        assertEquals(job.result.size, written.size)
    }

    @Test fun t4_phonePhoto() {
        val doc = add(phonePhoto("phone.jpg"))
        val p = doc.pages[0]
        log("phone corners found=${p.cornersFound} ${p.corners}")
        assertTrue("corners not found", p.cornersFound)
        val job = runDoc(doc)
        val info = "phone: ${job.result.size} bytes ${job.result.summary()} checks=${job.checks.map { it.similarity }}"
        log(info)
        assertTrue(info, job.result.ok && job.saved)
    }

    @Test fun t5_screensOpenAndScreenshots() {
        val text = add(textPdf("screens.pdf", 3))
        val photo = add(phonePhoto("screens.jpg"))
        val pdfPhoto = add(photoPdf("screens_photo.pdf"))
        pdfPhoto.pages.forEach { it.mode = ScanMode.COLOR }
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            assertEquals(Lifecycle.State.RESUMED, s.state)
            screenshot("1_pages")
            runDoc(text); runDoc(pdfPhoto)
            s.onActivity { it.findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabs).getTabAt(1)?.select() }
            screenshot("2_results")
        }
        val page = photo.pages[0]
        ActivityScenario.launch<CornerActivity>(Intent(ctx, CornerActivity::class.java)
            .putExtra(CornerActivity.EXTRA_PAGE, page.id)).use { screenshot("3_corners") }
        ActivityScenario.launch<PagePreviewActivity>(Intent(ctx, PagePreviewActivity::class.java)
            .putExtra(PagePreviewActivity.EXTRA_PAGE, page.id)).use {
            waitFor(120_000) { var done = false; it.onActivity { a -> done = !a.findViewById<android.widget.TextView>(R.id.info).text.startsWith("Scanning") }; done }
            screenshot("4_before_after")
        }
        ActivityScenario.launch<FinalPreviewActivity>(Intent(ctx, FinalPreviewActivity::class.java)
            .putExtra(FinalPreviewActivity.EXTRA_DOC, text.id)).use { screenshot("5_final_preview") }
        ActivityScenario.launch(SettingsActivity::class.java).use { screenshot("6_settings") }
    }

    @Test fun t6_shareIntentIsAccepted() {
        val f = File(textPdf("shared.pdf", 1).path!!)
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val i = Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("application/pdf")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val before = Session.docs.size
        ActivityScenario.launch<MainActivity>(i).use {
            waitFor(60_000) { Session.docs.size > before && !Session.run.value.running }
        }
        assertEquals("shared.pdf", Session.docs.last().name)
    }
}
