"""PDF -> DOCX / XLSX / PPTX / TXT / images, images -> PDF, image <-> image."""
from __future__ import annotations

import io
import os
import re
import zipfile

import pymupdf
from PIL import Image

from .. import pdf_io  # noqa: F401  (registers the HEIC opener)
from .registry import IMAGES, register


# ---------------------------------------------------------------------------
# helpers
# ---------------------------------------------------------------------------
def is_scanned(doc: pymupdf.Document) -> bool:
    """True when the PDF has (almost) no text layer but has images."""
    chars = sum(len(p.get_text("text").strip()) for p in doc)
    imgs = sum(len(p.get_images()) for p in doc)
    return chars < 25 * doc.page_count and imgs > 0


def ocr_page(page: pymupdf.Page, lang: str = "eng", dpi: int = 300) -> list[str]:
    """OCR one page -> paragraphs (needs Tesseract)."""
    import pytesseract
    from ..quality import tesseract_available
    if not tesseract_available():
        raise RuntimeError("This PDF is scanned and needs OCR, but Tesseract isn't installed. "
                           "Install it from https://github.com/UB-Mannheim/tesseract/wiki")
    pix = page.get_pixmap(dpi=dpi, colorspace=pymupdf.csGRAY)
    img = Image.frombytes("L", (pix.width, pix.height), pix.samples)
    text = pytesseract.image_to_string(img, lang=lang)
    paras = [re.sub(r"\s*\n\s*", " ", p).strip() for p in re.split(r"\n\s*\n", text)]
    return [p for p in paras if p]


def _page_image(page: pymupdf.Page, dpi: int) -> Image.Image:
    pix = page.get_pixmap(dpi=dpi, alpha=False, colorspace=pymupdf.csRGB)
    return Image.frombytes("RGB", (pix.width, pix.height), pix.samples)


def _save_image(img: Image.Image, path_or_buf, fmt: str) -> None:
    pil = {"jpg": "JPEG", "png": "PNG", "tiff": "TIFF", "webp": "WEBP", "heic": "HEIF"}[fmt]
    if pil in ("JPEG", "HEIF") and img.mode not in ("RGB", "L"):
        bg = Image.new("RGB", img.size, "white")
        bg.paste(img, mask=img.convert("RGBA").split()[-1])
        img = bg
    kw = {"quality": 90} if pil in ("JPEG", "WEBP", "HEIF") else {}
    if pil == "TIFF":
        kw = {"compression": "tiff_lzw"}
    img.save(path_or_buf, pil, **kw)


# ---------------------------------------------------------------------------
# PDF -> DOCX
# ---------------------------------------------------------------------------
@register("pdf", "docx", "Good")
def pdf_to_docx(src, out, ctx):
    with pymupdf.open(src) as doc:
        scanned = is_scanned(doc)
        if scanned:
            import docx
            d = docx.Document()
            for i, page in enumerate(doc):
                ctx.check()
                if ctx.progress:
                    ctx.progress(i / doc.page_count, f"OCR page {i + 1}/{doc.page_count}")
                for para in ocr_page(page, ctx.options.ocr_lang):
                    d.add_paragraph(para)
                if i < doc.page_count - 1:
                    d.add_page_break()
            d.save(out)
            ctx.note("scanned PDF: text recognised with OCR (layout and images not kept)")
            return
    from pdf2docx import Converter
    import logging
    logging.getLogger("pdf2docx").setLevel(logging.ERROR)
    cv = Converter(src)
    try:
        cv.convert(out, multi_processing=False)
    finally:
        cv.close()
    ctx.note("text, tables and images converted; complex layouts may shift slightly")


# ---------------------------------------------------------------------------
# PDF -> XLSX (tables)
# ---------------------------------------------------------------------------
def _num(v):
    """'1,234.50' -> 1234.5 ; leave everything else as text."""
    if not isinstance(v, str):
        return v
    s = v.strip()
    if re.fullmatch(r"[-+]?\d{1,3}(,\d{3})*(\.\d+)?|[-+]?\d+(\.\d+)?", s):
        try:
            f = float(s.replace(",", ""))
            return int(f) if f.is_integer() and "." not in s else f
        except ValueError:
            return v
    return v


@register("pdf", "xlsx", "Good")
def pdf_to_xlsx(src, out, ctx):
    import openpyxl
    import pdfplumber
    from openpyxl.styles import Font
    wb = openpyxl.Workbook()
    wb.remove(wb.active)
    n_tables = 0
    with pdfplumber.open(src) as pdf:
        for pi, page in enumerate(pdf.pages):
            ctx.check()
            for ti, table in enumerate(page.extract_tables() or []):
                if not table or not any(any(c for c in row if c) for row in table):
                    continue
                ws = wb.create_sheet(f"Page {pi + 1} Table {ti + 1}"[:31])
                for row in table:
                    ws.append([_num((c or "").replace("\n", " ")) for c in row])
                for c in ws[1]:
                    c.font = Font(bold=True)
                n_tables += 1
    if n_tables == 0:
        try:                                   # camelot finds ruled tables pdfplumber misses
            import camelot
            tables = camelot.read_pdf(src, pages="all")
            for ti, t in enumerate(tables):
                ws = wb.create_sheet(f"Table {ti + 1}")
                for row in t.df.values.tolist():
                    ws.append([_num(c) for c in row])
                n_tables += 1
            if n_tables:
                ctx.note(f"{n_tables} table(s) found with camelot")
        except Exception:
            pass
    if n_tables == 0:
        ws = wb.create_sheet("Text")
        with pymupdf.open(src) as doc:
            for page in doc:
                for line in page.get_text("text").splitlines():
                    if line.strip():
                        ws.append([_num(c) for c in re.split(r"\s{2,}|\t", line.strip())])
        ctx.note("no tables found - text lines put into rows (columns split at wide gaps)")
    else:
        ctx.note(f"{n_tables} table(s) → {n_tables} sheet(s); numbers stored as numbers")
    ctx.note("formatting, images and text outside tables are not included")
    wb.save(out)


# ---------------------------------------------------------------------------
# PDF -> PPTX, TXT, images
# ---------------------------------------------------------------------------
@register("pdf", "pptx", "Approximate")
def pdf_to_pptx(src, out, ctx):
    from pptx import Presentation
    from pptx.util import Emu
    prs = Presentation()
    with pymupdf.open(src) as doc:
        r = doc[0].rect
        prs.slide_width = Emu(int(r.width * 12700))
        prs.slide_height = Emu(int(r.height * 12700))
        blank = prs.slide_layouts[6]
        for i, page in enumerate(doc):
            ctx.check()
            if ctx.progress:
                ctx.progress(i / doc.page_count, f"Slide {i + 1}/{doc.page_count}")
            slide = prs.slides.add_slide(blank)
            buf = io.BytesIO()
            _page_image(page, ctx.options.image_dpi).save(buf, "PNG", optimize=True)
            buf.seek(0)
            slide.shapes.add_picture(buf, 0, 0, prs.slide_width, prs.slide_height)
            text = page.get_text("text").strip()
            if text:
                slide.notes_slide.notes_text_frame.text = text
    prs.save(out)
    ctx.note("one slide per page, each page placed as a picture (not editable); page text is in the speaker notes")


@register("pdf", "txt", "Good")
def pdf_to_txt(src, out, ctx):
    parts = []
    with pymupdf.open(src) as doc:
        scanned = is_scanned(doc)
        for page in doc:
            ctx.check()
            parts.append("\n\n".join(ocr_page(page, ctx.options.ocr_lang)) if scanned
                         else page.get_text("text"))
    if not "".join(parts).strip():
        raise ValueError("No text found" + (" - OCR could not read any words in this image/scan"
                                            if scanned else " in this PDF"))
    with open(out, "w", encoding="utf-8") as f:
        f.write("\n\f\n".join(parts))
    ctx.note("text only (formatting, images and tables' layout are not kept)"
             + ("; scanned PDF read with OCR" if scanned else ""))


def _pdf_to_images(fmt):
    def fn(src, out, ctx):
        with pymupdf.open(src) as doc:
            if doc.page_count == 1:
                _save_image(_page_image(doc[0], ctx.options.image_dpi), out, fmt)
            else:
                stem = os.path.splitext(os.path.basename(out))[0]
                with zipfile.ZipFile(out + ".zip", "w", zipfile.ZIP_STORED) as z:
                    for i, page in enumerate(doc):
                        ctx.check()
                        if ctx.progress:
                            ctx.progress(i / doc.page_count, f"Page {i + 1}/{doc.page_count}")
                        buf = io.BytesIO()
                        _save_image(_page_image(page, ctx.options.image_dpi), buf, fmt)
                        z.writestr(f"{stem}_page{i + 1:03d}.{fmt}", buf.getvalue())
                ctx.note(f"{doc.page_count} pages → {doc.page_count} images in a ZIP")
        ctx.note(f"rendered at {ctx.options.image_dpi} DPI")
    return fn


for _f in IMAGES:
    register("pdf", _f, "Good")(_pdf_to_images(_f))


# ---------------------------------------------------------------------------
# images -> PDF, image <-> image
# ---------------------------------------------------------------------------
@register(IMAGES, "pdf", "Exact")
def image_to_pdf(src, out, ctx):
    if ctx.options.scan_images:
        from ..compressor import CompressSettings
        from ..models import open_document
        from ..pipeline import process_document
        doc = open_document(src)
        job = process_document(doc, CompressSettings(target_kb=1e6), os.path.dirname(out), ocr_check=False,
                               save_if_too_large=True)
        os.replace(job.output_path, out)
        ctx.note("photo scanned first (edges, flatten, clean-up) and compressed")
        return
    from ..pdfops import image_to_pdf_bytes
    with open(out, "wb") as f:
        f.write(image_to_pdf_bytes(src))
    ctx.note("image embedded without re-compression")


def _image_to_image(fmt):
    def fn(src, out, ctx):
        from PIL import ImageOps
        with Image.open(src) as im:
            im = ImageOps.exif_transpose(im)
            if im.mode not in ("RGB", "RGBA", "L"):
                im = im.convert("RGBA" if "A" in im.mode or im.mode == "P" else "RGB")
            if fmt in ("jpg", "heic") and im.mode == "RGBA":
                ctx.note("transparency replaced with white (format has no transparency)")
            _save_image(im, out, fmt)
        if fmt == "jpg":
            ctx.note("saved as JPEG quality 90")
    return fn


for _s in IMAGES:
    for _d in IMAGES:
        if _s != _d:
            register(_s, _d, "Good")(_image_to_image(_d))
