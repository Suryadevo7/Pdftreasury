"""Converter registry: every direct (from -> to) converter with a quality
label; pairs without a direct converter are chained through intermediates."""
from __future__ import annotations

import os
import shutil
import tempfile
from collections import deque
from dataclasses import dataclass, field
from typing import Callable

# key: (label, extensions)
FORMATS: dict[str, tuple[str, tuple[str, ...]]] = {
    "pdf": ("PDF", (".pdf",)),
    "docx": ("Word (DOCX)", (".docx",)),
    "doc": ("Word 97 (DOC)", (".doc",)),
    "odt": ("OpenDocument Text (ODT)", (".odt",)),
    "rtf": ("Rich Text (RTF)", (".rtf",)),
    "txt": ("Plain text (TXT)", (".txt",)),
    "md": ("Markdown (MD)", (".md", ".markdown")),
    "html": ("Web page (HTML)", (".html", ".htm")),
    "xlsx": ("Excel (XLSX)", (".xlsx",)),
    "xls": ("Excel 97 (XLS)", (".xls",)),
    "ods": ("OpenDocument Sheet (ODS)", (".ods",)),
    "csv": ("CSV", (".csv",)),
    "pptx": ("PowerPoint (PPTX)", (".pptx",)),
    "ppt": ("PowerPoint 97 (PPT)", (".ppt",)),
    "odp": ("OpenDocument Slides (ODP)", (".odp",)),
    "jpg": ("JPEG image", (".jpg", ".jpeg")),
    "png": ("PNG image", (".png",)),
    "tiff": ("TIFF image", (".tif", ".tiff")),
    "webp": ("WebP image", (".webp",)),
    "heic": ("HEIC image", (".heic", ".heif")),
}
IMAGES = ("jpg", "png", "tiff", "webp", "heic")

QUALITY_RANK = {"Exact": 0, "Good": 1, "Approximate": 2}


def detect(path: str) -> str | None:
    ext = os.path.splitext(path)[1].lower()
    for key, (_, exts) in FORMATS.items():
        if ext in exts:
            return key
    return None


def ext_of(fmt: str) -> str:
    return FORMATS[fmt][1][0]


@dataclass
class Options:
    """User options shared by all converters."""
    image_dpi: int = 150                 # PDF -> images, PDF -> PPTX
    scan_images: bool = False            # images -> PDF through the Scan step
    ocr_lang: str = "eng"                # Tesseract language for scanned PDFs
    landscape: str = "auto"              # XLSX -> DOCX: auto | yes | no
    compress_pdf: bool = False           # compress PDF results


@dataclass
class Context:
    options: Options
    report: list[str] = field(default_factory=list)
    progress: Callable[[float, str], None] | None = None
    cancel: Callable[[], bool] | None = None

    def note(self, msg: str) -> None:
        if msg not in self.report:
            self.report.append(msg)

    def check(self) -> None:
        from ..compressor import Cancelled
        if self.cancel and self.cancel():
            raise Cancelled()


@dataclass
class Converter:
    src: str
    dst: str
    quality: str
    fn: Callable[[str, str, Context], None]    # fn(in_path, out_path, ctx)
    engine: str = "python"                     # "python" | "libreoffice"
    available: Callable[[], bool] = lambda: True


_REG: dict[tuple[str, str], Converter] = {}


def register(src, dst, quality, engine="python", available=None):
    def deco(fn):
        for s in (src if isinstance(src, (tuple, list)) else (src,)):
            for d in (dst if isinstance(dst, (tuple, list)) else (dst,)):
                if s == d:
                    continue
                c = Converter(s, d, quality, fn, engine, available or (lambda: True))
                old = _REG.get((s, d))
                # keep the better quality; prefer pure-Python on ties (no external app)
                if old is None or (QUALITY_RANK[quality], engine != "python") < \
                        (QUALITY_RANK[old.quality], old.engine != "python"):
                    _REG[(s, d)] = c
        return fn
    return deco


def _edges() -> dict[str, list[Converter]]:
    g: dict[str, list[Converter]] = {}
    for c in _REG.values():
        if c.available():
            g.setdefault(c.src, []).append(c)
    return g


@dataclass
class Route:
    src: str
    dst: str
    steps: list[Converter]

    @property
    def quality(self) -> str:
        return max((s.quality for s in self.steps), key=QUALITY_RANK.get)

    @property
    def label(self) -> str:
        via = ""
        if len(self.steps) > 1:
            via = " via " + " → ".join(s.dst.upper() for s in self.steps[:-1])
        return f"{FORMATS[self.dst][0]}  —  {self.quality}{via}"

    @property
    def needs_libreoffice(self) -> bool:
        return any(s.engine == "libreoffice" for s in self.steps)


def routes_from(src: str) -> dict[str, Route]:
    """Best available route to every reachable format.

    A direct converter always wins; only pairs without one are chained, and
    among chains the one with the least quality loss (then fewest steps)."""
    g = _edges()
    best: dict[str, tuple[tuple[int, int, int], list[Converter]]] = {src: ((0, 0, 0), [])}
    queue = deque([src])
    while queue:
        node = queue.popleft()
        (_, q0, n0), path = best[node]
        for c in g.get(node, []):
            if c.dst == src:
                continue
            cost = (min(n0 + 1, 2), max(q0, QUALITY_RANK[c.quality]), n0 + 1)
            if c.dst not in best or cost < best[c.dst][0]:
                best[c.dst] = (cost, path + [c])
                queue.append(c.dst)
    return {d: Route(src, d, p) for d, (_, p) in best.items() if d != src and len(p) <= 3}


def targets_for(path_or_fmt: str) -> list[Route]:
    src = path_or_fmt if path_or_fmt in FORMATS else detect(path_or_fmt)
    if not src:
        return []
    routes = routes_from(src)
    order = list(FORMATS)
    return sorted(routes.values(), key=lambda r: order.index(r.dst))


@dataclass
class Result:
    output: str
    route: Route
    report: list[str]


def output_path(src: str, dst_fmt: str, out_dir: str | None, multi: bool = False) -> str:
    stem = os.path.splitext(os.path.basename(src))[0]
    out_dir = out_dir or os.path.dirname(os.path.abspath(src))
    ext = ".zip" if multi else ext_of(dst_fmt)
    p = os.path.join(out_dir, stem + ext)
    if os.path.abspath(p) == os.path.abspath(src) or os.path.exists(p):
        k = 1
        while True:
            p = os.path.join(out_dir, f"{stem}_converted{'' if k == 1 else k}{ext}")
            if not os.path.exists(p):
                break
            k += 1
    return p


def convert(path: str, dst: str, out_dir: str | None = None, options: Options | None = None,
            progress=None, cancel=None) -> Result:
    """Convert one file. Multi-file outputs (e.g. one image per page) are zipped."""
    src = detect(path)
    if not src:
        raise ValueError(f"Unsupported file type: {os.path.basename(path)}")
    route = routes_from(src).get(dst)
    if route is None:
        from . import office
        if not office.available():
            raise ValueError(f"{src.upper()} → {dst.upper()} needs LibreOffice, which isn't installed. "
                             f"Install it from {office.INSTALL_URL}")
        raise ValueError(f"No way to convert {src.upper()} to {dst.upper()}")
    ctx = Context(options or Options(), progress=progress, cancel=cancel)
    os.makedirs(out_dir or os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="scanpress_conv_") as td:
        cur = path
        for i, step in enumerate(route.steps):
            ctx.check()
            if progress:
                progress(i / len(route.steps), f"{step.src.upper()} → {step.dst.upper()}")
            nxt = os.path.join(td, f"step{i}{ext_of(step.dst)}")
            step.fn(cur, nxt, ctx)
            if os.path.exists(nxt + ".zip"):          # converter produced several files
                nxt = nxt + ".zip"
            cur = nxt
        if dst == "pdf" and ctx.options.compress_pdf:
            from ..pdfcompress import compress_pdf
            r = compress_pdf(cur, dpi=150, quality=65)
            with open(cur, "wb") as f:
                f.write(r.data)
            ctx.note(f"PDF compressed: {r.original_size // 1024} KB → {r.size // 1024} KB")
        out = output_path(path, dst, out_dir, multi=cur.endswith(".zip") and dst != "zip")
        shutil.move(cur, out)
    if progress:
        progress(1.0, "Done")
    if not ctx.report:
        ctx.note("everything converted")
    return Result(out, route, ctx.report)
