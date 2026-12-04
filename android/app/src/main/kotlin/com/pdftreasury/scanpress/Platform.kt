package com.pdftreasury.scanpress

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.pdftreasury.core.CompressSettings
import com.pdftreasury.core.ScanMode
import kotlinx.coroutines.tasks.await
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** User settings (SharedPreferences). */
class AppSettings(ctx: Context) {
    private val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var targetKb: Int
        get() = p.getInt("target_kb", 100)
        set(v) = p.edit().putInt("target_kb", v.coerceIn(10, 100_000)).apply()
    var defaultMode: ScanMode
        get() = ScanMode.fromName(p.getString("mode", ScanMode.BW.name))
        set(v) = p.edit().putString("mode", v.name).apply()
    var minDpi: Int
        get() = p.getInt("min_dpi", 150)
        set(v) = p.edit().putInt("min_dpi", v.coerceIn(150, 300)).apply()
    var ocrCheck: Boolean
        get() = p.getBoolean("ocr", true)
        set(v) = p.edit().putBoolean("ocr", v).apply()
    var confirmCorners: Boolean
        get() = p.getBoolean("corners", true)
        set(v) = p.edit().putBoolean("corners", v).apply()
    /** strict size: always meet the target, going below readable quality if needed */
    var strictSize: Boolean
        get() = p.getBoolean("strict_size", true)
        set(v) = p.edit().putBoolean("strict_size", v).apply()
    var useJbig2: Boolean
        get() = p.getBoolean("jbig2", true)
        set(v) = p.edit().putBoolean("jbig2", v).apply()

    var budgetPerPage: Boolean
        get() = p.getBoolean("per_page", false)
        set(v) = p.edit().putBoolean("per_page", v).apply()
    var translateEngine: String
        get() = p.getString("engine", "mlkit") ?: "mlkit"
        set(v) = p.edit().putString("engine", v).apply()
    var lastBook: String?
        get() = p.getString("last_book", null)
        set(v) = p.edit().putString("last_book", v).apply()

    /** Recent output files: (display name, uri, tool, time). */
    data class Recent(val name: String, val uri: String, val tool: String, val time: Long)

    var recent: List<Recent>
        get() = runCatching {
            val a = org.json.JSONArray(p.getString("recent", "[]"))
            (0 until a.length()).map { a.getJSONObject(it).let { o -> Recent(o.getString("name"), o.getString("uri"), o.getString("tool"), o.getLong("time")) } }
        }.getOrDefault(emptyList())
        set(v) {
            val a = org.json.JSONArray()
            v.take(15).forEach { r -> a.put(org.json.JSONObject().put("name", r.name).put("uri", r.uri).put("tool", r.tool).put("time", r.time)) }
            p.edit().putString("recent", a.toString()).apply()
        }

    fun addRecent(name: String, uri: Uri, tool: String) {
        recent = listOf(Recent(name, uri.toString(), tool, System.currentTimeMillis())) + recent.filter { it.uri != uri.toString() }
    }

    fun compressSettings() = CompressSettings(targetKb = targetKb.toDouble(), minDpi = minDpi, useJbig2 = useJbig2, strict = strictSize)
}

/** Local copies of picked/shared files (grants can expire; libraries want files). */
object Files {
    fun copyToCache(ctx: Context, uri: Uri, sub: String = "inbox"): File {
        if (uri.scheme == "file") return File(uri.path!!)
        val name = Inputs.displayName(ctx, uri).replace('/', '_').ifBlank { "file" }
        val dir = File(ctx.cacheDir, "$sub/${System.nanoTime()}").apply { mkdirs() }
        val f = File(dir, name)
        ctx.contentResolver.openInputStream(uri)!!.use { inp -> f.outputStream().use { inp.copyTo(it) } }
        return f
    }

    fun work(ctx: Context, name: String): File = File(ctx.cacheDir, "work/${System.nanoTime()}").apply { mkdirs() }.let { File(it, name) }

    fun mime(name: String): String = when (name.substringAfterLast('.').lowercase()) {
        "pdf" -> "application/pdf"; "zip" -> "application/zip"; "txt" -> "text/plain"; "md" -> "text/markdown"
        "html", "htm" -> "text/html"; "csv" -> "text/csv"; "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "webp" -> "image/webp"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        else -> "application/octet-stream"
    }
}

object Inputs {
    const val MAX_RENDER_PIXELS = 30_000_000.0
    private const val MAX_PHOTO_SIDE = 4096

    fun displayName(ctx: Context, uri: Uri): String {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getString(0)
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "document"
    }

    fun size(ctx: Context, uri: Uri): Long {
        if (uri.scheme == "file") return File(uri.path!!).length()
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
        }
        return 0
    }

    fun isPdf(ctx: Context, uri: Uri): Boolean {
        val type = ctx.contentResolver.getType(uri)
        if (type != null) return type == "application/pdf"
        return displayName(ctx, uri).lowercase().endsWith(".pdf")
    }

    private inline fun <T> withRenderer(ctx: Context, uri: Uri, block: (PdfRenderer) -> T): T {
        val fd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: error("Cannot open file")
        return fd.use { PdfRenderer(it).use(block) }
    }

    fun pdfPageCount(ctx: Context, uri: Uri): Int = withRenderer(ctx, uri) { it.pageCount }

    /** Render a PDF page at up to [dpi]: (RGB Mat, dpi used, page size pt). */
    fun renderPdfPage(ctx: Context, uri: Uri, index: Int, dpi: Double): Triple<Mat, Double, Pair<Double, Double>> =
        withRenderer(ctx, uri) { r ->
            r.openPage(index).use { page ->
                val wPt = page.width.toDouble(); val hPt = page.height.toDouble()
                var d = dpi
                val px = (wPt / 72 * d) * (hPt / 72 * d)
                if (px > MAX_RENDER_PIXELS) d *= sqrt(MAX_RENDER_PIXELS / px)
                val bmp = Bitmap.createBitmap((wPt / 72 * d).toInt().coerceAtLeast(1),
                    (hPt / 72 * d).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                Triple(bitmapToRgb(bmp).also { bmp.recycle() }, d, wPt to hPt)
            }
        }

    fun pdfThumbnail(ctx: Context, uri: Uri, index: Int, maxSide: Int = 360): Bitmap =
        withRenderer(ctx, uri) { r ->
            r.openPage(index).use { page ->
                val s = maxSide.toDouble() / max(page.width, page.height)
                val bmp = Bitmap.createBitmap((page.width * s).toInt().coerceAtLeast(1),
                    (page.height * s).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bmp
            }
        }

    /** Decode a photo (JPEG/PNG/HEIC/WebP) upright, long side <= maxSide. */
    fun loadBitmap(ctx: Context, uri: Uri, maxSide: Int = MAX_PHOTO_SIDE): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0) { "Not a supported image" }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = ctx.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: error("Could not decode image")
        val orientation = runCatching {
            ctx.contentResolver.openInputStream(uri)!!.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return bmp
        }
        val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (out !== bmp) bmp.recycle()
        return out
    }

    fun bitmapToRgb(bmp: Bitmap): Mat {
        val src = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
        val rgba = Mat()
        Utils.bitmapToMat(src, rgba)
        val rgb = Mat()
        Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
        rgba.release()
        return rgb
    }

    /** Any gray / RGB Mat -> Bitmap (for display / OCR). */
    fun matToBitmap(m: Mat): Bitmap {
        val rgba = Mat()
        when (m.channels()) {
            1 -> Imgproc.cvtColor(m, rgba, Imgproc.COLOR_GRAY2RGBA)
            3 -> Imgproc.cvtColor(m, rgba, Imgproc.COLOR_RGB2RGBA)
            else -> m.copyTo(rgba)
        }
        val bmp = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, bmp)
        rgba.release()
        return bmp
    }

    fun scaled(bmp: Bitmap, maxSide: Int): Bitmap {
        val s = min(1.0, maxSide.toDouble() / max(bmp.width, bmp.height))
        if (s >= 1.0) return bmp
        return Bitmap.createScaledBitmap(bmp, (bmp.width * s).toInt().coerceAtLeast(1), (bmp.height * s).toInt().coerceAtLeast(1), true)
    }
}

/** Render pages of an in-memory PDF (written to a cache file for PdfRenderer). */
class PdfBytesRenderer(private val file: File, private val owned: Boolean = false) : AutoCloseable {
    constructor(ctx: Context, data: ByteArray) : this(File.createTempFile("render", ".pdf", ctx.cacheDir).apply { writeBytes(data) }, true)

    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = PdfRenderer(fd)
    val pageCount: Int get() = renderer.pageCount

    @Synchronized
    fun sizePt(index: Int): Pair<Double, Double> = renderer.openPage(index).use { it.width.toDouble() to it.height.toDouble() }

    /** Page as a bitmap, [widthPx] wide (or at [dpi] when widthPx == null). */
    @Synchronized
    fun render(index: Int, dpi: Double? = null, widthPx: Int? = null): Bitmap {
        renderer.openPage(index).use { page ->
            val s = widthPx?.let { it.toDouble() / page.width } ?: (dpi!! / 72.0)
            val bmp = Bitmap.createBitmap((page.width * s).toInt().coerceAtLeast(1), (page.height * s).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
            return bmp
        }
    }

    override fun close() {
        runCatching { renderer.close() }
        runCatching { fd.close() }
        if (owned) file.delete()
    }
}

object Ocr {
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    suspend fun read(bmp: Bitmap): String = recognizer.process(InputImage.fromBitmap(bmp, 0)).await().text
}

object Output {
    /** Save into Downloads/ScanPress (Android 10+) or the app's documents folder.
     *  Returns (content uri to open/share, human readable location). */
    fun save(ctx: Context, name: String, data: ByteArray, mime: String = "application/pdf"): Pair<Uri, String> =
        write(ctx, name, mime) { it.write(data) }

    /** Streams the file (any size) into Downloads/ScanPress. */
    fun saveFile(ctx: Context, file: File, name: String = file.name): Pair<Uri, String> =
        write(ctx, name, Files.mime(name)) { out -> file.inputStream().use { it.copyTo(out, 256 * 1024) } }

    private fun write(ctx: Context, name: String, mime: String, body: (java.io.OutputStream) -> Unit): Pair<Uri, String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ScanPress")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create the output file")
            resolver.openOutputStream(uri)!!.use(body)
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri to "Downloads/ScanPress/$name"
        }
        val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "ScanPress").apply { mkdirs() }
        val f = File(dir, name)
        f.outputStream().use(body)
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        return uri to f.absolutePath
    }

    /** A shareable copy in the cache (for Share / Open with). */
    fun shareUri(ctx: Context, name: String, data: ByteArray): Uri {
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        val f = File(dir, name).apply { writeBytes(data) }
        return androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    }
}
