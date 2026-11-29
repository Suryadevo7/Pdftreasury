package com.pdftreasury.scanpress

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.RadioButton
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.pdftreasury.core.ScanMode
import com.pdftreasury.core.Scanner
import com.pdftreasury.scanpress.databinding.ActivityCornersBinding
import com.pdftreasury.scanpress.databinding.ActivityFinalBinding
import com.pdftreasury.scanpress.databinding.ActivityPreviewBinding
import com.pdftreasury.scanpress.databinding.ActivitySettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencv.core.Point
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

// ------------------------------------------------------------------------------
/** Before / after view of one page with its per-page scan mode. */
class PagePreviewActivity : AppCompatActivity() {
    companion object { const val EXTRA_PAGE = "page" }

    private lateinit var b: ActivityPreviewBinding
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityPreviewBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        b.toolbar.setNavigationOnClickListener { finish() }
        val page = Session.page(intent.getIntExtra(EXTRA_PAGE, -1)) ?: return finish()
        if (resources.configuration.screenWidthDp < 500) b.pair.orientation = android.widget.LinearLayout.VERTICAL
        ScanMode.entries.forEach { m ->
            b.modes.addView(Chip(this).apply {
                text = m.label; isCheckable = true; isChecked = page.mode == m
                setOnClickListener { if (page.mode != m) { page.mode = m; Session.changed(); load(page) } }
            })
        }
        load(page)
    }

    private fun load(page: PageItem) {
        job?.cancel()
        b.info.text = "Scanning…"
        b.after.setImageBitmap(null)
        val ctx = applicationContext
        job = lifecycleScope.launch {
            val res = withContext(Dispatchers.Default) {
                runCatching {
                    val (raw, _, _) = page.raw(ctx)
                    val before = Inputs.scaled(Inputs.matToBitmap(Scanner.rotate90(raw, page.rotation)), 1600)
                    raw.release()
                    val s = page.scan(ctx)
                    val after = Inputs.scaled(Inputs.matToBitmap(Scanner.rotate90(s.render(), page.rotation)), 2400)
                    Triple(before, after, "${page.mode.label} · ${s.dpi.toInt()} DPI · deskew %+.1f°".format(s.skewAngle))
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
    companion object {
        const val EXTRA_PAGE = "page"
        const val EXTRA_MORE = "more"
        const val RESULT_SKIP_REST = Activity.RESULT_FIRST_USER + 1
    }

    private lateinit var b: ActivityCornersBinding
    private var scaleToFull = 1.0   // bitmap px -> photoSize px

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityCornersBinding.inflate(layoutInflater)
        setContentView(b.root)
        val page = Session.page(intent.getIntExtra(EXTRA_PAGE, -1)) ?: return finish()
        b.msg.text = if (page.cornersFound) "Edges detected automatically - drag the blue corners to adjust."
        else "Couldn't find the page edges - drag the corners onto the document (or use the whole image)."
        val ctx = applicationContext
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.Default) { Inputs.loadBitmap(ctx, page.docUri, 1600) }
            scaleToFull = (page.photoSize?.first ?: bmp.width).toDouble() / bmp.width
            b.cornerView.bitmap = bmp
            setCorners(page.corners?.map { Point(it.x / scaleToFull, it.y / scaleToFull) }
                ?: Scanner.fullImageCorners(bmp.width, bmp.height))
            fun chip(t: String, f: () -> Unit) = b.buttons.addView(Chip(this@CornerActivity).apply { text = t; setOnClickListener { f() } })
            chip("Auto-detect") {
                val (c, ok) = Scanner.detectDocumentCorners(Inputs.bitmapToRgb(bmp))
                setCorners(c)
                if (!ok) b.msg.text = "No clear document edges found - adjust by hand."
            }
            chip("Whole image") { setCorners(Scanner.fullImageCorners(bmp.width, bmp.height)) }
            if (intent.getBooleanExtra(EXTRA_MORE, false)) chip("Accept auto for the rest") { accept(page, RESULT_SKIP_REST) }
        }
        b.done.setOnClickListener { accept(page, RESULT_OK) }
    }

    private fun setCorners(c: List<Point>) {
        c.forEachIndexed { i, p -> b.cornerView.corners[i] = Point(p.x, p.y) }
        b.cornerView.invalidate()
    }

    private fun accept(page: PageItem, result: Int) {
        if (b.cornerView.bitmap != null) {
            page.corners = Scanner.orderCorners(b.cornerView.corners.map { Point(it.x * scaleToFull, it.y * scaleToFull) })
            page.cornersFound = true
            if (page.photoSize == null) page.photoSize = b.cornerView.bitmap!!.width to b.cornerView.bitmap!!.height
            page.releaseScan()
            Session.refreshThumb(page)
        }
        setResult(result)
        finish()
    }
}

// ------------------------------------------------------------------------------
/** Page-by-page view of the final PDF (fit width, or real size). */
class FinalPreviewActivity : AppCompatActivity() {
    companion object { const val EXTRA_DOC = "doc" }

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
        val job = Session.jobs[intent.getIntExtra(EXTRA_DOC, -1)] ?: return finish()
        b.toolbar.title = job.outputName
        b.toolbar.subtitle = "${humanSize(job.result.size.toLong())} · ${job.result.summary()}"
        renderer = PdfBytesRenderer(this, job.result.data)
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
                // 100% = the page's physical size on this screen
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
class SettingsActivity : AppCompatActivity() {
    private lateinit var b: ActivitySettingsBinding
    private val dpis = listOf(150, 175, 200, 225, 250, 275, 300)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
        b.toolbar.setNavigationOnClickListener { finish() }
        val s = Session.settings
        b.target.setText(s.targetKb.toString())
        ScanMode.entries.forEachIndexed { i, m ->
            b.mode.addView(RadioButton(this).apply { id = 1000 + i; text = m.label; isChecked = s.defaultMode == m })
        }
        b.minDpi.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, dpis.map { "$it DPI" })
        b.minDpi.setSelection(dpis.indexOf(s.minDpi).coerceAtLeast(0))
        b.ocr.isChecked = s.ocrCheck
        b.corners.isChecked = s.confirmCorners
        b.jbig2.isChecked = s.useJbig2
    }

    override fun onPause() {
        super.onPause()
        val s = Session.settings
        b.target.text?.toString()?.toIntOrNull()?.let { s.targetKb = it }
        val checked = b.mode.checkedRadioButtonId - 1000
        if (checked in ScanMode.entries.indices) s.defaultMode = ScanMode.entries[checked]
        s.minDpi = dpis[b.minDpi.selectedItemPosition.coerceAtLeast(0)]
        s.ocrCheck = b.ocr.isChecked
        s.confirmCorners = b.corners.isChecked
        s.useJbig2 = b.jbig2.isChecked
        Session.changed()
    }
}

