"""Home screen: 5 tool cards, a search box, Resume session and recent files."""
from __future__ import annotations

import os
import time

from PySide6.QtCore import Qt, Signal
from PySide6.QtWidgets import (QGridLayout, QHBoxLayout, QLabel, QLineEdit, QListWidget,
                               QListWidgetItem, QPushButton, QSizePolicy, QVBoxLayout, QWidget)

from .style import muted

TOOLS = [
    ("compress", "🗜️", "Compress PDF", "Shrink existing PDFs - text and fonts stay sharp",
     "compress shrink reduce smaller size kb mb optimize email"),
    ("pdftools", "🧩", "PDF Tools", "Merge files into one PDF, or split a PDF into parts",
     "merge combine join split extract pages separate range rotate delete reorder"),
    ("scan", "📷", "Scan & Compress", "Photos or PDFs → clean scanned book, unlimited pages",
     "scan photo camera webcam book pages document flatten shadow b&w black white ocr"),
    ("convert", "🔄", "Convert", "Any format ↔ any format: PDF, Word, Excel, PowerPoint, images",
     "convert word docx excel xlsx powerpoint pptx jpg png image csv html markdown txt odt rtf"),
    ("translate", "🌐", "Translate", "Translate documents, keeping the layout - Hindi, Tamil and more",
     "translate language hindi tamil malayalam telugu kannada bengali marathi gujarati punjabi urdu english"),
]


class HomeScreen(QWidget):
    open_tool = Signal(str)
    resume = Signal()
    open_recent = Signal(str, str)      # path, tool
    settings = Signal()

    def __init__(self):
        super().__init__()
        outer = QVBoxLayout(self)
        outer.setContentsMargins(40, 28, 40, 24)
        top = QHBoxLayout()
        title = QLabel("<span style='font-size:28px; font-weight:700; color:#1B2333'>ScanPress</span>"
                       "<span style='font-size:15px; color:#6B7385'>  ·  every PDF tool in one place</span>")
        top.addWidget(title, 1)
        sb = QPushButton("⚙ Settings")
        sb.clicked.connect(self.settings.emit)
        top.addWidget(sb)
        outer.addLayout(top)
        self.search = QLineEdit()
        self.search.setObjectName("Search")
        self.search.setPlaceholderText("What do you want to do?   e.g. “merge”, “Word to PDF”, “Hindi”")
        self.search.textChanged.connect(self._filter)
        self.search.returnPressed.connect(self._enter)
        outer.addSpacing(10)
        outer.addWidget(self.search)
        outer.addSpacing(14)

        self.grid = QGridLayout()
        self.grid.setSpacing(16)
        self.cards: dict[str, QPushButton] = {}
        for key, icon, name, desc, _ in TOOLS:
            b = QPushButton(f"{icon}  {name}\n{desc}".replace("&", "&&"))
            b.setObjectName("ToolCard")
            b.setCursor(Qt.CursorShape.PointingHandCursor)
            b.setMinimumHeight(96)
            b.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Fixed)
            b.setStyleSheet("QPushButton#ToolCard { font-size: 14px; }")
            b.setAccessibleName(name)
            b.clicked.connect(lambda _=False, k=key: self.open_tool.emit(k))
            self.cards[key] = b
        self._layout_cards(list(self.cards))
        outer.addLayout(self.grid)
        self.no_match = muted("No tool matches - try “compress”, “merge”, “convert” or “translate”.")
        self.no_match.hide()
        outer.addWidget(self.no_match)

        outer.addSpacing(18)
        row = QHBoxLayout()
        row.addWidget(QLabel("<b>Recent files</b>"), 1)
        self.resume_btn = QPushButton("⟲ Resume session")
        self.resume_btn.setToolTip("Continue your last Scan & Compress book")
        self.resume_btn.clicked.connect(self.resume.emit)
        row.addWidget(self.resume_btn)
        outer.addLayout(row)
        self.recent = QListWidget()
        self.recent.itemActivated.connect(self._open_recent)
        self.recent.itemDoubleClicked.connect(self._open_recent)
        outer.addWidget(self.recent, 1)

    def _layout_cards(self, keys: list[str]) -> None:
        for b in self.cards.values():
            self.grid.removeWidget(b)
            b.hide()
        cols = 3 if len(keys) > 2 else max(1, len(keys))
        for i, k in enumerate(keys):
            self.grid.addWidget(self.cards[k], i // cols, i % cols)
            self.cards[k].show()

    def matches(self, text: str) -> list[str]:
        words = [w for w in text.lower().replace("→", " ").split() if w not in ("to", "a", "the", "my", "i", "want")]
        if not words:
            return [t[0] for t in TOOLS]
        out = []
        for key, _, name, desc, kw in TOOLS:
            hay = f"{name} {desc} {kw}".lower()
            if all(any(w in tok or tok.startswith(w) for tok in hay.split()) for w in words):
                out.append(key)
        return out

    def _filter(self, text: str) -> None:
        keys = self.matches(text)
        self._layout_cards(keys)
        self.no_match.setVisible(not keys)

    def _enter(self) -> None:
        keys = self.matches(self.search.text())
        if len(keys) >= 1:
            self.open_tool.emit(keys[0])

    def set_recent(self, recent: list[dict], has_session: bool) -> None:
        self.recent.clear()
        names = {t[0]: t[2] for t in TOOLS}
        for r in recent:
            p = r.get("path", "")
            if not p or not os.path.exists(p):
                continue
            when = time.strftime("%d %b %H:%M", time.localtime(r.get("time", 0)))
            it = QListWidgetItem(f"{os.path.basename(p)}     —  {names.get(r.get('tool'), '')}  ·  {when}")
            it.setToolTip(p)
            it.setData(Qt.ItemDataRole.UserRole, (p, r.get("tool", "")))
            self.recent.addItem(it)
        if self.recent.count() == 0:
            it = QListWidgetItem("Files you create will appear here.")
            it.setFlags(Qt.ItemFlag.NoItemFlags)
            self.recent.addItem(it)
        self.resume_btn.setEnabled(has_session)

    def _open_recent(self, item) -> None:
        data = item.data(Qt.ItemDataRole.UserRole)
        if data:
            self.open_recent.emit(*data)
