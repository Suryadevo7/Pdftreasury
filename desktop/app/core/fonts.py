"""Bundled Noto fonts (OFL) for writing any script into PDFs."""
from __future__ import annotations

import os
import sys
import unicodedata

import pymupdf


def font_dir() -> str:
    base = getattr(sys, "_MEIPASS", None) or os.path.join(os.path.dirname(__file__), "..", "..")
    return os.path.abspath(os.path.join(base, "assets", "fonts"))


# script -> (css family, regular file, bold file or None)
FAMILIES = {
    "latin": ("NotoSans", "NotoSans-Regular.ttf", "NotoSans-Bold.ttf"),
    "devanagari": ("NotoDeva", "NotoSansDevanagari-Regular.ttf", "NotoSansDevanagari-Bold.ttf"),
    "tamil": ("NotoTamil", "NotoSansTamil-Regular.ttf", None),
    "malayalam": ("NotoMlym", "NotoSansMalayalam-Regular.ttf", None),
    "telugu": ("NotoTelu", "NotoSansTelugu-Regular.ttf", None),
    "kannada": ("NotoKnda", "NotoSansKannada-Regular.ttf", None),
    "bengali": ("NotoBeng", "NotoSansBengali-Regular.ttf", None),
    "gujarati": ("NotoGujr", "NotoSansGujarati-Regular.ttf", None),
    "gurmukhi": ("NotoGuru", "NotoSansGurmukhi-Regular.ttf", None),
    "arabic": ("NotoArab", "NotoNaskhArabic-Regular.ttf", "NotoNaskhArabic-Bold.ttf"),
    "cjk": ("NotoCJK", "NotoSansCJK-Regular.ttc", None),
}

_RANGES = [
    (0x0900, 0x097F, "devanagari"), (0x0980, 0x09FF, "bengali"), (0x0A00, 0x0A7F, "gurmukhi"),
    (0x0A80, 0x0AFF, "gujarati"), (0x0B80, 0x0BFF, "tamil"), (0x0C00, 0x0C7F, "telugu"),
    (0x0C80, 0x0CFF, "kannada"), (0x0D00, 0x0D7F, "malayalam"), (0x0600, 0x06FF, "arabic"),
    (0x0750, 0x077F, "arabic"), (0xFB50, 0xFDFF, "arabic"), (0xFE70, 0xFEFF, "arabic"),
    (0x3040, 0x30FF, "cjk"), (0x3400, 0x9FFF, "cjk"), (0xAC00, 0xD7AF, "cjk"), (0xF900, 0xFAFF, "cjk"),
]
RTL_SCRIPTS = {"arabic"}


def script_of(text: str) -> str:
    """Dominant non-Latin script of a text (or 'latin')."""
    counts: dict[str, int] = {}
    for ch in text:
        o = ord(ch)
        for lo, hi, name in _RANGES:
            if lo <= o <= hi:
                counts[name] = counts.get(name, 0) + 1
                break
    return max(counts, key=counts.get) if counts else "latin"


def is_rtl(text: str) -> bool:
    if script_of(text) in RTL_SCRIPTS:
        return True
    return any(unicodedata.bidirectional(c) in ("R", "AL") for c in text[:40])


def available() -> bool:
    return os.path.exists(os.path.join(font_dir(), FAMILIES["devanagari"][1]))


def css() -> str:
    """@font-face rules for every bundled family."""
    rules = []
    for fam, reg, bold in FAMILIES.values():
        rules.append(f"@font-face {{font-family: {fam}; src: url({reg});}}")
        if bold:
            rules.append(f"@font-face {{font-family: {fam}; src: url({bold}); font-weight: bold;}}")
    return "\n".join(rules)


def family_for(text: str) -> str:
    fam = FAMILIES[script_of(text)][0]
    return fam if fam == "NotoSans" else f"{fam}, NotoSans"


_archive = None


def archive() -> pymupdf.Archive | None:
    global _archive
    if _archive is None and available():
        _archive = pymupdf.Archive(font_dir())
    return _archive
