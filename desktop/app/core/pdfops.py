"""Merge and split PDFs with PyMuPDF. Pages are copied, never rasterised,
so text, fonts and links stay intact."""
from __future__ import annotations

import io
import os
import re
import zipfile
from dataclasses import dataclass
from typing import Callable

import pymupdf
from PIL import Image, ImageOps

from .compressor import Cancelled
from .pdf_io import IMAGE_EXTS, is_pdf

Progress = Callable[[float, str], None]


class RangeError(ValueError):
    """Invalid page-range text; the message is meant for the user."""


# --------------------------------------------------------------------------
# Sources
# --------------------------------------------------------------------------
def image_to_pdf_bytes(path: str, dpi_fallback: float = 150.0) -> bytes:
    """One image -> a one-page PDF (lossless where possible, upright).

    The page size follows the image's DPI metadata; photos without it are
    sized so the long side is A4 (11.69 in), like a scanned page."""
    with Image.open(path) as raw:
        orientation = raw.getexif().get(0x0112, 1)
        fmt = raw.format
        im = ImageOps.exif_transpose(raw)
        dpi = (raw.info.get("dpi") or (0, 0))[0] or 0
        if im.mode not in ("RGB", "L", "1"):
            im = im.convert("RGB")
        w, h = im.size
        if not dpi or dpi < 30:
            dpi = max(w, h) / 11.69 if max(w, h) > 11.69 * 72 else dpi_fallback
        if fmt == "JPEG" and orientation in (0, 1) and im.mode in ("RGB", "L"):
            with open(path, "rb") as f:          # keep the original JPEG bytes
                stream = f.read()
        else:                                   # lossless: never JPEG twice
            buf = io.BytesIO()
            im.save(buf, "PNG")
            stream = buf.getvalue()
    doc = pymupdf.open()
    page = doc.new_page(width=w / dpi * 72, height=h / dpi * 72)
    page.insert_image(page.rect, stream=stream)
    data = doc.tobytes(deflate=True)
    doc.close()
    return data


def open_any(path: str) -> pymupdf.Document:
    """Open a PDF, or an image as a one-page PDF."""
    if is_pdf(path):
        doc = pymupdf.open(path)
        if doc.needs_pass:
            raise ValueError(f"{os.path.basename(path)} is password protected")
        return doc
    if os.path.splitext(path)[1].lower() in IMAGE_EXTS:
        return pymupdf.open(stream=image_to_pdf_bytes(path), filetype="pdf")
    raise ValueError(f"Not a PDF or image: {os.path.basename(path)}")


def page_count(path: str) -> int:
    with open_any(path) as d:
        return d.page_count


def thumbnail(path: str, index: int, max_side: int = 200):
    """RGB numpy thumbnail of one page."""
    import numpy as np
    with open_any(path) as d:
        p = d[index]
        z = max_side / max(p.rect.width, p.rect.height)
        pix = p.get_pixmap(matrix=pymupdf.Matrix(z, z), alpha=False, colorspace=pymupdf.csRGB)
        return np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, 3).copy()


# --------------------------------------------------------------------------
# Merge
# --------------------------------------------------------------------------
@dataclass
class PageRef:
    """One page of the merged output."""
    source: str          # file path
    index: int           # page index in that file
    rotation: int = 0    # extra clockwise rotation in degrees (0/90/180/270)


def merge(pages: list[PageRef], out_path: str | None = None, progress: Progress | None = None,
          cancel: Callable[[], bool] | None = None) -> bytes:
    """Copy the pages, in this order, into one PDF.

    Consecutive pages from the same file are copied as one range so links
    between them keep working."""
    if not pages:
        raise ValueError("Nothing to merge")
    out = pymupdf.open()
    opened: dict[str, pymupdf.Document] = {}
    try:
        i = 0
        while i < len(pages):
            if cancel and cancel():
                raise Cancelled()
            ref = pages[i]
            j = i
            while (j + 1 < len(pages) and pages[j + 1].source == ref.source
                   and pages[j + 1].index == pages[j].index + 1):
                j += 1
            if progress:
                progress(i / len(pages), f"Adding {os.path.basename(ref.source)}")
            src = opened.get(ref.source) or opened.setdefault(ref.source, open_any(ref.source))
            start = out.page_count
            out.insert_pdf(src, from_page=ref.index, to_page=pages[j].index, links=True, annots=True)
            for k in range(i, j + 1):
                extra = pages[k].rotation % 360
                if extra:
                    p = out[start + (k - i)]
                    p.set_rotation((p.rotation + extra) % 360)
            i = j + 1
        if progress:
            progress(1.0, "Saving")
        out.set_metadata({})
        data = out.tobytes(garbage=3, deflate=True)
    finally:
        out.close()
        for d in opened.values():
            d.close()
    if out_path:
        with open(out_path, "wb") as f:
            f.write(data)
    return data


# --------------------------------------------------------------------------
# Split
# --------------------------------------------------------------------------
def parse_ranges(text: str, n_pages: int) -> list[list[int]]:
    """'1-3, 5, 8-10' -> [[0,1,2],[4],[7,8,9]] (0-based). Raises RangeError
    with a readable message for anything invalid."""
    text = (text or "").strip()
    if not text:
        raise RangeError("Enter page ranges, for example: 1-3, 5, 8-10")
    out = []
    for part in re.split(r"[,;]", text):
        part = part.strip()
        if not part:
            continue
        m = re.fullmatch(r"(\d+)\s*(?:[-–]\s*(\d+|end))?", part, re.I)
        if not m:
            raise RangeError(f"'{part}' is not a page or range (use e.g. 4 or 2-7)")
        a = int(m.group(1))
        b = n_pages if (m.group(2) or "").lower() == "end" else int(m.group(2) or a)
        if a < 1 or b < 1:
            raise RangeError(f"'{part}': pages start at 1")
        if a > n_pages or b > n_pages:
            raise RangeError(f"'{part}': this PDF only has {n_pages} page(s)")
        if b < a:
            raise RangeError(f"'{part}': the range goes backwards (did you mean {b}-{a}?)")
        out.append(list(range(a - 1, b)))
    if not out:
        raise RangeError("Enter page ranges, for example: 1-3, 5, 8-10")
    return out


def _range_label(pages: list[int]) -> str:
    return f"{pages[0] + 1}" if len(pages) == 1 else f"{pages[0] + 1}-{pages[-1] + 1}"


def extract(src: pymupdf.Document, pages: list[int]) -> bytes:
    """New PDF with these pages (in this order), links kept."""
    out = pymupdf.open()
    i = 0
    while i < len(pages):
        j = i
        while j + 1 < len(pages) and pages[j + 1] == pages[j] + 1:
            j += 1
        out.insert_pdf(src, from_page=pages[i], to_page=pages[j], links=True, annots=True)
        i = j + 1
    data = out.tobytes(garbage=3, deflate=True)
    out.close()
    return data


def split(path: str, mode: str, out_dir: str, ranges: str = "", every: int = 1,
          picked: list[int] | None = None, progress: Progress | None = None,
          cancel: Callable[[], bool] | None = None) -> list[str]:
    """Split a PDF. mode: 'pages' (every page), 'ranges', 'every' (N pages),
    'pick' (the picked 0-based pages into one PDF). Returns written files."""
    stem = os.path.splitext(os.path.basename(path))[0]
    os.makedirs(out_dir, exist_ok=True)
    with open_any(path) as src:
        n = src.page_count
        if mode == "pages":
            groups = [[i] for i in range(n)]
        elif mode == "ranges":
            groups = parse_ranges(ranges, n)
        elif mode == "every":
            if every < 1:
                raise RangeError("'Every N pages' needs N of at least 1")
            groups = [list(range(i, min(i + every, n))) for i in range(0, n, every)]
        elif mode == "pick":
            if not picked:
                raise RangeError("Click the pages you want to extract first")
            groups = [sorted(set(picked))]
        else:
            raise ValueError(mode)
        files = []
        for k, g in enumerate(groups):
            if cancel and cancel():
                raise Cancelled()
            if progress:
                progress(k / len(groups), f"Writing part {k + 1}/{len(groups)}")
            name = (f"{stem}_extracted.pdf" if mode == "pick"
                    else f"{stem}_p{_range_label(g)}.pdf")
            fp = os.path.join(out_dir, name)
            with open(fp, "wb") as f:
                f.write(extract(src, g))
            files.append(fp)
    if progress:
        progress(1.0, "Done")
    return files


def package(files: list[str], out_dir: str, name: str) -> str:
    """A single file is returned as is; several are zipped into name.zip
    (the individual files are removed after zipping)."""
    if len(files) == 1:
        return files[0]
    zp = os.path.join(out_dir, name if name.endswith(".zip") else name + ".zip")
    with zipfile.ZipFile(zp, "w", zipfile.ZIP_DEFLATED) as z:
        for f in files:
            z.write(f, os.path.basename(f))
    for f in files:
        os.remove(f)
    return zp
