package com.pdftreasury.scanpress

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.materialswitch.MaterialSwitch
import com.pdftreasury.core.ScanMode
import com.pdftreasury.core.Scanner
import com.pdftreasury.scanpress.databinding.ActivityCornersBinding
import com.pdftreasury.scanpress.databinding.ActivityFinalBinding
import com.pdftreasury.scanpress.databinding.ActivityPreviewBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencv.core.Point
import java.io.File
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

// ------------------------------------------------------------------------------
/** Before / after view of one book page, with its per-page scan mode. */
class PagePreviewActivity : AppCompatActivity() {
    companion object { const val EXTRA_BOOK = "book"; const val EXTRA_PAGE = "page" }

    private lateinit var b: ActivityPreviewBinding
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityPreviewBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        b.toolbar.setNavigationOnClickListener { finish() }
        val book = runCatching { Book.open(this, intent.getStringExtra(EXTRA_BOOK)!!) }.getOrNull() ?: return finish()
        val page = book.pages.firstOrNull { it.id == intent.getStringExtra(EXTRA_PAGE) } ?: return finish()
        if (resources.configuration.screenWidthDp < 500) b.pair.orientation = android.widget.LinearLayout.VERTICAL
        ScanMode.entries.forEach { m ->
            b.modes.addView(Chip(this).apply {
                text = m.label; isCheckable = true; isChecked = page.mode == m.name
                setOnClickListener { if (page.mode != m.name) { book.setMode(setOf(page.id), m.name); load(book, page) } }
            })
        }
        load(book, page)
    }

    private fun load(book: Book, page: BookPage) {
        job?.cancel()
        b.info.text = "Scanning…"
        b.after.setImageBitmap(null)
        val ctx = applicationContext
        job = lifecycleScope.launch {
            val res = withContext(Dispatchers.Default) {
                runCatching {
                    val (raw, _, _) = book.raw(ctx, page)
                    val before = Inputs.scaled(Inputs.matToBitmap(Scanner.rotate90(raw, page.rotation)), 1600)
                    raw.release()
                    if (page.stale) { book.scanOne(ctx, page); book.save() }
                    val s = book.loadScan(page)
                    val after = Inputs.scaled(Inputs.matToBitmap(Scanner.rotate90(s.render(), page.rotation)), 2400)
                    s.base.release()
                    Triple(before, after, "${ScanMode.fromName(page.mode).label} · ${page.dpi.toInt()} DPI")
                }
            }
            res.onSuccess { (before, after, info) ->
                b.before.setImageBitmap(before); b.after.setImageBitmap(after); b.info.text = info
            }.onFailure { b.info.text = "Error: ${it.message}" }
        }
    }
}

// ------------------------------------------------------------------------------
/** Drag the 4 document corners on a photo. */
class CornerView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var bitmap: Bitmap? = null
        set(v) { field = v; requestLayout(); invalidate() }
    /** Corners in bitmap pixel coordinates (TL, TR, BR, BL). */
    val corners = MutableList(4) { Point() }
    private val draw = RectF()
    private var scale = 1f
    private var active = -1
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0, 150, 255); strokeWidth = 5f; style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(45, 0, 150, 255) }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 0, 150, 255) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeWidth = 4f; style = Paint.Style.STROKE }
    private val radius get() = 18f * resources.displayMetrics.density
    private val path = Path()

    private fun layoutImage() {
        val bmp = bitmap ?: return
        val pad = radius
        scale = min((width - 2 * pad) / bmp.width, (height - 2 * pad) / bmp.height)
        val w = bmp.width * scale; val h = bmp.height * scale
        draw.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    private fun toScreen(p: Point) = Pair(draw.left + p.x.toFloat() * scale, draw.top + p.y.toFloat() * scale)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap ?: return
        layoutImage()
        canvas.drawBitmap(bmp, null, draw, null)
        path.reset()
        corners.forEachIndexed { i, p ->
            val (x, y) = toScreen(p)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        canvas.drawPath(path, fill)
        canvas.drawPath(path, line)
        corners.forEach { p ->
            val (x, y) = toScreen(p)
            canvas.drawCircle(x, y, radius, handle)
            canvas.drawCircle(x, y, radius, ring)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val bmp = bitmap ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                active = corners.indices.minByOrNull { i ->
                    val (x, y) = toScreen(corners[i]); hypot((x - e.x).toDouble(), (y - e.y).toDouble())
                } ?: -1
                if (active >= 0) {
                    val (x, y) = toScreen(corners[active])
                    if (hypot((x - e.x).toDouble(), (y - e.y).toDouble()) > radius * 3) active = -1
                }
                if (active >= 0) parent.requestDisallowInterceptTouchEvent(true)
                return active >= 0
            }
            MotionEvent.ACTION_MOVE -> if (active >= 0) {
                corners[active] = Point(((e.x - draw.left) / scale).toDouble().coerceIn(0.0, bmp.width - 1.0),
                    ((e.y - draw.top) / scale).toDouble().coerceIn(0.0, bmp.height - 1.0))
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { active = -1; performClick(); return true }
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean = super.performClick()
}

class CornerActivity : AppCompatActivity() {
    companion object { const val EXTRA_BOOK = "book"; const val EXTRA_PAGE = "page" }

    private lateinit var b: ActivityCornersBinding
    private var scaleToFull = 1.0   // shown bitmap px -> decoded photo px

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityCornersBinding.inflate(layoutInflater)
        setContentView(b.root)
        val book = runCatching { Book.open(this, intent.getStringExtra(EXTRA_BOOK)!!) }.getOrNull() ?: return finish()
        val page = book.pages.firstOrNull { it.id == intent.getStringExtra(EXTRA_PAGE) } ?: return finish()
        b.msg.text = "Drag the blue corners onto the document's corners."
        val ctx = applicationContext
        lifecycleScope.launch {
            val (bmp, full, auto) = withContext(Dispatchers.Default) {
                val img = book.sourceImage(ctx, page)                     // the exact picture the scanner crops
                val auto = page.corners ?: com.pdftreasury.core.DocDetect.detect(img).corners
                val fullW = img.cols()
                val shown = Inputs.scaled(Inputs.matToBitmap(img), 1600)
                img.release()
                Triple(shown, fullW, auto)
            }
            scaleToFull = full.toDouble() / bmp.width
            b.cornerView.bitmap = bmp
            setCorners(auto.map { Point(it.x / scaleToFull, it.y / scaleToFull) })
            fun chip(t: String, f: () -> Unit) = b.buttons.addView(Chip(this@CornerActivity).apply { text = t; setOnClickListener { f() } })
            chip("Auto-detect") {
                val (c, ok) = Scanner.detectDocumentCorners(Inputs.bitmapToRgb(bmp))
                setCorners(c)
                if (!ok) b.msg.text = "No clear document edges found - adjust by hand."
            }
            chip("Whole image") { setCorners(Scanner.fullImageCorners(bmp.width, bmp.height)) }
            chip("Automatic (reset)") { book.setCorners(page, null); setResult(RESULT_OK); finish() }
        }
        b.done.setOnClickListener {
            if (b.cornerView.bitmap != null) {
                book.setCorners(page, Scanner.orderCorners(b.cornerView.corners.map { Point(it.x * scaleToFull, it.y * scaleToFull) }))
            }
            setResult(RESULT_OK); finish()
        }
    }

    private fun setCorners(c: List<Point>) {
        c.forEachIndexed { i, p -> b.cornerView.corners[i] = Point(p.x, p.y) }
        b.cornerView.invalidate()
    }
}

// ------------------------------------------------------------------------------
/** Page-by-page view of any PDF (fit width, or real size). */
class FinalPreviewActivity : AppCompatActivity() {
    companion object { const val EXTRA_FILE = "file" }

    private lateinit var b: ActivityFinalBinding
    private var renderer: PdfBytesRenderer? = null
    private var index = 0
    private var zoom = 0.0          // 0 = fit width, else multiple of real size

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityFinalBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        b.toolbar.setNavigationOnClickListener { finish() }
        val file = File(intent.getStringExtra(EXTRA_FILE) ?: return finish())
        if (!file.exists()) return finish()
        b.toolbar.title = file.name
        b.toolbar.subtitle = humanSize(file.length())
        renderer = runCatching { PdfBytesRenderer(file) }.getOrElse { Ui.toast(this, "Can't open this PDF"); return finish() }
        listOf("Fit width" to 0.0, "100%" to 1.0, "200%" to 2.0).forEach { (t, z) ->
            b.zoom.addView(Chip(this).apply {
                text = t; isCheckable = true; isChecked = z == zoom
                setOnClickListener { zoom = z; render() }
            })
        }
        b.prev.setOnClickListener { index = max(0, index - 1); render() }
        b.next.setOnClickListener { index = min(renderer!!.pageCount - 1, index + 1); render() }
        b.page.post { render() }
    }

    private fun render() {
        val r = renderer ?: return
        b.pageLabel.text = "Page ${index + 1} / ${r.pageCount}"
        b.prev.isEnabled = index > 0
        b.next.isEnabled = index < r.pageCount - 1
        val width = (b.root.width - 8).coerceAtLeast(200)
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) {
                if (zoom == 0.0) r.render(index, widthPx = width)
                else r.render(index, dpi = resources.displayMetrics.xdpi.toDouble() * zoom)
            }
            b.page.setImageBitmap(bmp)
        }
    }

    override fun onDestroy() {
        renderer?.close()
        super.onDestroy()
    }
}

// ------------------------------------------------------------------------------
/** One Settings screen for every tool. */
class SettingsActivity : AppCompatActivity() {
    private val dpis = listOf(150, 175, 200, 225, 250, 275, 300)
    private lateinit var target: EditText
    private lateinit var mode: RadioGroup
    private lateinit var minDpi: Spinner
    private lateinit var strict: MaterialSwitch
    private lateinit var ocr: MaterialSwitch
    private lateinit var jbig2: MaterialSwitch
    private lateinit var engine: RadioGroup
    private lateinit var googleKey: EditText
    private lateinit var deeplKey: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val s = Session.settings
        val root = Ui.column(this, 16).apply { fitsSystemWindows = true }
        root.addView(Ui.text(this, "Settings", 22f, bold = true))
        root.addView(Ui.text(this, "Default target size (KB)", bold = true))
        target = Ui.number(this, s.targetKb, "KB"); root.addView(target)
        root.addView(Ui.text(this, "Default scan mode", bold = true))
        mode = RadioGroup(this)
        ScanMode.entries.forEachIndexed { i, m -> mode.addView(RadioButton(this).apply { id = 1000 + i; text = m.label; isChecked = s.defaultMode == m }) }
        root.addView(mode)
        root.addView(Ui.text(this, "Minimum DPI (never below 150)", bold = true))
        minDpi = Spinner(this).apply {
            adapter = ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_dropdown_item, dpis.map { "$it DPI" })
            setSelection(dpis.indexOf(s.minDpi).coerceAtLeast(0))
        }
        root.addView(minDpi)
        ocr = MaterialSwitch(this).apply { text = "Check readability with on-device OCR"; isChecked = s.ocrCheck }
        jbig2 = MaterialSwitch(this).apply { text = "Use JBIG2 for B&W pages (lossless, smallest)"; isChecked = s.useJbig2 }
        strict = MaterialSwitch(this).apply { text = "Strict size: always reach the target KB, even if the text becomes hard to read"; isChecked = s.strictSize }
        root.addView(strict); root.addView(ocr); root.addView(jbig2)
        root.addView(Ui.text(this, "Translation engine", bold = true))
        engine = RadioGroup(this)
        listOf("mlkit" to "On-device (Google ML Kit, free, offline after a one-time download)",
               "google" to "Online - Google Cloud Translation (API key)", "deepl" to "Online - DeepL (API key)")
            .forEachIndexed { i, (k, t) -> engine.addView(RadioButton(this).apply { id = 2000 + i; text = t; tag = k; isChecked = s.translateEngine == k }) }
        root.addView(engine)
        googleKey = EditText(this).apply { hint = if (Keys.get(this@SettingsActivity, "google").isNotEmpty()) "Google key saved (encrypted)" else "Google API key"; inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
        deeplKey = EditText(this).apply { hint = if (Keys.get(this@SettingsActivity, "deepl").isNotEmpty()) "DeepL key saved (encrypted)" else "DeepL API key"; inputType = googleKey.inputType }
        root.addView(googleKey); root.addView(deeplKey)
        root.addView(Ui.text(this, "API keys are encrypted with the Android Keystore, never stored as plain text.", 12f, muted = true))
        root.addView(Ui.text(this, "Files are saved to Downloads/ScanPress.", 12f, muted = true))
        setContentView(android.widget.ScrollView(this).apply { addView(root) })
    }

    override fun onPause() {
        super.onPause()
        val s = Session.settings
        target.text?.toString()?.toIntOrNull()?.let { s.targetKb = it }
        val checked = mode.checkedRadioButtonId - 1000
        if (checked in ScanMode.entries.indices) s.defaultMode = ScanMode.entries[checked]
        s.minDpi = dpis[minDpi.selectedItemPosition.coerceAtLeast(0)]
        s.ocrCheck = ocr.isChecked
        s.strictSize = strict.isChecked
        s.useJbig2 = jbig2.isChecked
        engine.findViewById<RadioButton>(engine.checkedRadioButtonId)?.let { s.translateEngine = it.tag as String }
        googleKey.text.toString().trim().takeIf { it.isNotEmpty() }?.let { Keys.put(this, "google", it) }
        deeplKey.text.toString().trim().takeIf { it.isNotEmpty() }?.let { Keys.put(this, "deepl", it) }
    }
}
