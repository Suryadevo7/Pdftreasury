"""Source-language detection with lingua, per paragraph for mixed documents."""
from __future__ import annotations

import threading
from collections import defaultdict
from dataclasses import dataclass

from .. import fonts
from .languages import BY_CODE, LANGS

_detector = None
_lock = threading.Lock()
# scripts used by exactly one of our languages decide the language on their own
_SCRIPT_LANG = {"tamil": "ta", "malayalam": "ml", "telugu": "te", "kannada": "kn",
                "gujarati": "gu", "gurmukhi": "pa"}


def _get():
    global _detector
    with _lock:
        if _detector is None:
            from lingua import Language, LanguageDetectorBuilder
            langs = [getattr(Language, l.lingua) for l in LANGS if l.lingua and hasattr(Language, l.lingua)]
            _detector = LanguageDetectorBuilder.from_languages(*langs).build()
        return _detector


@dataclass
class Detection:
    code: str
    confidence: float       # 0..1

    @property
    def label(self) -> str:
        return f"{BY_CODE[self.code].name if self.code in BY_CODE else self.code} ({self.confidence:.0%})"


def detect(text: str) -> Detection | None:
    text = (text or "").strip()
    if len(text) < 2:
        return None
    script = fonts.script_of(text)
    if script in _SCRIPT_LANG:
        return Detection(_SCRIPT_LANG[script], 0.99)
    values = _get().compute_language_confidence_values(text[:2000])
    if not values:
        return None
    top = values[0]
    code = top.language.iso_code_639_1.name.lower()
    if code not in BY_CODE:
        return None
    return Detection(code, float(top.value))


@dataclass
class DocumentDetection:
    overall: Detection | None
    per_segment: list[Detection | None]
    shares: dict[str, float]        # language -> share of characters

    @property
    def mixed(self) -> bool:
        return sum(1 for v in self.shares.values() if v >= 0.15) > 1


MIN_RELIABLE = 20     # letters needed before a paragraph's own detection is trusted


def _letters(s: str) -> int:
    return sum(1 for ch in s if ch.isalpha())


def detect_segments(segments: list[str]) -> DocumentDetection:
    """Detect each paragraph; overall = language with most characters.

    Short pieces ("Item", "Product 1") are too short to judge on their own;
    they don't vote and simply follow the document language."""
    per: list[Detection | None] = []
    chars: dict[str, float] = defaultdict(float)
    conf: dict[str, float] = defaultdict(float)
    long_ = [s for s in segments if _letters(s) >= MIN_RELIABLE]
    voters = set(map(id, long_)) if long_ else set(map(id, segments))
    for s in segments:
        d = detect(s) if _letters(s) >= 2 else None
        reliable = d is not None and _letters(s) >= MIN_RELIABLE and d.confidence >= 0.6
        per.append(d if reliable else None)
        if d and id(s) in voters:
            n = _letters(s)
            chars[d.code] += n
            conf[d.code] += n * d.confidence
    if not chars:
        return DocumentDetection(None, per, {})
    total = sum(chars.values())
    best = max(chars, key=chars.get)
    overall = Detection(best, conf[best] / chars[best])
    shares = {k: v / total for k, v in sorted(chars.items(), key=lambda kv: -kv[1])}
    return DocumentDetection(overall, per, shares)
