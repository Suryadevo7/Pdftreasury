@file:Suppress("ResourceType")   // RadioButtons get small fixed ids in code

package com.pdftreasury.scanpress

import android.graphics.Bitmap
import android.graphics.Matrix
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.tabs.TabLayout
import com.pdftreasury.core.RangeException
import com.pdftreasury.core.Ranges
import com.pdftreasury.scanpress.databinding.ItemPageBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections

/** PDF Tools: Merge | Split (PdfBox, text and links kept). */
class PdfToolsActivity : ToolActivity() {
    override val toolTitle = "PDF Tools"
    override val toolSubtitle = "Merge and split - text and links stay intact"
    override val toolKey = "pdftools"
    override val scrollBody = false

    // merge state: files in order, pages in order
    data class MPage(val id: Int, val file: File, val index: Int, var rotation: Int = 0, var thumb: Bitmap? = null, var selected: Boolean = false)
    private val mFiles = mutableListOf<File>()
    private val mPages = mutableListOf<MPage>()
    private var nextId = 0
    // split state
    private var sFile: File? = null
    private val sPages = mutableListOf<MPage>()

    private lateinit var mergeView: LinearLayout
    private lateinit var splitView: LinearLayout
    private lateinit var fileList: LinearLayout
    private lateinit var mergeGrid: RecyclerView
    private lateinit var splitGrid: RecyclerView
    private lateinit var compressAfter: MaterialCheckBox
    private lateinit var mergeResult: android.widget.TextView
    private lateinit var mergeResults: LinearLayout
    private lateinit var splitResult: android.widget.TextView
    private lateinit var sName: android.widget.TextView
    private lateinit var modes: RadioGroup
    private lateinit var rangesEdit: EditText
    private lateinit var rangeErr: android.widget.TextView
    private lateinit var everyEdit: EditText
    lateinit var tabs: TabLayout

    private val pickMerge = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> addMerge(uris.map { Files.copyToCache(this, it) }) }
    private val pickSplit = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { loadSplit(Files.copyToCache(this, it)) } }

    override fun buildBody() {
        tabs = TabLayout(this).apply { addTab(newTab().setText("Merge")); addTab(newTab().setText("Split")) }
        body.addView(tabs, Ui.lp())
        mergeView = Ui.column(this); splitView = Ui.column(this).apply { visibility = View.GONE }
        body.addView(mergeView, Ui.lp(h = 0, weight = 1f)); body.addView(splitView, Ui.lp(h = 0, weight = 1f))
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(t: TabLayout.Tab) { mergeView.visibility = if (t.position == 0) View.VISIBLE else View.GONE; splitView.visibility = if (t.position == 1) View.VISIBLE else View.GONE }
            override fun onTabUnselected(t: TabLayout.Tab) = Unit
            override fun onTabReselected(t: TabLayout.Tab) = Unit
        })
        buildMerge(); buildSplit()
        intent.getStringArrayListExtra(HomeActivity.EXTRA_FILES)?.let { addMerge(it.map(::File)) }
    }

    // ---------------------------------------------------------------- merge
    private fun buildMerge() {
        val r = Ui.row(this)
        r.addView(Ui.button(this, "＋ Add PDFs / images") { pickMerge.launch(arrayOf("application/pdf", "image/*")) })
        r.addView(Ui.button(this, "Clear") { mFiles.clear(); mPages.clear(); refreshMerge() })
        mergeView.addView(r)
        mergeView.addView(Ui.text(this, "Files - use ▲▼ to change the order of whole files", 13f, bold = true))
        fileList = Ui.column(this); mergeView.addView(fileList)
        mergeView.addView(Ui.text(this, "Pages - long-press and drag to reorder; tap to select", 13f, bold = true))
        mergeGrid = RecyclerView(this).apply { layoutManager = GridLayoutManager(this@PdfToolsActivity, 3); adapter = PageAdapter(mPages, true) }
        attachDrag(mergeGrid, mPages)
        mergeView.addView(mergeGrid, Ui.lp(h = 0, weight = 1f))
        val tools = Ui.row(this)
        tools.addView(Ui.button(this, "⟲") { rotateSel(-90) }); tools.addView(Ui.button(this, "⟳") { rotateSel(90) })
        tools.addView(Ui.button(this, "🗑 Delete") { mPages.removeAll { it.selected }; refreshMerge() })
        mergeView.addView(tools)
        compressAfter = MaterialCheckBox(this).apply { text = "Compress after merge" }
        mergeView.addView(compressAfter)
        mergeView.addView(Ui.button(this, "Merge into one PDF", primary = true) { merge() }, Ui.lp())
        mergeResult = Ui.text(this, "", 13f, muted = true); mergeView.addView(mergeResult)
        mergeResults = Ui.column(this); mergeView.addView(mergeResults)
        refreshMerge()
    }

    fun addMerge(fs: List<File>) {
        if (fs.isEmpty()) return
        lifecycleScope.launch {
            val added = withContext(Dispatchers.IO) {
                fs.flatMap { f ->
                    runCatching { (0 until PdfKit.pageCount(this@PdfToolsActivity, f)).map { i -> MPage(nextId++, f, i, thumb = PdfKit.thumbnail(this@PdfToolsActivity, f, i, 240)) } }
                        .getOrElse { e -> runOnUiThread { Ui.error(this@PdfToolsActivity, "${f.name}: ${e.message}") }; emptyList() }
                }
            }
            added.map { it.file }.distinct().forEach { if (it !in mFiles) mFiles += it }
            mPages += added
            refreshMerge()
        }
    }

    private fun moveFile(f: File, d: Int) {
        val i = mFiles.indexOf(f); val j = i + d
        if (j !in mFiles.indices) return
        Collections.swap(mFiles, i, j)
        // whole files move; each file's own page order and edits stay
        val byFile = mPages.groupBy { it.file }
        mPages.clear(); mFiles.forEach { mPages += byFile[it].orEmpty() }
        refreshMerge()
    }

    private fun refreshMerge() {
        fileList.removeAllViews()
        mFiles.filter { f -> mPages.any { it.file == f } }.forEach { f ->
            val row = Ui.row(this)
            row.addView(Ui.text(this, f.name), Ui.lp(w = 0, weight = 1f))
            row.addView(Ui.button(this, "▲") { moveFile(f, -1) }); row.addView(Ui.button(this, "▼") { moveFile(f, 1) })
            fileList.addView(row)
        }
        mergeGrid.adapter?.notifyDataSetChanged()
    }

    private fun rotateSel(deg: Int) { mPages.filter { it.selected }.forEach { it.rotation = ((it.rotation + deg) % 360 + 360) % 360 }; refreshMerge() }

    private fun merge() {
        if (mPages.isEmpty()) { Ui.toast(this, "Add files to merge first"); return }
        val refs = mPages.map { PdfKit.PageRef(it.file, it.index, it.rotation) }
        val compress = compressAfter.isChecked
        run("Merging…", { progress, cancel ->
            val out = Files.work(this, "merged.pdf")
            PdfKit.merge(this, refs, out, { f, m -> progress(if (compress) 0.6 * f else f, m) }, cancel)
            if (compress) {
                val c = Files.work(this, "merged.pdf")
                val r = PdfKit.compress(out, c, null, 150, 65, progress = { f, m -> progress(0.6 + 0.4 * f, m) }, cancel = cancel)
                if (r.size < out.length()) c else out
            } else out
        }) { out ->
            val (uri, where) = saveOutput(out)
            mergeResult.text = "✅ Merged ${refs.size} pages → $where (${Ui.human(out.length())})"
            mergeResults.removeAllViews()
            mergeResults.addView(resultCard(out.name, "✅ ${refs.size} pages · ${Ui.human(out.length())}\nSaved: $where",
                "Preview" to { previewPdf(out) }, "Open" to { Ui.open(this, uri, "application/pdf") }, "Share" to { Ui.share(this, out) }))
        }
    }

    // ---------------------------------------------------------------- split
    private fun buildSplit() {
        val r = Ui.row(this)
        r.addView(Ui.button(this, "Choose PDF") { pickSplit.launch(arrayOf("application/pdf")) })
        sName = Ui.text(this, "No PDF chosen", muted = true); r.addView(sName, Ui.lp(w = 0, weight = 1f))
        splitView.addView(r)
        splitGrid = RecyclerView(this).apply { layoutManager = GridLayoutManager(this@PdfToolsActivity, 4); adapter = PageAdapter(sPages, false) }
        splitView.addView(splitGrid, Ui.lp(h = 0, weight = 1f))
        modes = RadioGroup(this)
        val ids = listOf("Every page → a separate PDF", "Custom ranges", "Every N pages", "Picked pages (tap thumbnails) → one PDF")
        ids.forEachIndexed { i, t -> modes.addView(RadioButton(this).apply { id = 100 + i; text = t }) }
        modes.check(101)
        splitView.addView(modes)
        rangesEdit = EditText(this).apply {
            hint = "e.g. 1-3, 5, 8-10"; setSingleLine()
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) { validate() }
            })
        }
        splitView.addView(rangesEdit, Ui.lp())
        rangeErr = Ui.text(this, "", 13f).apply { setTextColor(0xFFC62828.toInt()) }
        splitView.addView(rangeErr)
        val er = Ui.row(this)
        er.addView(Ui.text(this, "N = ")); everyEdit = Ui.number(this, 2, "N"); er.addView(everyEdit)
        splitView.addView(er)
        splitView.addView(Ui.button(this, "Split", primary = true) { split() }, Ui.lp())
        splitResult = Ui.text(this, "", 13f, muted = true); splitView.addView(splitResult)
    }

    fun loadSplit(f: File) {
        sFile = f; sPages.clear()
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) { runCatching { PdfKit.pageCount(this@PdfToolsActivity, f) }.getOrDefault(0) }
            sName.text = "${f.name} · $n pages"
            sPages += withContext(Dispatchers.IO) { (0 until n).map { MPage(it, f, it, thumb = PdfKit.thumbnail(this@PdfToolsActivity, f, it, 200)) } }
            splitGrid.adapter?.notifyDataSetChanged()
            validate()
        }
    }

    private fun validate(): Boolean {
        rangeErr.text = ""
        if (sFile != null && modes.checkedRadioButtonId == 101 && rangesEdit.text.isNotBlank()) {
            try { Ranges.parse(rangesEdit.text.toString(), sPages.size) } catch (e: RangeException) { rangeErr.text = "⚠ ${e.message}"; return false }
        }
        return true
    }

    private fun split() {
        val f = sFile ?: run { Ui.toast(this, "Choose a PDF first"); return }
        val mode = listOf("pages", "ranges", "every", "pick")[modes.checkedRadioButtonId - 100]
        val picked = sPages.filter { it.selected }.map { it.index }
        val ranges = rangesEdit.text.toString(); val every = everyEdit.text.toString().toIntOrNull() ?: 1
        try {
            if (mode == "ranges") Ranges.parse(ranges, sPages.size)
            if (mode == "pick" && picked.isEmpty()) throw RangeException("Tap the pages you want to extract first")
        } catch (e: RangeException) { rangeErr.text = "⚠ ${e.message}"; return }
        run("Splitting…", { progress, cancel ->
            val dir = File(cacheDir, "split/${System.nanoTime()}").apply { mkdirs() }
            val files = PdfKit.split(f, mode, dir, ranges, every, picked, progress, cancel)
            PdfKit.pack(files, dir, "${f.nameWithoutExtension}_split") to files.size
        }) { (out, n) ->
            val (uri, where) = saveOutput(out)
            splitResult.text = "✅ $n file(s) → $where" + if (out.extension == "zip") " (zipped)" else ""
            if (out.extension == "pdf") previewPdf(out) else Ui.open(this, uri, "application/zip")
        }
    }

    // ---------------------------------------------------------------- page grid
    private fun attachDrag(rv: RecyclerView, items: MutableList<MPage>) {
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0) {
            override fun onMove(r: RecyclerView, vh: RecyclerView.ViewHolder, t: RecyclerView.ViewHolder): Boolean {
                if (running) return false
                Collections.swap(items, vh.bindingAdapterPosition, t.bindingAdapterPosition)
                r.adapter?.notifyItemMoved(vh.bindingAdapterPosition, t.bindingAdapterPosition); return true
            }
            override fun onSwiped(vh: RecyclerView.ViewHolder, d: Int) = Unit
            override fun clearView(r: RecyclerView, vh: RecyclerView.ViewHolder) { super.clearView(r, vh); r.adapter?.notifyDataSetChanged() }
        }).attachToRecyclerView(rv)
    }

    inner class PageAdapter(private val items: List<MPage>, private val showFile: Boolean) : RecyclerView.Adapter<PageAdapter.VH>() {
        inner class VH(val v: ItemPageBinding) : RecyclerView.ViewHolder(v.root)
        override fun onCreateViewHolder(p: ViewGroup, t: Int) = VH(ItemPageBinding.inflate(LayoutInflater.from(p.context), p, false))
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, pos: Int) {
            val p = items[pos]
            val t = p.thumb
            h.v.thumb.setImageBitmap(if (t != null && p.rotation != 0) Bitmap.createBitmap(t, 0, 0, t.width, t.height, Matrix().apply { postRotate(p.rotation.toFloat()) }, true) else t)
            h.v.label.text = if (showFile) "${pos + 1} · ${p.file.name.take(12)} p${p.index + 1}" else "${p.index + 1}"
            (h.v.root as com.google.android.material.card.MaterialCardView).isChecked = p.selected
            h.v.root.strokeWidth = if (p.selected) Ui.dp(h.v.root.context, 3) else 0
            h.v.root.strokeColor = 0xFF1F6FEB.toInt()
            h.v.root.setOnClickListener {
                p.selected = !p.selected
                if (!showFile && p.selected) modes.check(103)
                notifyItemChanged(pos)
            }
        }
    }
}
