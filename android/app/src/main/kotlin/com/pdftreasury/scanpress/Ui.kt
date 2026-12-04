package com.pdftreasury.scanpress

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.pdftreasury.core.CancelledException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Tiny view builders so every screen shares one look. */
object Ui {
    fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    fun column(ctx: Context, pad: Int = 0) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val p = dp(ctx, pad); setPadding(p, p, p, p)
    }

    fun row(ctx: Context) = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    fun text(ctx: Context, s: CharSequence = "", size: Float = 14f, bold: Boolean = false, muted: Boolean = false) = TextView(ctx).apply {
        text = s; textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
        if (muted) setTextColor(0xFF6B7385.toInt())
        setPadding(0, dp(ctx, 4), 0, dp(ctx, 4))
    }

    fun button(ctx: Context, s: String, primary: Boolean = false, onClick: () -> Unit) =
        MaterialButton(ctx, null, if (primary) com.google.android.material.R.attr.materialButtonStyle
            else com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = s; setOnClickListener { onClick() }
            if (primary) minimumHeight = dp(ctx, 52)
        }

    fun number(ctx: Context, value: Int, hint: String) = EditText(ctx).apply {
        inputType = InputType.TYPE_CLASS_NUMBER; setText(value.toString()); this.hint = hint; minEms = 4
    }

    fun card(ctx: Context, content: View) = MaterialCardView(ctx).apply {
        radius = dp(ctx, 12).toFloat(); cardElevation = 0f; strokeWidth = dp(ctx, 1); strokeColor = 0xFFE1E6EF.toInt()
        useCompatPadding = true
        addView(content)
    }

    fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f) =
        LinearLayout.LayoutParams(w, h, weight)

    fun error(ctx: Context, msg: String) {
        MaterialAlertDialogBuilder(ctx).setTitle("ScanPress").setMessage(msg).setPositiveButton("OK", null).show()
    }

    fun toast(ctx: Context, msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()

    fun open(ctx: Context, uri: Uri, mime: String) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { ctx.startActivity(i) }.onFailure { toast(ctx, "No app installed that opens this file - use Share") }
    }

    fun share(ctx: Context, file: File, name: String = file.name) {
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        val f = File(dir, name).also { file.copyTo(it, overwrite = true) }
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(Files.mime(name))
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share"))
    }

    fun human(n: Long): String = humanSize(n)
}

/**
 * Base for the five tool screens: "← Home" top bar, scrolling body, and a
 * progress bar + status + Cancel shared by every background job.
 */
abstract class ToolActivity : AppCompatActivity() {
    abstract val toolTitle: String
    abstract val toolSubtitle: String
    abstract val toolKey: String

    lateinit var body: LinearLayout
    lateinit var bottom: LinearLayout
    lateinit var progress: LinearProgressIndicator
    lateinit var status: TextView
    lateinit var cancelBtn: MaterialButton
    private var job: Job? = null
    private val cancelled = AtomicBoolean(false)
    val running: Boolean get() = job?.isActive == true
    val settings: AppSettings get() = Session.settings
    open val scrollBody: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.column(this).apply { fitsSystemWindows = true }
        val bar = MaterialToolbar(this).apply {
            title = toolTitle; subtitle = toolSubtitle
            setBackgroundColor(ContextCompat.getColor(this@ToolActivity, R.color.brand))
            setTitleTextColor(0xFFFFFFFF.toInt()); setSubtitleTextColor(0xFFDDE8FF.toInt())
            navigationIcon = ContextCompat.getDrawable(this@ToolActivity, androidx.appcompat.R.drawable.abc_ic_ab_back_material)?.mutate()?.apply { setTint(0xFFFFFFFF.toInt()) }
            navigationContentDescription = "Home"
            setNavigationOnClickListener { goHome() }
        }
        root.addView(bar, Ui.lp())
        body = Ui.column(this, 12)
        if (scrollBody) {
            val sv = ScrollView(this).apply { isFillViewport = true; addView(body) }
            root.addView(sv, Ui.lp(h = 0, weight = 1f))
        } else {
            root.addView(FrameLayout(this).apply { addView(body) }, Ui.lp(h = 0, weight = 1f))
        }
        bottom = Ui.column(this, 8)
        progress = LinearProgressIndicator(this).apply { max = 1000 }
        status = Ui.text(this, "", 13f, muted = true).apply { maxLines = 3 }
        cancelBtn = Ui.button(this, "Cancel") { cancelJob() }.apply { isEnabled = false }
        val r = Ui.row(this)
        r.addView(status, Ui.lp(w = 0, weight = 1f)); r.addView(cancelBtn)
        bottom.addView(progress, Ui.lp()); bottom.addView(r, Ui.lp())
        root.addView(bottom, Ui.lp())
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (running) cancelJob() else goHome() }
        })
        buildBody()
    }

    abstract fun buildBody()

    fun goHome() {
        startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }


    fun setProgress(f: Double, msg: String) {
        progress.setProgressCompat((f.coerceIn(0.0, 1.0) * 1000).toInt(), true)
        status.text = msg
    }

    open fun onBusy(busy: Boolean) {}

    /** Run work(progress, cancel) off the main thread; then onDone on the UI. */
    fun <T> run(busyMsg: String, work: suspend (progress: (Double, String) -> Unit, cancel: () -> Boolean) -> T, onDone: (T) -> Unit) {
        if (running) return
        cancelled.set(false)
        cancelBtn.isEnabled = true
        onBusy(true)
        setProgress(0.0, busyMsg)
        askNotifications()
        val app = applicationContext
        WorkService.start(app, "$toolTitle: $busyMsg")
        job = lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.Default) {
                    work({ f, m -> runOnUiThread { setProgress(f, m) }; WorkService.progress(app, toolTitle, m, f) }, { cancelled.get() })
                }
                setProgress(1.0, status.text.toString())
                onDone(res)
            } catch (e: CancelledException) {
                setProgress(0.0, "Cancelled.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                setProgress(0.0, "Error: ${e.message ?: e.javaClass.simpleName}")
                Ui.error(this@ToolActivity, e.message ?: e.javaClass.simpleName)
            } finally {
                WorkService.stop(app)
                cancelBtn.isEnabled = false
                onBusy(false)
            }
        }
    }

    private val notifPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }

    /** Progress of long jobs shows in a notification (Android 13+ asks once). */
    private fun askNotifications() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val p = android.Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(this, p) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        if (prefs.getBoolean("asked_notifications", false)) return
        prefs.edit().putBoolean("asked_notifications", true).apply()
        runCatching { notifPermission.launch(p) }
    }

    fun cancelJob() { cancelled.set(true) }

    /** Save a finished file to Downloads/ScanPress and remember it on Home. */
    fun saveOutput(file: File, name: String = file.name): Pair<Uri, String> {
        val r = Output.saveFile(this, file, name)
        settings.addRecent(name, r.first, toolKey)
        return r
    }

    /** A result card: title, body text, action buttons. */
    fun resultCard(title: String, text: String, vararg actions: Pair<String, () -> Unit>): View {
        val col = Ui.column(this, 12)
        col.addView(Ui.text(this, title, 16f, bold = true))
        col.addView(Ui.text(this, text).apply { setTextIsSelectable(true) })
        val flow = com.google.android.material.chip.ChipGroup(this)
        actions.forEach { (label, fn) -> flow.addView(com.google.android.material.chip.Chip(this).apply { this.text = label; setOnClickListener { fn() } }) }
        col.addView(flow)
        return Ui.card(this, col)
    }

    fun previewPdf(file: File) {
        startActivity(Intent(this, FinalPreviewActivity::class.java).putExtra(FinalPreviewActivity.EXTRA_FILE, file.absolutePath))
    }
}

/**
 * Thumbnails for lists of any length: rendered in the background only when a
 * page scrolls into view, kept in a bounded cache (24 MB), dropped when old.
 */
class ThumbLoader(private val scope: kotlinx.coroutines.CoroutineScope) {
    private val cache = object : android.util.LruCache<String, android.graphics.Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.byteCount
    }
    private val worker = Dispatchers.IO.limitedParallelism(2)

    fun bind(view: android.widget.ImageView, key: String, rotation: Int, load: () -> android.graphics.Bitmap?) {
        view.tag = key
        val hit = cache.get(key)
        if (hit != null) { view.setImageBitmap(rotated(hit, rotation)); return }
        view.setImageBitmap(null)
        scope.launch {
            val bmp = withContext(worker) { if (view.tag != key) null else runCatching { load() }.getOrNull() } ?: return@launch
            cache.put(key, bmp)
            if (view.tag == key) view.setImageBitmap(rotated(bmp, rotation))
        }
    }

    private fun rotated(b: android.graphics.Bitmap, rotation: Int) = if (rotation % 360 == 0) b else
        android.graphics.Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(rotation.toFloat()) }, true)
}
