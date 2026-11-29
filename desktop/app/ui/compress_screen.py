"""Compress PDF (no scan step)."""
from __future__ import annotations

import os

from PySide6.QtWidgets import (QComboBox, QFileDialog, QHBoxLayout, QLabel, QListWidget,
                               QListWidgetItem, QMessageBox, QPushButton, QSpinBox, QSplitter,
                               QVBoxLayout, QWidget)

from ..core.pdfcompress import PRESETS, compress_pdf, save_result
from .base import ToolScreen
from .dialogs import FinalPreviewDialog
from .style import PDF_EXTS, Card, FileList, human, muted, open_folder, primary


class CompressScreen(ToolScreen):
    key = "compress"
    title = "Compress PDF"
    subtitle = "Pages keep their original look: text and fonts untouched, only images are recompressed"

    def __init__(self, win):
        super().__init__(win)
        split = QSplitter()
        left = QWidget()
        lv = QVBoxLayout(left)
        lv.setContentsMargins(0, 0, 0, 0)
        lv.addWidget(QLabel("<b>PDF files</b> (each is compressed separately)"))
        self.files = FileList(PDF_EXTS, "Drop PDFs here or click Add")
        lv.addWidget(self.files, 1)
        row = QHBoxLayout()
        add = QPushButton("Add PDFs…")
        add.clicked.connect(self.choose)
        rm = QPushButton("Remove")
        rm.clicked.connect(self.files.remove_selected)
        row.addWidget(add)
        row.addWidget(rm)
        row.addStretch(1)
        lv.addLayout(row)
        opts = QHBoxLayout()
        opts.addWidget(QLabel("Preset:"))
        self.preset = QComboBox()
        for key, p in PRESETS.items():
            self.preset.addItem(p.label, key)
        self.preset.currentIndexChanged.connect(self._preset_changed)
        opts.addWidget(self.preset)
        self.kb = QSpinBox()
        self.kb.setRange(10, 500000)
        self.kb.setSuffix(" KB")
        self.kb.setValue(int(self.settings.target_kb))
        self.kb.hide()
        opts.addWidget(self.kb)
        opts.addStretch(1)
        lv.addLayout(opts)
        self.hint = muted("")
        lv.addWidget(self.hint)
        self.go = primary("Compress")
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
        split.setSizes([420, 560])
        self.lay.addWidget(split, 1)
        self._preset_changed()

    def _preset_changed(self):
        key = self.preset.currentData()
        self.kb.setVisible(key == "custom")
        self.hint.setText({
            "max": "Finds the highest image quality that fits in 100 KB (never below 150 DPI / JPEG 40).",
            "balanced": "Images at 150 DPI, JPEG quality 65 - good for email and screens.",
            "high": "Images at 220 DPI, JPEG quality 85 - good for printing.",
            "custom": "Finds the highest image quality that fits in the size you choose.",
        }[key])

    def choose(self):
        files, _ = QFileDialog.getOpenFileNames(self, "Add PDFs", "", "PDF files (*.pdf)")
        self.files.add(files)

    def set_busy(self, on):
        for w in (self.go, self.files, self.preset, self.kb):
            w.setEnabled(not on)

    def open_path(self, path):
        if path.lower().endswith(".pdf"):
            self.files.add([path])

    def _out_path(self, src: str) -> str:
        folder = self.settings.output_folder or os.path.dirname(src)
        stem = os.path.splitext(os.path.basename(src))[0]
        return os.path.join(folder, f"{stem}_compressed.pdf")

    def start(self):
        paths = self.files.paths()
        if not paths:
            QMessageBox.information(self, self.title, "Add one or more PDFs first.")
            return
        key = self.preset.currentData()
        p = PRESETS[key]
        target = self.kb.value() if key == "custom" else p.target_kb
        min_dpi = max(150, self.settings.min_dpi)

        def work(progress, cancel):
            out = []
            for i, path in enumerate(paths):
                sub = lambda f, m, i=i: progress((i + f) / len(paths), f"[{i + 1}/{len(paths)}] {os.path.basename(path)}: {m}")
                try:
                    r = compress_pdf(path, target_kb=target, dpi=p.dpi, quality=p.quality, min_dpi=min_dpi,
                                     progress=sub, cancel=cancel)
                    dest = self._out_path(path)
                    if r.ok:
                        save_result(r, dest)
                    out.append((path, r, dest, None))
                except Exception as e:
                    from ..core.compressor import Cancelled
                    if isinstance(e, Cancelled):
                        raise
                    out.append((path, None, None, str(e)))
            return out
        self.run(work, on_done=self._done, busy_msg="Compressing…")

    def _done(self, items):
        self.results.clear()
        ok = 0
        for path, r, dest, err in items:
            card = Card()
            card.lay.addWidget(QLabel(f"<b>{os.path.basename(path)}</b>"))
            row = QHBoxLayout()
            if err:
                card.lay.addWidget(QLabel(f"⛔ {err}"))
            elif r.ok:
                ok += 1
                pct = 100 * (1 - r.size / max(1, r.original_size))
                card.lay.addWidget(QLabel(f"✅ {human(r.original_size)} → <b>{human(r.size)}</b>  "
                                          f"({pct:.0f}% smaller) · {r.summary()}"))
                card.lay.addWidget(muted("Saved: " + dest + "\n" + " · ".join(r.notes)))
                self.settings.add_recent(dest, self.key)
                self._buttons(row, r, dest)
            else:
                card.lay.addWidget(QLabel(f"⛔ <b>Smallest readable size is {r.min_size_kb:.0f} KB</b> "
                                          f"(target {r.target_bytes // 1024} KB). Nothing was saved yet."))
                card.lay.addWidget(muted(" · ".join(r.notes)))
                save = QPushButton(f"Save at {r.min_size_kb:.0f} KB")
                save.clicked.connect(lambda _=False, r=r, d=dest, c=card: self._save_anyway(r, d, c))
                row.addWidget(save)
                prev = QPushButton("Preview")
                prev.clicked.connect(lambda _=False, r=r, p=path: FinalPreviewDialog(os.path.basename(p), r.data, self.win.tasks, self).exec())
                row.addWidget(prev)
            row.addStretch(1)
            card.lay.addLayout(row)
            it = QListWidgetItem()
            it.setSizeHint(card.sizeHint())
            self.results.addItem(it)
            self.results.setItemWidget(it, card)
        self.taskbar.progress(1.0, f"Done: {ok} of {len(items)} file(s) saved.")

    def _buttons(self, row, r, dest):
        prev = QPushButton("Preview")
        prev.clicked.connect(lambda: FinalPreviewDialog(os.path.basename(dest), r.data, self.win.tasks, self).exec())
        fol = QPushButton("Open folder")
        fol.clicked.connect(lambda: open_folder(dest))
        row.addWidget(prev)
        row.addWidget(fol)

    def _save_anyway(self, r, dest, card):
        save_result(r, dest)
        self.settings.add_recent(dest, self.key)
        card.lay.addWidget(QLabel(f"✅ Saved {human(r.size)}: {dest}"))
