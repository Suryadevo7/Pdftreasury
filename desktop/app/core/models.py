"""Documents and pages as the app sees them (GUI-independent)."""
from __future__ import annotations

import itertools
import os
import threading
from dataclasses import dataclass, field

import numpy as np

from . import pdf_io
from .scanner import (BASE_DPI, ScanMode, ScanResult, detect_document_corners,
                      photo_to_page, resize_max, rotate90, scan_page)

_ids = itertools.count(1)


@dataclass
class PageItem:
    """One page of an input document.

    The raw 300-DPI image is always re-derived from the *source file*
    (PDF render or original photo), never from a previously compressed
    image, so nothing is ever re-compressed twice.
    """
    source_path: str
    kind: str                      # "pdf" or "image"
    index: int = 0                 # page index for PDFs
    mode: ScanMode = ScanMode.BW
    rotation: int = 0              # clockwise quarter turns, applied after scan
    corners: np.ndarray | None = None   # photo document corners (full-res px)
    corners_found: bool = False
    id: int = field(default_factory=lambda: next(_ids))
    _scan: ScanResult | None = field(default=None, repr=False)
    _scan_key: tuple | None = field(default=None, repr=False)
    _lock: threading.Lock = field(default_factory=threading.Lock, repr=False)

    # ---- raw image -----------------------------------------------------
    def raw(self) -> tuple[np.ndarray, float, tuple[float, float]]:
        """(raw RGB page image, dpi, (page_w_pt, page_h_pt)) before rotation."""
        if self.kind == "pdf":
            return pdf_io.render_pdf_page(self.source_path, self.index, BASE_DPI)
        photo = pdf_io.load_image(self.source_path)
        img, dpi = photo_to_page(photo, self.corners)
        h, w = img.shape[:2]
        return img, dpi, pdf_io.photo_page_size_pt(w, h, dpi)

    def original_photo(self) -> np.ndarray:
        return pdf_io.load_image(self.source_path)

    def auto_detect_corners(self) -> None:
        if self.kind != "image":
            return
        self.corners, self.corners_found = detect_document_corners(self.original_photo())

    def source_text(self) -> str:
        if self.kind == "pdf":
            return pdf_io.pdf_page_text(self.source_path, self.index)
        return ""

    # ---- scanning ------------------------------------------------------
    def _key(self) -> tuple:
        c = None if self.corners is None else tuple(np.round(self.corners, 1).ravel())
        return (self.mode, c)

    def scan(self) -> ScanResult:
        """Scanned page (cached; invalidated when mode/corners change)."""
        with self._lock:
            key = self._key()
            if self._scan is None or self._scan_key != key:
                img, dpi, _ = self.raw()
                self._scan = scan_page(img, self.mode, dpi)
                self._scan_key = key
            return self._scan

    def is_scanned(self) -> bool:
        return self._scan is not None and self._scan_key == self._key()

    def page_size_pt(self) -> tuple[float, float]:
        """Physical page size *after* rotation."""
        if self.kind == "pdf":
            import pymupdf
            with pymupdf.open(self.source_path) as d:
                r = d[self.index].rect
                w, h = r.width, r.height
        else:
            s = self.scan()
            h_px, w_px = s.base.shape[:2]
            w, h = w_px / s.dpi * 72, h_px / s.dpi * 72
        return (h, w) if self.rotation % 2 else (w, h)

    def final_image(self, dpi: float | None = None) -> tuple[np.ndarray, float]:
        """Scanned page rendered at `dpi` (<= base) with rotation applied."""
        s = self.scan()
        d = s.dpi if dpi is None else min(dpi, s.dpi)
        return rotate90(s.render(d), self.rotation), d

    def thumbnail(self, max_side: int = 220) -> np.ndarray:
        if self.kind == "pdf":
            t = pdf_io.thumbnail_pdf_page(self.source_path, self.index, max_side)
        else:
            photo = self.original_photo()
            img, _ = photo_to_page(resize_max(photo, 1600)[0],
                                   None if self.corners is None else
                                   self.corners * (min(1.0, 1600 / max(photo.shape[:2]))))
            t, _ = resize_max(img, max_side)
        return rotate90(t, self.rotation)

    def invalidate(self) -> None:
        self._scan = None
        self._scan_key = None


@dataclass
class Document:
    path: str
    pages: list[PageItem] = field(default_factory=list)
    id: int = field(default_factory=lambda: next(_ids))

    @property
    def name(self) -> str:
        return os.path.basename(self.path)

    @property
    def stem(self) -> str:
        return os.path.splitext(self.name)[0]

    def original_size(self) -> int:
        try:
            return os.path.getsize(self.path)
        except OSError:
            return 0

    def output_path(self, folder: str | None) -> str:
        folder = folder or os.path.dirname(os.path.abspath(self.path))
        return os.path.join(folder, f"{self.stem}_scanned.pdf")


def open_document(path: str, default_mode: ScanMode = ScanMode.BW,
                  detect_corners: bool = True) -> Document:
    """Create a Document from a PDF or an image file."""
    if not pdf_io.is_supported(path):
        raise ValueError(f"Unsupported file type: {path}")
    doc = Document(path=path)
    if pdf_io.is_pdf(path):
        n = pdf_io.pdf_page_count(path)
        doc.pages = [PageItem(path, "pdf", i, default_mode) for i in range(n)]
    else:
        p = PageItem(path, "image", 0, default_mode)
        if detect_corners:
            p.auto_detect_corners()
        doc.pages = [p]
    return doc
