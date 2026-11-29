"""PDF Tools: Merge | Split (PyMuPDF, no rasterising)."""
from __future__ import annotations

import os
import tempfile

from PySide6.QtCore import Qt
from PySide6.QtGui import QIcon, QTransform
from PySide6.QtWidgets import (QButtonGroup, QCheckBox, QFileDialog, QHBoxLayout, QLabel, QLineEdit,
                               QListWidgetItem, QMessageBox, QPushButton, QRadioButton, QSpinBox,
                               QSplitter, QTabWidget, QVBoxLayout, QWidget)

from ..core import pdfops
from ..core.pdfcompress import compress_pdf
from .base import ToolScreen
from .dialogs import FinalPreviewDialog
from .qt_utils import np_to_pixmap
from .style import IMAGE_EXTS, PDF_EXTS, FileList, ThumbGrid, human, muted, open_folder, primary

ROLE = Qt.ItemDataRole.UserRole


class PdfToolsScreen(ToolScreen):
    key = "pdftools"
    title = "PDF Tools"
    subtitle = "Merge and split PDFs - text, fonts and links stay intact"

    def __init__(self, win):
        super().__init__(win)
        self.tabs = QTabWidget()
        self.merge = MergeTab(self)
        self.split = SplitTab(self)
        self.tabs.addTab(self.merge, "Merge")
        self.tabs.addTab(self.split, "Split")
        self.lay.addWidget(self.tabs, 1)

    def set_busy(self, on):
        self.tabs.setEnabled(not on)

    def open_path(self, path):
        if path.lower().endswith(".pdf"):
            self.tabs.setCurrentWidget(self.split)
            self.split.load(path)


# ---------------------------------------------------------------------------
class MergeTab(QWidget):
    """Files on the left (drag to reorder files), every page on the right
    (drag to reorder pages, rotate, delete)."""

    def __init__(self, screen: PdfToolsScreen):
        super().__init__()
        self.s = screen
        self.pages: dict[int, dict] = {}       # key -> {source, index, rotation, pix}
        self._next = 0
        lay = QVBoxLayout(self)
        split = QSplitter()
        left = QWidget()
        lv = QVBoxLayout(left)
        lv.setContentsMargins(0, 0, 0, 0)
        lv.addWidget(QLabel("<b>Files</b> - drag to change the order"))
        self.files = FileList(PDF_EXTS | IMAGE_EXTS, "Drop PDFs and images here")
        self.files.changed.connect(self._files_changed)
        lv.addWidget(self.files, 1)
        r = QHBoxLayout()
        b = QPushButton("Add files…")
        b.clicked.connect(self.choose)
        rm = QPushButton("Remove file")
        rm.clicked.connect(self.files.remove_selected)
        r.addWidget(b)
        r.addWidget(rm)
        lv.addLayout(r)
        split.addWidget(left)
        right = QWidget()
        rv = QVBoxLayout(right)
        rv.setContentsMargins(0, 0, 0, 0)
        rv.addWidget(QLabel("<b>Pages</b> - drag to reorder; select to rotate or delete"))
        self.grid = ThumbGrid()
        self.grid.reordered.connect(self._renumber)
        rv.addWidget(self.grid, 1)
        tools = QHBoxLayout()
        for text, fn in (("⟲ Rotate left", lambda: self.rotate(-90)), ("⟳ Rotate right", lambda: self.rotate(90)),
                         ("🗑 Delete pages", self.delete)):
            bb = QPushButton(text)
            bb.clicked.connect(fn)
            tools.addWidget(bb)
        tools.addStretch(1)
        rv.addLayout(tools)
        split.addWidget(right)
        split.setSizes([320, 680])
        lay.addWidget(split, 1)
        bottom = QHBoxLayout()
        self.compress = QCheckBox("Compress after merge")
        bottom.addWidget(self.compress)
        bottom.addStretch(1)
        self.go = primary("Merge into one PDF")
        self.go.clicked.connect(self.start)
        bottom.addWidget(self.go)
        lay.addLayout(bottom)
        self.result = muted("")
        lay.addWidget(self.result)

    def choose(self):
        files, _ = QFileDialog.getOpenFileNames(self, "Add PDFs or images", "",
                                                "PDFs and images (*.pdf *.jpg *.jpeg *.png *.tif *.tiff *.webp *.heic *.bmp)")
        self.files.add(files)

    def _files_changed(self):
        """Rebuild the page grid: file order from the list, page edits kept."""
        order = self.files.paths()
        known = {}
        for k, p in self.pages.items():
            known.setdefault(p["source"], []).append(k)
        # load thumbnails for newly added files
        for path in order:
            if path not in known:
                try:
                    n = pdfops.page_count(path)
                except Exception as e:
                    QMessageBox.warning(self, "Merge", f"{os.path.basename(path)}: {e}")
                    continue
                known[path] = []
                for i in range(n):
                    k = self._next
                    self._next += 1
                    pix = np_to_pixmap(pdfops.thumbnail(path, i, 180))
                    self.pages[k] = {"source": path, "index": i, "rotation": 0, "pix": pix}
                    known[path].append(k)
        for path in list(known):
            if path not in order:
                for k in known.pop(path):
                    self.pages.pop(k, None)
        # keep the user's page order inside each file
        current = [k for k in self.grid.keys() if k in self.pages]
        seq = []
        for path in order:
            ks = known.get(path, [])
            ks_sorted = sorted(ks, key=lambda k: current.index(k) if k in current else 10_000 + k)
            seq += ks_sorted
        self.grid.clear()
        for k in seq:
            it = QListWidgetItem()
            it.setData(ROLE, k)
            self.grid.addItem(it)
        self._renumber()

    def _renumber(self):
        for i in range(self.grid.count()):
            it = self.grid.item(i)
            p = self.pages[it.data(ROLE)]
            pm = p["pix"]
            if p["rotation"]:
                pm = pm.transformed(QTransform().rotate(p["rotation"]))
            it.setIcon(QIcon(pm))
            it.setText(f"{i + 1}\n{os.path.basename(p['source'])[:18]} p{p['index'] + 1}")

    def rotate(self, deg):
        for k in self.grid.selected_keys():
            self.pages[k]["rotation"] = (self.pages[k]["rotation"] + deg) % 360
        self._renumber()

    def delete(self):
        for it in self.grid.selectedItems():
            self.pages.pop(it.data(ROLE), None)
            self.grid.takeItem(self.grid.row(it))
        self._renumber()

    def refs(self) -> list[pdfops.PageRef]:
        return [pdfops.PageRef(self.pages[k]["source"], self.pages[k]["index"], self.pages[k]["rotation"])
                for k in self.grid.keys()]

    def start(self):
        refs = self.refs()
        if not refs:
            QMessageBox.information(self, "Merge", "Add files to merge first.")
            return
        folder = self.s.settings.output_folder or os.path.dirname(refs[0].source)
        out, _ = QFileDialog.getSaveFileName(self, "Save merged PDF", os.path.join(folder, "merged.pdf"), "PDF (*.pdf)")
        if not out:
            return
        compress = self.compress.isChecked()

        def work(progress, cancel):
            data = pdfops.merge(refs, None, lambda f, m: progress(0.6 * f if compress else f, m), cancel)
            note = ""
            if compress:
                r = compress_pdf(data, dpi=150, quality=65, progress=lambda f, m: progress(0.6 + 0.4 * f, m), cancel=cancel)
                note = f" (compressed from {human(len(data))})"
                data = r.data if r.size < len(data) else data
            with open(out, "wb") as f:
                f.write(data)
            return out, data, note
        self.s.run(work, on_done=self._done, busy_msg="Merging…")

    def _done(self, res):
        out, data, note = res
        self.s.settings.add_recent(out, self.s.key)
        self.result.setText(f"✅ Merged {len(self.refs())} pages → {out}  ({human(len(data))}){note}")
        self.s.taskbar.progress(1.0, "Merged.")
        FinalPreviewDialog(os.path.basename(out), data, self.s.win.tasks, self).exec()


# ---------------------------------------------------------------------------
class SplitTab(QWidget):
    def __init__(self, screen: PdfToolsScreen):
        super().__init__()
        self.s = screen
        self.path = None
        lay = QVBoxLayout(self)
        top = QHBoxLayout()
        b = QPushButton("Choose PDF…")
        b.clicked.connect(self.choose)
        top.addWidget(b)
        self.name = QLabel("No PDF chosen")
        top.addWidget(self.name, 1)
        lay.addLayout(top)
        self.grid = ThumbGrid()
        self.grid.setDragDropMode(ThumbGrid.DragDropMode.NoDragDrop)
        self.grid.itemSelectionChanged.connect(self._picked)
        lay.addWidget(self.grid, 1)

        modes = QVBoxLayout()
        self.group = QButtonGroup(self)
        self.m_pages = QRadioButton("Every page → a separate PDF")
        self.m_ranges = QRadioButton("Custom ranges:")
        self.m_every = QRadioButton("Every N pages:")
        self.m_pick = QRadioButton("Pick pages by clicking the thumbnails → one new PDF")
        for i, w in enumerate((self.m_pages, self.m_ranges, self.m_every, self.m_pick)):
            self.group.addButton(w, i)
        self.m_ranges.setChecked(True)
        modes.addWidget(self.m_pages)
        rr = QHBoxLayout()
        rr.addWidget(self.m_ranges)
        self.ranges = QLineEdit()
        self.ranges.setPlaceholderText("e.g. 1-3, 5, 8-10")
        self.ranges.textChanged.connect(self._validate)
        rr.addWidget(self.ranges, 1)
        modes.addLayout(rr)
        self.err = QLabel("")
        self.err.setObjectName("Error")
        modes.addWidget(self.err)
        er = QHBoxLayout()
        er.addWidget(self.m_every)
        self.every = QSpinBox()
        self.every.setRange(1, 10000)
        self.every.setValue(2)
        er.addWidget(self.every)
        er.addStretch(1)
        modes.addLayout(er)
        modes.addWidget(self.m_pick)
        self.group.idToggled.connect(lambda *_: self._validate())
        lay.addLayout(modes)
        bottom = QHBoxLayout()
        self.result = muted("")
        bottom.addWidget(self.result, 1)
        self.open_btn = QPushButton("Open folder")
        self.open_btn.clicked.connect(lambda: open_folder(self._last_out))
        self.open_btn.hide()
        self._last_out = ""
        bottom.addWidget(self.open_btn)
        self.go = primary("Split")
        self.go.clicked.connect(self.start)
        bottom.addWidget(self.go)
        lay.addLayout(bottom)

    def choose(self):
        f, _ = QFileDialog.getOpenFileName(self, "Choose a PDF", "", "PDF (*.pdf)")
        if f:
            self.load(f)

    def load(self, path):
        self.path = path
        self.grid.clear()
        try:
            n = pdfops.page_count(path)
        except Exception as e:
            QMessageBox.warning(self, "Split", str(e))
            return
        self.name.setText(f"<b>{os.path.basename(path)}</b> · {n} pages")
        for i in range(n):
            it = QListWidgetItem(QIcon(np_to_pixmap(pdfops.thumbnail(path, i, 180))), str(i + 1))
            it.setData(ROLE, i)
            self.grid.addItem(it)
        self._validate()

    def _picked(self):
        if self.grid.selectedItems():
            self.m_pick.setChecked(True)

    def _validate(self) -> bool:
        self.err.setText("")
        if self.path and self.m_ranges.isChecked() and self.ranges.text().strip():
            try:
                pdfops.parse_ranges(self.ranges.text(), self.grid.count())
            except pdfops.RangeError as e:
                self.err.setText(f"⚠ {e}")
                return False
        return True

    def mode(self) -> str:
        return {0: "pages", 1: "ranges", 2: "every", 3: "pick"}[self.group.checkedId()]

    def start(self):
        if not self.path:
            QMessageBox.information(self, "Split", "Choose a PDF first.")
            return
        mode = self.mode()
        picked = sorted(self.grid.selected_keys())
        try:   # validate before asking for a folder
            if mode == "ranges":
                pdfops.parse_ranges(self.ranges.text(), self.grid.count())
            if mode == "pick" and not picked:
                raise pdfops.RangeError("Click the pages you want to extract first")
        except pdfops.RangeError as e:
            self.err.setText(f"⚠ {e}")
            return
        folder = QFileDialog.getExistingDirectory(self, "Save the parts in…",
                                                  self.s.settings.output_folder or os.path.dirname(self.path))
        if not folder:
            return
        stem = os.path.splitext(os.path.basename(self.path))[0]
        path, ranges, every = self.path, self.ranges.text(), self.every.value()

        def work(progress, cancel):
            tmp = tempfile.mkdtemp(prefix="split_", dir=folder)
            files = pdfops.split(path, mode, tmp, ranges=ranges, every=every, picked=picked,
                                 progress=progress, cancel=cancel)
            out = pdfops.package(files, folder, f"{stem}_split")
            if out.startswith(tmp):
                final = os.path.join(folder, os.path.basename(out))
                os.replace(out, final)
                out = final
            try:
                os.rmdir(tmp)
            except OSError:
                pass
            return out, len(files)
        self.s.run(work, on_done=self._done, busy_msg="Splitting…")

    def _done(self, res):
        out, n = res
        self.s.settings.add_recent(out, self.s.key)
        self.result.setText(f"✅ {n} file(s) → {out}" + ("  (zipped)" if out.endswith(".zip") else ""))
        self.s.taskbar.progress(1.0, "Split done.")
        self._last_out = out
        self.open_btn.show()
