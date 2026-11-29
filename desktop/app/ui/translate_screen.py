"""Translate: Google-Translate-style, but for whole documents."""
from __future__ import annotations

import os

from PySide6.QtCore import QStringListModel, Qt
from PySide6.QtWidgets import (QCheckBox, QComboBox, QCompleter, QFileDialog, QHBoxLayout,
                               QHeaderView, QLabel, QMessageBox, QPlainTextEdit, QPushButton,
                               QSplitter, QTableWidget, QTableWidgetItem, QTabWidget, QVBoxLayout,
                               QWidget)

from ..core import translate as T
from ..core.translate.documents import sample_segments
from .base import ToolScreen
from .dialogs import FinalPreviewDialog
from .style import muted, open_folder, open_path, primary

DOC_FILTER = "Documents (*.pdf *.docx *.xlsx *.pptx *.txt *.md)"
ENGINE_LABELS = {"argos": "Offline (Argos Translate, free)", "google": "Google Cloud Translation",
                 "deepl": "DeepL"}


def _lang_combo(with_auto: bool) -> QComboBox:
    """Searchable language dropdown; Indian languages + English pinned on top."""
    c = QComboBox()
    c.setEditable(True)
    c.setInsertPolicy(QComboBox.InsertPolicy.NoInsert)
    if with_auto:
        c.addItem("Auto-detect", None)
    langs = T.ordered()
    for i, l in enumerate(langs):
        c.addItem(f"{l.name}  ·  {l.native}", l.code)
        if i == len(T.PINNED) - 1:
            c.insertSeparator(c.count())
    comp = QCompleter(QStringListModel([c.itemText(i) for i in range(c.count())]), c)
    comp.setFilterMode(Qt.MatchFlag.MatchContains)
    comp.setCaseSensitivity(Qt.CaseSensitivity.CaseInsensitive)
    c.setCompleter(comp)
    return c


def _select(c: QComboBox, code) -> None:
    i = c.findData(code)
    if i >= 0:
        c.setCurrentIndex(i)


class TranslateScreen(ToolScreen):
    key = "translate"
    title = "Translate"
    subtitle = "Keeps the layout and the format: PDF, Word, Excel, PowerPoint, text - Hindi, Tamil and 30+ languages"

    def __init__(self, win):
        super().__init__(win)
        self.path: str | None = None
        self.result: T.TranslateResult | None = None
        split = QSplitter()
        left = QWidget()
        lv = QVBoxLayout(left)
        lv.setContentsMargins(0, 0, 0, 0)
        self.input_tabs = QTabWidget()
        doc = QWidget()
        dl = QVBoxLayout(doc)
        row = QHBoxLayout()
        b = QPushButton("Choose document…")
        b.clicked.connect(self.choose)
        row.addWidget(b)
        self.doc_label = muted("PDF (text or scanned), DOCX, XLSX, PPTX or TXT")
        row.addWidget(self.doc_label, 1)
        dl.addLayout(row)
        dl.addStretch(1)
        self.input_tabs.addTab(doc, "Document")
        self.paste = QPlainTextEdit()
        self.paste.setPlaceholderText("Paste or type text here…")
        self.paste.textChanged.connect(self._paste_changed)
        self.input_tabs.addTab(self.paste, "Paste text")
        lv.addWidget(self.input_tabs, 1)

        self.detected = QLabel("Detected: -")
        self.detected.setStyleSheet("font-weight:600")
        lv.addWidget(self.detected)
        r1 = QHBoxLayout()
        r1.addWidget(QLabel("From:"))
        self.src = _lang_combo(True)
        r1.addWidget(self.src, 1)
        r1.addWidget(QLabel("To:"))
        self.tgt = _lang_combo(False)
        _select(self.tgt, "hi")
        r1.addWidget(self.tgt, 1)
        lv.addLayout(r1)
        self.bilingual = QCheckBox("Also make a side-by-side bilingual PDF")
        self.text_only = QComboBox()
        self.text_only.addItem("Same format as the input", None)
        self.text_only.addItem("+ translated text only (.txt)", "txt")
        self.text_only.addItem("+ translated text only (.docx)", "docx")
        lv.addWidget(self.bilingual)
        lv.addWidget(self.text_only)
        self.engine_label = muted("")
        lv.addWidget(self.engine_label)
        self.go = primary("Translate")
        self.go.clicked.connect(self.start)
        lv.addWidget(self.go)
        split.addWidget(left)

        right = QWidget()
        rv = QVBoxLayout(right)
        rv.setContentsMargins(0, 0, 0, 0)
        head = QHBoxLayout()
        head.addWidget(QLabel("<b>Preview</b>"), 1)
        self.pages_btn = QPushButton("Preview translated pages")
        self.pages_btn.clicked.connect(self.preview_pages)
        self.open_btn = QPushButton("Open")
        self.open_btn.clicked.connect(lambda: self.result and open_path(self.result.main))
        self.folder_btn = QPushButton("Open folder")
        self.folder_btn.clicked.connect(lambda: self.result and open_folder(self.result.main))
        for w in (self.pages_btn, self.open_btn, self.folder_btn):
            w.setEnabled(False)
            head.addWidget(w)
        rv.addLayout(head)
        self.table = QTableWidget(0, 2)
        self.table.setHorizontalHeaderLabels(["Original", "Translation"])
        self.table.horizontalHeader().setSectionResizeMode(QHeaderView.ResizeMode.Stretch)
        self.table.setWordWrap(True)
        self.table.verticalHeader().setVisible(False)
        rv.addWidget(self.table, 1)
        self.out_text = QPlainTextEdit()
        self.out_text.setReadOnly(True)
        self.out_text.hide()
        rv.addWidget(self.out_text, 1)
        self.report = muted("")
        rv.addWidget(self.report)
        split.addWidget(right)
        split.setSizes([400, 620])
        self.lay.addWidget(split, 1)
        self.refresh_engine()

    def refresh_engine(self):
        e = self.settings.translate_engine
        txt = f"Engine: {ENGINE_LABELS.get(e, e)} - change in Settings."
        if e == "argos":
            txt += " Language packs download on first use; no Tamil/Malayalam/Telugu/Kannada/Marathi/Gujarati/Punjabi offline models exist yet - use an online engine for those."
        self.engine_label.setText(txt)

    # ---- input --------------------------------------------------------------------
    def choose(self):
        f, _ = QFileDialog.getOpenFileName(self, "Choose a document", "", DOC_FILTER)
        if f:
            self.open_path(f)

    def open_path(self, path):
        if os.path.splitext(path)[1].lower() not in T.documents.FORMATS:
            return
        self.path = path
        self.input_tabs.setCurrentIndex(0)
        self.doc_label.setText(f"<b>{os.path.basename(path)}</b>")
        self.detected.setText("Detecting language…")

        def work(progress, cancel):
            segs, needs_ocr = sample_segments(path)
            return T.detect_segments(segs) if segs else None, needs_ocr
        self.win.tasks.start(work, on_done=self._detected)

    def _detected(self, res):
        det, needs_ocr = res
        if det is None or det.overall is None:
            self.detected.setText("Detected: scanned document - language is detected after OCR"
                                  if needs_ocr else "Detected: no text found")
            return
        extra = ""
        if det.mixed:
            extra = "  · mixed: " + ", ".join(f"{T.name(c)} {v:.0%}" for c, v in det.shares.items() if v >= 0.05)
        self.detected.setText(f"Detected: {det.overall.label}{extra}")

    def _paste_changed(self):
        text = self.paste.toPlainText()
        if len(text.strip()) >= 3:
            d = T.detect(text)
            self.detected.setText(f"Detected: {d.label}" if d else "Detected: -")

    # ---- run ------------------------------------------------------------------------
    def set_busy(self, on):
        for w in (self.go, self.input_tabs, self.src, self.tgt):
            w.setEnabled(not on)

    def start(self):
        pasted = self.input_tabs.currentIndex() == 1
        if not pasted and not self.path:
            QMessageBox.information(self, self.title, "Choose a document or paste some text first.")
            return
        if pasted and not self.paste.toPlainText().strip():
            QMessageBox.information(self, self.title, "Paste some text first.")
            return
        tgt = self.tgt.currentData()
        if tgt is None:
            return
        job = T.TranslateJob(None if pasted else self.path, tgt, self.src.currentData(),
                             self.paste.toPlainText() if pasted else None,
                             bilingual_pdf=self.bilingual.isChecked(), text_only=self.text_only.currentData(),
                             out_dir=self.settings.output_folder or None)
        engine_key = self.settings.translate_engine

        def work(progress, cancel):
            engine = T.make_engine(engine_key)
            return T.translate(job, engine, progress, cancel)
        self.run(work, on_done=self._done, busy_msg="Translating…")

    def _done(self, r: T.TranslateResult):
        self.result = r
        if r.detection and r.detection.overall:
            self.detected.setText(f"Detected: {r.detection.overall.label}")
        if r.text is not None:
            self.table.hide()
            self.out_text.show()
            self.out_text.setPlainText(r.text)
        else:
            self.out_text.hide()
            self.table.show()
            self.table.setRowCount(0)
            import re as _re
            shown = [(a, b) for a, b in r.segments if a != b or _re.search(r"[^\W\d_]", a)]
            for a, b in shown[:500]:
                i = self.table.rowCount()
                self.table.insertRow(i)
                self.table.setItem(i, 0, QTableWidgetItem(a))
                self.table.setItem(i, 1, QTableWidgetItem(b))
            self.table.resizeRowsToContents()
        files = "\n".join(r.outputs)
        self.report.setText(f"{T.name(r.source)} → {T.name(r.target)}. " + "; ".join(r.report)
                            + (f"\nSaved:\n{files}" if files else ""))
        for o in r.outputs:
            self.settings.add_recent(o, self.key)
        has = bool(r.outputs)
        self.open_btn.setEnabled(has)
        self.folder_btn.setEnabled(has)
        self.pages_btn.setEnabled(has)
        self.taskbar.progress(1.0, "Translated." + (" Saved " + os.path.basename(r.main) if r.main else ""))
        if has and r.main.lower().endswith(".pdf"):
            self.preview_pages()

    def preview_pages(self):
        """Render the translated output (PDF directly, other formats via a temp PDF)."""
        r = self.result
        if not r or not r.main:
            return
        path = r.outputs[1] if self.bilingual.isChecked() and len(r.outputs) > 1 and r.outputs[1].endswith(".pdf") else r.main
        if path.lower().endswith(".pdf"):
            FinalPreviewDialog(os.path.basename(path), open(path, "rb").read(), self.win.tasks, self).exec()
            return
        from ..core import convert as cv
        import tempfile

        def work(progress, cancel):
            with tempfile.TemporaryDirectory() as td:
                out = cv.convert(path, "pdf", td, progress=progress, cancel=cancel).output
                return open(out, "rb").read()
        self.run(work, on_done=lambda d: FinalPreviewDialog(os.path.basename(path), d, self.win.tasks, self).exec(),
                 busy_msg="Preparing preview…")
