package com.pdftreasury.scanpress

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Home: 5 tool cards, "What do you want to do?", Resume session, recent files. */
class HomeActivity : AppCompatActivity() {

    data class Tool(val key: String, val icon: String, val name: String, val desc: String, val keywords: String,
                    val cls: Class<out ToolActivity>)

    companion object {
        val TOOLS = listOf(
            Tool("compress", "🗜️", "Compress PDF", "Shrink PDFs - text and fonts stay sharp",
                "compress shrink reduce smaller size kb mb optimize email", CompressActivity::class.java),
            Tool("pdftools", "🧩", "PDF Tools", "Merge into one PDF, or split into parts",
                "merge combine join split extract pages separate range rotate delete reorder", PdfToolsActivity::class.java),
            Tool("scan", "📷", "Scan & Compress", "Camera or photos → clean scanned book",
                "scan photo camera book pages document flatten shadow b&w black white", ScanActivity::class.java),
            Tool("convert", "🔄", "Convert", "PDF, Word, Excel, PowerPoint, images, text",
                "convert word docx excel xlsx powerpoint pptx jpg png image csv html markdown txt", ConvertActivity::class.java),
            Tool("translate", "🌐", "Translate", "Keeps the layout - Hindi, Tamil and more",
                "translate language hindi tamil malayalam telugu kannada bengali marathi gujarati punjabi urdu english", TranslateActivity::class.java),
        )
        const val EXTRA_FILES = "files"

        fun matches(query: String): List<Tool> {
            val words = query.lowercase().replace("→", " ").split(Regex("\\s+"))
                .filter { it.isNotBlank() && it !in setOf("to", "a", "the", "my", "i", "want") }
            if (words.isEmpty()) return TOOLS
            return TOOLS.filter { t ->
                val hay = "${t.name} ${t.desc} ${t.keywords}".lowercase().split(Regex("[^\\p{L}\\p{N}&]+"))
                words.all { w -> hay.any { it.startsWith(w) || it.contains(w) } }
            }
        }
    }

    private lateinit var grid: GridLayout
    private lateinit var recentBox: LinearLayout
    private lateinit var resume: MaterialButton
    lateinit var search: EditText
    private val cards = HashMap<String, View>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.column(this, 16).apply { fitsSystemWindows = true }
        val top = Ui.row(this)
        top.addView(Ui.text(this, "ScanPress", 26f, bold = true), Ui.lp(w = 0, weight = 1f))
        top.addView(Ui.button(this, "⚙") { startActivity(Intent(this, SettingsActivity::class.java)) })
        root.addView(top)
        root.addView(Ui.text(this, "Every PDF tool in one place", 14f, muted = true))
        search = EditText(this).apply {
            hint = "What do you want to do?"
            setSingleLine()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, _, _ -> matches(text.toString()).firstOrNull()?.let { open(it) }; true }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) = filter(s.toString())
            })
        }
        root.addView(search, Ui.lp())
        grid = GridLayout(this).apply { columnCount = if (resources.configuration.screenWidthDp >= 600) 3 else 2 }
        for (t in TOOLS) {
            val col = Ui.column(this, 14)
            col.addView(Ui.text(this, "${t.icon}  ${t.name}", 17f, bold = true))
            col.addView(Ui.text(this, t.desc, 13f, muted = true))
            val card = Ui.card(this, col).apply {
                isClickable = true; isFocusable = true; contentDescription = t.name
                setOnClickListener { open(t) }
            }
            cards[t.key] = card
            grid.addView(card, GridLayout.LayoutParams().apply {
                width = 0; columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            })
        }
        root.addView(grid, Ui.lp())
        val rr = Ui.row(this)
        rr.addView(Ui.text(this, "Recent files", 15f, bold = true), Ui.lp(w = 0, weight = 1f))
        resume = Ui.button(this, "⟲ Resume session") { resumeBook() }
        rr.addView(resume)
        root.addView(rr)
        recentBox = Ui.column(this)
        root.addView(ScrollView(this).apply { addView(recentBox) }, Ui.lp(h = 0, weight = 1f))
        setContentView(root)
        if (savedInstanceState == null) handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleShare(intent) }

    override fun onResume() {
        super.onResume()
        search.setText("")
        refreshRecent()
    }

    private fun filter(q: String) {
        val keys = matches(q).map { it.key }.toSet()
        TOOLS.forEach { cards.getValue(it.key).visibility = if (it.key in keys) View.VISIBLE else View.GONE }
    }

    fun open(t: Tool, files: List<String> = emptyList()) {
        startActivity(Intent(this, t.cls).putStringArrayListExtra(EXTRA_FILES, ArrayList(files)))
    }

    private fun resumeBook() {
        val id = Session.settings.lastBook
        if (id == null || !Book.exists(this, id)) { Ui.toast(this, "No scan session to resume yet"); return }
        startActivity(Intent(this, ScanActivity::class.java).putExtra(ScanActivity.EXTRA_BOOK, id))
    }

    private fun refreshRecent() {
        recentBox.removeAllViews()
        resume.isEnabled = Session.settings.lastBook?.let { Book.exists(this, it) } == true
        val fmt = SimpleDateFormat("d MMM HH:mm", Locale.getDefault())
        val names = TOOLS.associate { it.key to it.name }
        val rec = Session.settings.recent
        if (rec.isEmpty()) recentBox.addView(Ui.text(this, "Files you create will appear here.", muted = true))
        rec.forEach { r ->
            val t = Ui.text(this, "${r.name}\n${names[r.tool] ?: ""} · ${fmt.format(Date(r.time))}").apply {
                setPadding(0, Ui.dp(context, 8), 0, Ui.dp(context, 8))
                setOnClickListener { Ui.open(this@HomeActivity, Uri.parse(r.uri), Files.mime(r.name)) }
            }
            recentBox.addView(t)
        }
    }

    /** Files shared from other apps: images -> Scan, PDFs -> Compress, others -> Convert. */
    private fun handleShare(intent: Intent?) {
        intent ?: return
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)) ?: emptyList()
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            else -> emptyList()
        }
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) { uris.mapNotNull { runCatching { Files.copyToCache(this@HomeActivity, it) }.getOrNull() } }
            if (files.isEmpty()) return@launch
            val exts = files.map { it.extension.lowercase() }.toSet()
            val key = when {
                exts.all { it in setOf("jpg", "jpeg", "png", "heic", "heif", "webp") } -> "scan"
                exts == setOf("pdf") -> "compress"
                else -> "convert"
            }
            open(TOOLS.first { it.key == key }, files.map(File::getAbsolutePath))
        }
    }
}
