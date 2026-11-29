"""Readability check: OCR the final PDF and compare with the source text."""
from __future__ import annotations

import difflib
import os
import re
import shutil
from dataclasses import dataclass

import numpy as np


SIMILARITY_WARN = 0.90
MIN_SOURCE_CHARS = 40   # pages with less text than this are not checked

_WIN_TESSERACT = [
    r"C:\Program Files\Tesseract-OCR\tesseract.exe",
    r"C:\Program Files (x86)\Tesseract-OCR\tesseract.exe",
    os.path.expandvars(r"%LOCALAPPDATA%\Programs\Tesseract-OCR\tesseract.exe"),
]


_custom_tesseract: str | None = None


def set_tesseract_path(path: str | None) -> None:
    global _custom_tesseract
    _custom_tesseract = path or None


def tesseract_available() -> bool:
    try:
        import pytesseract
    except Exception:
        return False
    exe = _custom_tesseract if _custom_tesseract and os.path.exists(_custom_tesseract) else None
    if exe:
        pytesseract.pytesseract.tesseract_cmd = exe
    exe = exe or shutil.which("tesseract")
    if not exe and os.name == "nt":
        exe = next((p for p in _WIN_TESSERACT if os.path.exists(p)), None)
        if exe:
            pytesseract.pytesseract.tesseract_cmd = exe
    if not exe:
        return False
    try:
        pytesseract.get_tesseract_version()
        return True
    except Exception:
        return False


def ocr(img: np.ndarray) -> str:
    import pytesseract
    from PIL import Image
    if img.dtype == bool:
        img = img.astype(np.uint8) * 255
    return pytesseract.image_to_string(Image.fromarray(img))


def normalize_words(text: str) -> list[str]:
    return re.findall(r"[a-z0-9]+", text.lower())


def similarity(a: str, b: str) -> float:
    wa, wb = normalize_words(a), normalize_words(b)
    if not wa and not wb:
        return 1.0
    return difflib.SequenceMatcher(None, wa, wb, autojunk=False).ratio()


@dataclass
class PageCheck:
    index: int
    similarity: float | None    # None = not checked (no text on page)
    note: str = ""

    @property
    def warn(self) -> bool:
        return self.similarity is not None and self.similarity < SIMILARITY_WARN
