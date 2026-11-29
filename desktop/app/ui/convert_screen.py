"""Convert: any supported format to any other."""
from __future__ import annotations

import os
import tempfile

from PySide6.QtWidgets import (QCheckBox, QComboBox, QFileDialog, QHBoxLayout, QLabel, QListWidget,
                               QListWidgetItem, QPushButton, QSplitter, QVBoxLayout, QWidget)

from ..core import convert as cv
from ..core.convert import office
from .base import ToolScreen
from .dialogs import FinalPreviewDialog
from .style import Card, FileList, human, muted, open_folder, open_path, primary

ALL_EXTS = {e for _, exts in cv.FORMATS.values() for e in exts}


class ConvertScreen(ToolScreen):
    key = "convert"
    title = "Convert"
    subtitle = "PDF, Word, Excel, PowerPoint, OpenDocument, RTF, HTML, Markdown, text and images - in any direction"

    def __init__(self, win):
        super().__init__(win)
        split = QSplitter()
        left = QWidget()
        lv = QVBoxLayout(left)
        lv.setContentsMargins(0, 0, 0, 0)
        lv.addWidget(QLabel("<b>Files</b> (batch: each file is converted separately)"))
        self.files = FileList(ALL_EXTS, "Drop files here or click Add")
        self.files.changed.connect(self._files_changed)
        lv.addWidget(self.files, 1)
        r = QHBoxLayout()
        add = QPushButton("Add files…")
        add.clicked.connect(self.choose)
        rm = QPushButton("Remove")
        rm.clicked.connect(self.files.remove_selected)
        r.addWidget(add)
        r.addWidget(rm)
        r.addStretch(1)
        lv.addLayout(r)
        self.detected = muted("Detected type: -")
        lv.addWidget(self.detected)
        row = QHBoxLayout()
        row.addWidget(QLabel("<b>Convert to:</b>"))
        self.target = QComboBox()
        self.target.setMinimumWidth(320)
        row.addWidget(self.target, 1)
        lv.addLayout(row)
        self.compress = QCheckBox("Compress output (PDF results)")
        self.scan = QCheckBox("Images → PDF: run the Scan step first (flatten, clean, B&&W)")
        self.landscape = QCheckBox("Wide sheets (over 20 columns) on landscape pages")
        self.landscape.setChecked(True)
        for w in (self.compress, self.scan, self.landscape):
            lv.addWidget(w)
        self.lo = QLabel()
        self.lo.setOpenExternalLinks(True)
        self.lo.setWordWrap(True)
        lv.addWidget(self.lo)
        self.go = primary("Convert")
        self.go.clicked.connect(self.start)
        lv.addWidget(self.go)
        split.addWidget(left)
        right = QWidget()
        rv = QVBoxLayout(right)
        rv.setContentsMargins(0, 0, 0, 0)
        rv.addWidget(QLabel("<b>Results</b>"))
        self.results = QListWidget()
        rv.addWidget(self.results, 1)
        split.addWidget(right)
        split.setSizes([430, 560])
        self.lay.addWidget(split, 1)
        self._lo_status()
        self._files_changed()

    def _lo_status(self):
        if office.available():
            self.lo.setText("<span style='color:#1A7F37'>LibreOffice found - Office formats use it for best fidelity.</span>")
        else:
            self.lo.setText("LibreOffice isn't installed, so some Office conversions are unavailable or approximate. "
                            f"<a href='{office.INSTALL_URL}'>Install LibreOffice (free)</a>, then set its path in Settings if needed.")

    def choose(self):
        exts = " ".join(f"*{e}" for e in sorted(ALL_EXTS))
        files, _ = QFileDialog.getOpenFileNames(self, "Add files to convert", "", f"Supported files ({exts})")
        self.files.add(files)

    def open_path(self, path):
        self.files.add([path])

    def _files_changed(self):
        paths = self.files.paths()
        self.target.clear()
        if not paths:
            self.detected.setText("Detected type: -")
            self.go.setEnabled(False)
            return
        kinds = sorted({cv.detect(p) for p in paths})
        self.detected.setText("Detected type: " + ", ".join(cv.FORMATS[k][0] for k in kinds if k))
        # only targets valid for every selected file
        common = None
        routes = {}
        for k in kinds:
            rs = {r.dst: r for r in cv.targets_for(k)}
            routes[k] = rs
            common = set(rs) if common is None else common & set(rs)
        order = list(cv.FORMATS)
        for dst in sorted(common or [], key=order.index):
            r = routes[kinds[0]][dst]
            label = r.label if len(kinds) == 1 else f"{cv.FORMATS[dst][0]}  —  {max((routes[k][dst].quality for k in kinds), key=cv.registry.QUALITY_RANK.get)}"
            self.target.addItem(label, dst)
        self.go.setEnabled(self.target.count() > 0 and not self.running)
        if self.target.count() == 0:
            self.target.addItem("No common target for these files", None)

    def set_busy(self, on):
        for w in (self.go, self.files, self.target):
            w.setEnabled(not on)

    def options(self) -> cv.Options:
        return cv.Options(scan_images=self.scan.isChecked(), compress_pdf=self.compress.isChecked(),
                          landscape="auto" if self.landscape.isChecked() else "no")

    def start(self):
        paths = self.files.paths()
        dst = self.target.currentData()
        if not paths or not dst:
            return
        opts = self.options()
        out_dir = self.settings.output_folder or None

        def work(progress, cancel):
            res = []
            for i, p in enumerate(paths):
                sub = lambda f, m, i=i: progress((i + f) / len(paths), f"[{i + 1}/{len(paths)}] {os.path.basename(p)}: {m}")
                try:
                    res.append((p, cv.convert(p, dst, out_dir, opts, sub, cancel), None))
                except Exception as e:
                    from ..core.compressor import Cancelled
                    if isinstance(e, Cancelled):
                        raise
                    res.append((p, None, str(e)))
            return res
        self.run(work, on_done=self._done, busy_msg="Converting…")

    def _done(self, items):
        self.results.clear()
        ok = 0
        for src, r, err in items:
            card = Card()
            card.lay.addWidget(QLabel(f"<b>{os.path.basename(src)}</b>"))
            row = QHBoxLayout()
            if err:
                l = QLabel(f"⛔ {err}")
                l.setWordWrap(True)
                card.lay.addWidget(l)
            else:
                ok += 1
                card.lay.addWidget(QLabel(f"✅ → <b>{os.path.basename(r.output)}</b>  ({human(os.path.getsize(r.output))}) · "
                                          f"{r.route.quality}"))
                rep = muted("Report: " + "; ".join(r.report))
                card.lay.addWidget(rep)
                self.settings.add_recent(r.output, self.key)
                pv = QPushButton("Preview")
                pv.clicked.connect(lambda _=False, o=r.output: self.preview(o))
                op = QPushButton("Open")
                op.clicked.connect(lambda _=False, o=r.output: open_path(o))
                fo = QPushButton("Open folder")
                fo.clicked.connect(lambda _=False, o=r.output: open_folder(o))
                for b in (pv, op, fo):
                    row.addWidget(b)
            row.addStretch(1)
            card.lay.addLayout(row)
            it = QListWidgetItem()
            it.setSizeHint(card.sizeHint())
            self.results.addItem(it)
            self.results.setItemWidget(it, card)
        self.taskbar.progress(1.0, f"Done: {ok} of {len(items)} converted.")

    def preview(self, path: str):
        """PDF previews directly; other outputs are shown through a temporary PDF."""
        fmt = cv.detect(path)
        if fmt == "pdf":
            FinalPreviewDialog(os.path.basename(path), open(path, "rb").read(), self.win.tasks, self).exec()
            return
        if path.endswith(".zip") or fmt is None:
            open_folder(path)
            return
        if "pdf" not in {r.dst for r in cv.targets_for(fmt)}:
            open_path(path)
            return

        def work(progress, cancel):
            with tempfile.TemporaryDirectory() as td:
                r = cv.convert(path, "pdf", td, progress=progress, cancel=cancel)
                return open(r.output, "rb").read()
        self.run(work, on_done=lambda data: FinalPreviewDialog(os.path.basename(path), data, self.win.tasks, self).exec(),
                 busy_msg="Preparing preview…")
