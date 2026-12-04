package com.pdftreasury.scanpress

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import com.pdftreasury.core.CancelledException
import com.pdftreasury.core.Compressor
import com.pdftreasury.core.Encoders
import com.pdftreasury.core.Ranges
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.contentstream.PDFGraphicsStreamEngine
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDDocumentInformation
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImage
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Merge / split / compress existing PDFs with PdfBox-Android (no rasterising). */
object PdfKit {
    @Volatile private var ready = false

    fun init(ctx: Context) {
        if (!ready) { PDFBoxResourceLoader.init(ctx.applicationContext); ready = true }
    }

    private fun mem() = MemoryUsageSetting.setupMixed(64L * 1024 * 1024)

    fun load(file: File): PDDocument {
        val d = PDDocument.load(file, mem())
        if (d.isEncrypted) { d.close(); throw IllegalArgumentException("${file.name} is password protected") }
        return d
    }

    val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif")

    fun isImage(f: File) = f.extension.lowercase() in IMAGE_EXTS

    /** One image -> a one-page PDF document (page sized like a scan; JPEG kept as is). */
    fun imageDoc(ctx: Context, f: File): PDDocument {
        val doc = PDDocument()
        val bmp = Inputs.loadBitmap(ctx, android.net.Uri.fromFile(f), 4096)
        val long = max(bmp.width, bmp.height).toFloat()
        val dpi = if (long > 11.69f * 72) long / 11.69f else 150f
        val page = PDPage(PDRectangle(bmp.width / dpi * 72, bmp.height / dpi * 72))
        doc.addPage(page)
        val img: PDImageXObject = if (f.extension.lowercase() in setOf("jpg", "jpeg") && !needsRotation(f))
            JPEGFactory.createFromStream(doc, f.inputStream()) else LosslessFactory.createFromImage(doc, bmp)
        PDPageContentStream(doc, page).use { it.drawImage(img, 0f, 0f, page.mediaBox.width, page.mediaBox.height) }
        return doc
    }

    private fun needsRotation(f: File): Boolean = runCatching {
        androidx.exifinterface.media.ExifInterface(f.absolutePath)
            .getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, 1) !in setOf(0, 1)
    }.getOrDefault(false)

    fun openAny(ctx: Context, f: File): PDDocument = if (isImage(f)) imageDoc(ctx, f) else load(f)

    /** Per page: true when it is a picture of paper (an image, no real text layer), so auto-crop may apply. */
    fun photoPages(f: File): BooleanArray = runCatching {
        load(f).use { doc ->
            val strip = com.tom_roush.pdfbox.text.PDFTextStripper()
            BooleanArray(doc.numberOfPages) { i ->
                val page = doc.getPage(i)
                val res = page.resources
                val hasImage = res != null && res.xObjectNames.any { n -> runCatching { res.isImageXObject(n) }.getOrDefault(false) }
                if (!hasImage) return@BooleanArray false
                strip.startPage = i + 1; strip.endPage = i + 1
                val text = runCatching { strip.getText(doc) }.getOrDefault("")
                text.count { it.isLetterOrDigit() } < 20          // scanners' OCR layers aside, photos carry no text
            }
        }
    }.getOrElse { BooleanArray(0) }

    fun pageCount(ctx: Context, f: File): Int = if (isImage(f)) 1 else Inputs.pdfPageCount(ctx, android.net.Uri.fromFile(f))

    fun thumbnail(ctx: Context, f: File, index: Int, maxSide: Int = 300): Bitmap =
        if (isImage(f)) Inputs.scaled(Inputs.loadBitmap(ctx, android.net.Uri.fromFile(f), 1024), maxSide)
        else Inputs.pdfThumbnail(ctx, android.net.Uri.fromFile(f), index, maxSide)

    // ---- merge ----------------------------------------------------------------------
    data class PageRef(val file: File, val index: Int, val rotation: Int = 0)

    fun merge(ctx: Context, pages: List<PageRef>, out: File, progress: ((Double, String) -> Unit)? = null,
              cancel: (() -> Boolean)? = null) {
        require(pages.isNotEmpty()) { "Nothing to merge" }
        val opened = HashMap<File, PDDocument>()
        val result = PDDocument(mem())
        try {
            pages.forEachIndexed { i, ref ->
                if (cancel?.invoke() == true) throw CancelledException()
                progress?.invoke(i.toDouble() / pages.size, "Adding ${ref.file.name}")
                val src = opened.getOrPut(ref.file) { openAny(ctx, ref.file) }
                val p = result.importPage(src.getPage(ref.index))
                // importPage shares resources; inherit attributes the page may lack
                val orig = src.getPage(ref.index)
                p.mediaBox = orig.mediaBox; p.cropBox = orig.cropBox
                p.resources = orig.resources
                p.rotation = (orig.rotation + ref.rotation) % 360
            }
            result.documentInformation = PDDocumentInformation()
            result.save(out)
        } finally {
            result.close(); opened.values.forEach { it.close() }
        }
    }

    // ---- split ------------------------------------------------------------------------------
    fun extract(src: PDDocument, pages: List<Int>, out: File) {
        val d = PDDocument(mem())
        try {
            for (i in pages) {
                val orig = src.getPage(i)
                val p = d.importPage(orig)
                p.mediaBox = orig.mediaBox; p.cropBox = orig.cropBox; p.resources = orig.resources; p.rotation = orig.rotation
            }
            d.save(out)
        } finally { d.close() }
    }

    /** mode: pages | ranges | every | pick. Returns the written files. */
    fun split(file: File, mode: String, outDir: File, ranges: String = "", every: Int = 1, picked: List<Int> = emptyList(),
              progress: ((Double, String) -> Unit)? = null, cancel: (() -> Boolean)? = null): List<File> {
        outDir.mkdirs()
        val stem = file.nameWithoutExtension
        load(file).use { src ->
            val n = src.numberOfPages
            val groups = when (mode) {
                "pages" -> (0 until n).map { listOf(it) }
                "ranges" -> Ranges.parse(ranges, n)
                "every" -> Ranges.everyN(n, every)
                "pick" -> { if (picked.isEmpty()) throw com.pdftreasury.core.RangeException("Tap the pages you want to extract first"); listOf(picked.sorted().distinct()) }
                else -> error(mode)
            }
            return groups.mapIndexed { k, g ->
                if (cancel?.invoke() == true) throw CancelledException()
                progress?.invoke(k.toDouble() / groups.size, "Writing part ${k + 1}/${groups.size}")
                val name = if (mode == "pick") "${stem}_extracted.pdf" else "${stem}_p${Ranges.label(g)}.pdf"
                File(outDir, name).also { extract(src, g, it) }
            }
        }
    }

    /** One file as is; several zipped into name.zip. */
    fun pack(files: List<File>, outDir: File, name: String): File {
        if (files.size == 1) return files[0]
        val z = File(outDir, "$name.zip")
        ZipOutputStream(z.outputStream().buffered()).use { zo ->
            files.forEach { f -> zo.putNextEntry(ZipEntry(f.name)); f.inputStream().use { it.copyTo(zo) }; zo.closeEntry() }
        }
        return z
    }

    // ---- compress existing PDFs ------------------------------------------------------------
    enum class Preset(val label: String, val targetKb: Double?, val dpi: Int?, val quality: Int?) {
        MAX("Max (≤100 KB)", 100.0, null, null), BALANCED("Balanced", null, 150, 65),
        HIGH("High quality", null, 220, 85), CUSTOM("Custom size (KB)", 100.0, null, null)
    }

    class CompressResult(val ok: Boolean, val file: File, val originalSize: Long, val targetBytes: Int?, val dpi: Int?,
                         val quality: Int?, val imagesTotal: Int, val imagesRecompressed: Int, val notes: List<String>) {
        val size: Long get() = file.length()
        fun summary() = if (dpi == null) "no images recompressed" else
            "images ≤$dpi DPI, JPEG q$quality ($imagesRecompressed/$imagesTotal recompressed)"
    }

    private class ImageUse(val image: PDImageXObject, var effDpi: Double)

    /** Finds every drawn image and how large it is drawn (its effective DPI). */
    private class ImageFinder(page: PDPage, val found: LinkedHashMap<COSStream, ImageUse>) : PDFGraphicsStreamEngine(page) {
        override fun drawImage(pdImage: PDImage) {
            val img = pdImage as? PDImageXObject ?: return       // inline images are left alone
            val m = graphicsState.currentTransformationMatrix
            val wIn = max(hypot(m.scaleX.toDouble(), m.shearY.toDouble()), 1e-3) / 72.0
            val hIn = max(hypot(m.shearX.toDouble(), m.scaleY.toDouble()), 1e-3) / 72.0
            val eff = max(img.width / wIn, img.height / hIn)
            val use = found[img.cosObject]
            if (use == null) found[img.cosObject] = ImageUse(img, eff) else use.effDpi = min(use.effDpi, eff)
        }
        override fun appendRectangle(p0: PointF, p1: PointF, p2: PointF, p3: PointF) = Unit
        override fun clip(windingRule: android.graphics.Path.FillType) = Unit
        override fun moveTo(x: Float, y: Float) = Unit
        override fun lineTo(x: Float, y: Float) = Unit
        override fun curveTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) = Unit
        override fun getCurrentPoint(): PointF = PointF()
        override fun closePath() = Unit
        override fun endPath() = Unit
        override fun strokePath() = Unit
        override fun fillPath(windingRule: android.graphics.Path.FillType) = Unit
        override fun fillAndStrokePath(windingRule: android.graphics.Path.FillType) = Unit
        override fun shadingFill(shadingName: COSName) = Unit
    }

    /** Every drawn image and its effective DPI, in a stable order. */
    private fun findImages(doc: PDDocument, cancel: (() -> Boolean)?): Pair<Int, List<ImageUse>> {
        val found = LinkedHashMap<COSStream, ImageUse>()
        doc.pages.forEach { p -> if (cancel?.invoke() == true) throw CancelledException(); ImageFinder(p, found).processPage(p) }
        return found.size to found.values.filter { u -> !u.image.isStencil && u.image.bitsPerComponent > 1 && u.image.cosObject.length >= 4 * 1024 }
    }

    /** The image at [d] DPI (never upscaled), decoded subsampled so huge scans fit in memory. */
    private fun decodeAt(u: ImageUse, d: Int): Mat? = runCatching {
        val img = u.image
        val scale = min(1.0, d / max(u.effDpi, 1.0))
        val sub = max(1, (1.0 / scale).toInt())
        val bmp = img.getImage(android.graphics.Rect(0, 0, img.width, img.height), sub) ?: return null
        val gray = img.colorSpace?.numberOfComponents == 1
        val argb = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false).also { bmp.recycle() }
        val rgb = Inputs.bitmapToRgb(argb); argb.recycle()
        val m = if (gray) Mat().also { Imgproc.cvtColor(rgb, it, Imgproc.COLOR_RGB2GRAY); rgb.release() } else rgb
        val tw = max(1.0, img.width * scale); val th = max(1.0, img.height * scale)
        if (m.cols() > tw * 1.02) Mat().also { Imgproc.resize(m, it, org.opencv.core.Size(tw, th), 0.0, 0.0, Imgproc.INTER_AREA); m.release() } else m
    }.getOrNull()

    private fun replaceImage(s: COSStream, jpg: ByteArray, gray: Boolean) {
        val dims = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeByteArray(jpg, 0, jpg.size, it) }
        s.createRawOutputStream().use { it.write(jpg) }
        s.setItem(COSName.FILTER, COSName.DCT_DECODE)
        s.setInt(COSName.WIDTH, dims.outWidth); s.setInt(COSName.HEIGHT, dims.outHeight)
        s.setInt(COSName.BITS_PER_COMPONENT, 8)
        s.setItem(COSName.COLORSPACE, if (gray) COSName.DEVICEGRAY else COSName.DEVICERGB)
        s.removeItem(COSName.DECODE_PARMS); s.removeItem(COSName.DECODE)
    }

    /**
     * Compress a PDF of any size. Memory holds one image at a time:
     *  1. a sample of up to 16 images is encoded on a DPI x quality grid,
     *  2. the total is predicted per (DPI, quality) from bytes-per-pixel,
     *  3. the same "highest DPI, then highest quality that fits" rule picks one,
     *  4. one pass re-encodes every image straight into the PDF; if the real
     *     file is still over, quality steps down and the pass repeats.
     */
    private fun compressLarge(src: File, out: File, imagesTotal: Int, notes: MutableList<String>, targetKb: Double?, dpi: Int?, quality: Int?,
                              minDpi: Int, minQuality: Int, progress: ((Double, String) -> Unit)?, cancel: (() -> Boolean)?, strict: Boolean = false): CompressResult {
        fun check() { if (cancel?.invoke() == true) throw CancelledException() }
        val target = targetKb?.let { (it * 1024).toInt() }
        val floor = max(150, minDpi)
        val dpis = (300 downTo floor step 25).toMutableList().also { if (it.last() != floor) it += floor }
        val grid = listOf(95, 85, 75, 65, 55, 47, 40).filter { it >= minQuality }.let { if (minQuality !in it) it + minQuality else it }
        var useDpi: Int; var useQ: Int; var ok = true

        // measure on the original
        val (orig, fixed, pixels, sampleSizes) = load(src).use { doc ->
            strip(doc)
            val (_, cands) = findImages(doc, cancel)
            val orig = cands.map { it.image.cosObject.length }
            doc.save(out)
            val fixed = out.length() - orig.sum()
            fun px(u: ImageUse, d: Int): Double { val s = min(1.0, d / max(u.effDpi, 1.0)); return u.image.width * s * u.image.height * s }
            val pixels = cands.map { u -> dpis.associateWith { px(u, it) } }
            val sample = if (cands.size <= 16) cands.indices.toList() else (0 until 16).map { it * (cands.size - 1) / 15 }.distinct()
            val sizes = HashMap<Int, Map<Pair<Int, Int>, Int>>()
            if (target != null) sample.forEachIndexed { k, i ->
                check()
                progress?.invoke(0.05 + 0.35 * k / sample.size, "Measuring image ${k + 1} of ${sample.size} (sample)")
                val big = decodeAt(cands[i], dpis[0]) ?: return@forEachIndexed
                val m = HashMap<Pair<Int, Int>, Int>()
                for (d in dpis) {
                    val s = min(1.0, d / max(cands[i].effDpi, 1.0)) / min(1.0, dpis[0] / max(cands[i].effDpi, 1.0))
                    val r = if (s < 0.999) Mat().also { Imgproc.resize(big, it, org.opencv.core.Size(max(1.0, big.cols() * s), max(1.0, big.rows() * s)), 0.0, 0.0, Imgproc.INTER_AREA) } else big
                    for (q in grid) m[d to q] = Encoders.jpeg(r, q).size
                    if (r !== big) r.release()
                }
                big.release()
                sizes[i] = m
            }
            Quad(orig, fixed, pixels, sizes)
        }
        fun sizeAt(m: Map<Pair<Int, Int>, Int>, d: Int, q: Int): Double {
            val hi = grid.filter { it >= q }.minOrNull() ?: grid.max(); val lo = grid.filter { it <= q }.maxOrNull() ?: grid.min()
            val a = m[d to hi]!!.toDouble(); val b = m[d to lo]!!.toDouble()
            return if (hi == lo) a else b + (a - b) * (q - lo) / (hi - lo)
        }
        fun predict(d: Int, q: Int): Double {
            val bpp = sampleSizes.entries.map { (i, m) -> sizeAt(m, d, q) / max(1.0, pixels[i][d]!!) }
            val mean = if (bpp.isEmpty()) 0.0 else bpp.average()
            return fixed + orig.indices.sumOf { i ->
                val e = sampleSizes[i]?.let { sizeAt(it, d, q) } ?: (pixels[i][d]!! * mean)
                if (e < 0.9 * orig[i]) e else orig[i].toDouble()
            }
        }
        if (target == null) { useDpi = dpi ?: 150; useQ = quality ?: 65 }
        else {
            val best = Compressor.searchDpiQuality(dpis, minQuality, 95) { d, q -> predict(d, q) <= target * 0.97 }
            if (best == null) { ok = false; useDpi = dpis.last(); useQ = minQuality } else { useDpi = best.first; useQ = best.second }
        }

        // one streaming pass (repeated with lower quality only if the real file is over)
        var replaced: Int
        while (true) {
            replaced = 0
            load(src).use { doc ->
                strip(doc)
                val (_, cands) = findImages(doc, cancel)
                cands.forEachIndexed { i, u ->
                    check()
                    progress?.invoke(0.4 + 0.55 * i / max(1, cands.size), "Image ${i + 1} of ${cands.size}: ${useDpi} DPI, JPEG q$useQ")
                    val m = decodeAt(u, useDpi) ?: return@forEachIndexed
                    val jpg = Encoders.jpeg(m, useQ)
                    val gray = m.channels() == 1
                    m.release()
                    if (jpg.size < 0.9 * u.image.cosObject.length) { replaceImage(u.image.cosObject, jpg, gray); replaced++ }
                }
                progress?.invoke(0.97, "Writing the PDF")
                doc.save(out)
            }
            if (target == null || out.length() <= target || useQ <= minQuality) break
            useQ = max(minQuality, useQ - 7)
            notes += "re-encoded at JPEG q$useQ to get under the target"
        }
        if (target != null) ok = ok && out.length() <= target
        if (target == null && out.length() >= src.length()) { src.copyTo(out, overwrite = true); notes += "the original was already smaller - kept the original" }
        if (!ok && !strict) notes += "smallest readable size is ${out.length() / 1024} KB (images at ${dpis.last()} DPI / JPEG q$minQuality)"
        notes += "fonts are not re-subset on Android (the Windows app does that too)"
        progress?.invoke(1.0, "Done")
        return CompressResult(ok, out, src.length(), target, useDpi, useQ, imagesTotal, replaced, notes)
    }

    private data class Quad(val orig: List<Long>, val fixed: Long, val pixels: List<Map<Int, Double>>, val sampleSizes: Map<Int, Map<Pair<Int, Int>, Int>>)

    private fun rawBytes(s: COSStream): ByteArray = runCatching { s.createRawInputStream().use { it.readBytes() } }.getOrDefault(ByteArray(0))

    private fun decode(img: PDImageXObject): Mat? = runCatching {
        val bmp = img.image ?: return null
        val gray = img.colorSpace?.numberOfComponents == 1
        val rgb = Inputs.bitmapToRgb(bmp.copy(Bitmap.Config.ARGB_8888, false))
        if (gray) Mat().also { Imgproc.cvtColor(rgb, it, Imgproc.COLOR_RGB2GRAY); rgb.release() } else rgb
    }.getOrNull()

    private fun strip(doc: PDDocument) {
        doc.documentInformation = PDDocumentInformation()
        doc.documentCatalog.metadata = null
    }

    /** Compress an existing PDF: only images are recompressed (same DPI /
     *  quality search, floor and "smallest readable size" rule as scanning). */
    fun compress(src: File, out: File, targetKb: Double?, dpi: Int?, quality: Int?, minDpi: Int = 150, minQuality: Int = 40,
                 progress: ((Double, String) -> Unit)? = null, cancel: (() -> Boolean)? = null, strict: Boolean = false): CompressResult {
        val sub: ((Double, String) -> Unit)? = if (!strict) progress else progress?.let { p -> { f, m -> p(0.6 * f, m) } }
        val r = compressImages(src, out, targetKb, dpi, quality, minDpi, minQuality, sub, cancel, strict)
        if (!strict || r.ok || targetKb == null) return r
        // strict size: even the smallest images leave the file too big (text, fonts, drawings):
        // turn every page into an image and squeeze until it fits
        val flat = flatten(src, File(out.parentFile, "flat_${out.name}"), targetKb, { f, m -> progress?.invoke(0.6 + 0.4 * f, m) }, cancel)
        if (flat.ok || flat.size < r.size) {
            flat.file.copyTo(out, overwrite = true); flat.file.delete()
            return CompressResult(flat.ok, out, src.length(), flat.targetBytes, flat.dpi, flat.quality, flat.imagesTotal, flat.imagesRecompressed, flat.notes)
        }
        flat.file.delete()
        return r
    }

    /** Every page rendered and re-encoded as one image (B&W for text pages, gray for
     *  photo pages), then the strict compressor finds the best quality under the target. */
    fun flatten(src: File, out: File, targetKb: Double, progress: ((Double, String) -> Unit)?, cancel: (() -> Boolean)?): CompressResult {
        val photo = photoPages(src)
        val spill = File(out.parentFile, "spill_${System.nanoTime()}").apply { mkdirs() }
        try {
            PdfBytesRenderer(src).use { r ->
                val pages = (0 until r.pageCount).map { i ->
                    val size = r.sizePt(i)
                    object : com.pdftreasury.core.CompressiblePage {
                        override val mode = if (photo.getOrElse(i) { false }) com.pdftreasury.core.ScanMode.GRAY else com.pdftreasury.core.ScanMode.BW
                        override val baseDpi = 150.0
                        override val pageSizePt = size
                        override fun pixels(dpi: Double): Mat {
                            val bmp = r.render(i, dpi)
                            val rgb = Inputs.bitmapToRgb(bmp); bmp.recycle()
                            val gray = Mat().also { Imgproc.cvtColor(rgb, it, Imgproc.COLOR_RGB2GRAY) }; rgb.release()
                            if (mode == com.pdftreasury.core.ScanMode.GRAY) return gray
                            return com.pdftreasury.core.Scanner.binarize(gray, dpi).also { if (it !== gray) gray.release() }
                        }
                    }
                }
                val settings = com.pdftreasury.core.CompressSettings(targetKb = targetKb, maxDpi = 150, minDpi = 150,
                    cachePixels = false, spillDir = spill, strict = true)
                val c = Compressor.compress(pages, settings, progress, cancel, out)
                val notes = mutableListOf("pages turned into images to reach the size (text is no longer selectable)")
                if (c.belowReadable) notes += "⚠ squeezed below readable quality to meet the size (${c.summary()}) - text may be hard to read"
                if (!c.ok) notes += "this is the smallest possible: ${out.length() / 1024} KB"
                return CompressResult(c.ok, out, src.length(), settings.targetBytes, c.lossyDpi ?: c.bwDpi, c.quality, pages.size, pages.size, notes)
            }
        } finally { spill.deleteRecursively() }
    }

    private fun compressImages(src: File, out: File, targetKb: Double?, dpi: Int?, quality: Int?, minDpi: Int, minQuality: Int,
                 progress: ((Double, String) -> Unit)?, cancel: (() -> Boolean)?, strict: Boolean): CompressResult {
        fun check() { if (cancel?.invoke() == true) throw CancelledException() }
        val notes = mutableListOf("text, vector graphics and fonts kept as they are")
        progress?.invoke(0.05, "Finding images")
        load(src).use { doc ->
            strip(doc)
            val found = LinkedHashMap<COSStream, ImageUse>()
            doc.pages.forEach { p -> check(); ImageFinder(p, found).processPage(p) }
            val candidates = found.values.filter { u ->
                !u.image.isStencil && u.image.bitsPerComponent > 1 && rawBytes(u.image.cosObject).size >= 4 * 1024
            }
            if (found.size - candidates.size > 0) notes += "${found.size - candidates.size} image(s) left as they are (1-bit or tiny)"
            // big PDFs (many images or many megapixels): estimate from a sample, then one streaming pass
            val megapixels = candidates.sumOf { it.image.width.toDouble() * it.image.height } / 1e6
            if (candidates.size > 24 || megapixels > 40) {
                notes += "large PDF: ${candidates.size} images, ${megapixels.toInt()} MP - processed one image at a time"
                return compressLarge(src, out, found.size, notes, targetKb, dpi, quality, minDpi, minQuality, progress, cancel, strict)
            }
            // remember each image exactly as it was, before anything changes
            data class Orig(val raw: ByteArray, val items: Map<COSName, com.tom_roush.pdfbox.cos.COSBase?>)
            val keys = listOf(COSName.FILTER, COSName.WIDTH, COSName.HEIGHT, COSName.BITS_PER_COMPONENT, COSName.COLORSPACE, COSName.DECODE_PARMS, COSName.DECODE)
            val orig = candidates.map { u -> Orig(rawBytes(u.image.cosObject), keys.associateWith { u.image.cosObject.getDictionaryObject(it) }) }
            val px = candidates.map { u -> check(); decode(u.image) }
            progress?.invoke(0.1, "Measuring text, fonts and structure")
            doc.save(out)
            val fixed = out.length() - orig.sumOf { it.raw.size.toLong() }

            val enc = HashMap<Triple<Int, Int, Int>, ByteArray?>()
            fun encode(i: Int, d: Int, q: Int): ByteArray? = enc.getOrPut(Triple(i, d, q)) {
                check()
                val m = px[i] ?: return@getOrPut null
                val s = min(1.0, d / max(candidates[i].effDpi, 1.0))             // never upscale
                val r = if (s < 1.0) Mat().also { Imgproc.resize(m, it, org.opencv.core.Size(max(1.0, m.cols() * s), max(1.0, m.rows() * s)), 0.0, 0.0, Imgproc.INTER_AREA) } else m
                val bytes = Encoders.jpeg(r, q)
                if (r !== m) r.release()
                bytes.takeIf { it.size < 0.9 * orig[i].raw.size }
            }
            fun bytesAt(d: Int, q: Int) = candidates.indices.sumOf { i -> (encode(i, d, q)?.size ?: orig[i].raw.size).toLong() }

            val floor = max(150, minDpi)
            val dpis = (300 downTo floor step 25).toMutableList().also { if (it.last() != floor) it += floor }
            var ok = true; var useDpi: Int? = null; var useQ: Int? = null
            val target = targetKb?.let { (it * 1024).toInt() }
            if (candidates.isEmpty()) notes += "no recompressible images - only metadata was removed"
            else if (target == null) { useDpi = dpi ?: 150; useQ = quality ?: 65 }
            else {
                var evals = 0
                val best = Compressor.searchDpiQuality(dpis, minQuality, 95) { d, q ->
                    evals++; progress?.invoke(0.1 + min(0.7, evals * 0.05), "Trying images $d DPI q$q")
                    fixed + bytesAt(d, q) <= target * 0.98
                }
                if (best == null) { ok = false; useDpi = dpis.last(); useQ = minQuality } else { useDpi = best.first; useQ = best.second }
                if (best == null && strict) {
                    // below the readable floor, images only (text stays selectable)
                    val steps = com.pdftreasury.core.CompressSettings(minDpi = floor, minQuality = minQuality).strictSteps()
                    val k = Compressor.firstTrue(steps.size) { fixed + bytesAt(steps[it].first, steps[it].second) <= target * 0.98 }
                    if (k != null) {
                        ok = true; useDpi = steps[k].first; useQ = steps[k].second
                        notes += "⚠ images squeezed below readable quality ($useDpi DPI, JPEG q$useQ) to meet the size"
                    }
                }
            }
            var replaced = 0
            fun write(d: Int?, q: Int?) {
                replaced = 0
                candidates.forEachIndexed { i, u ->
                    val s = u.image.cosObject
                    val jpg = if (d != null && q != null) encode(i, d, q) else null
                    if (jpg == null) {                                  // restore the original
                        s.createRawOutputStream().use { it.write(orig[i].raw) }
                        orig[i].items.forEach { (k, v) -> if (v == null) s.removeItem(k) else s.setItem(k, v) }
                        return@forEachIndexed
                    }
                    val dims = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeByteArray(jpg, 0, jpg.size, it) }
                    s.createRawOutputStream().use { it.write(jpg) }
                    s.setItem(COSName.FILTER, COSName.DCT_DECODE)
                    s.setInt(COSName.WIDTH, dims.outWidth); s.setInt(COSName.HEIGHT, dims.outHeight)
                    s.setInt(COSName.BITS_PER_COMPONENT, 8)
                    s.setItem(COSName.COLORSPACE, if (px[i]?.channels() == 1) COSName.DEVICEGRAY else COSName.DEVICERGB)
                    s.removeItem(COSName.DECODE_PARMS); s.removeItem(COSName.DECODE)
                    replaced++
                }
                doc.save(out)
            }
            progress?.invoke(0.9, "Writing the PDF")
            write(useDpi, useQ)
            if (ok && target != null) {
                val qFloor = if (useQ != null && useQ < minQuality) 5 else minQuality
                while (out.length() > target && useQ != null && useQ > qFloor) { useQ = max(qFloor, useQ - 5); write(useDpi, useQ) }
                ok = out.length() <= target
            }
            px.forEach { it?.release() }
            if (target == null && out.length() >= src.length()) { src.copyTo(out, overwrite = true); notes += "the original was already smaller - kept the original" }
            if (!ok && !strict) notes += "smallest readable size is ${out.length() / 1024} KB (images at ${dpis.last()} DPI / JPEG q$minQuality)"
            notes += "fonts are not re-subset on Android (the Windows app does that too)"
            progress?.invoke(1.0, "Done")
            return CompressResult(ok, out, src.length(), target, useDpi, useQ, found.size, replaced, notes)
        }
    }
}
