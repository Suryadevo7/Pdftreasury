"""Document-aware translation that keeps the layout and the file format.

Every format follows the same two passes: collect the text segments, then
translate them all at once (deduplicated, cached, batched, per detected
language) and write each translation back into its original place."""
from __future__ import annotations

import html
import os
import re
from dataclasses import dataclass, field
from typing import Callable

import pymupdf

from .. import fonts
from ..compressor import Cancelled
from .detect import DocumentDetection, detect_segments
from .engines import Engine
from .languages import BY_CODE, RTL, name

Progress = Callable[[float, str], None]
FORMATS = {".pdf": "pdf", ".docx": "docx", ".xlsx": "xlsx", ".pptx": "pptx", ".txt": "txt", ".md": "txt"}


@dataclass
class TranslateJob:
    path: str | None             # None for pasted text
    target: str                  # target language code
    source: str | None = None    # None = auto-detect
    text: str | None = None      # pasted text
    bilingual_pdf: bool = False
    text_only: str | None = None  # None | "txt" | "docx"
    out_dir: str | None = None


@dataclass
class TranslateResult:
    outputs: list[str]
    detection: DocumentDetection | None
    source: str
    target: str
    segments: list[tuple[str, str]] = field(default_factory=list)   # (original, translation)
    report: list[str] = field(default_factory=list)
    text: str | None = None      # for pasted text

    @property
    def main(self) -> str | None:
        return self.outputs[0] if self.outputs else None


class _Ctx:
    def __init__(self, engine: Engine, job: TranslateJob, progress, cancel):
        self.engine, self.job, self.progress, self.cancel = engine, job, progress, cancel
        self.report: list[str] = []
        self.detection: DocumentDetection | None = None
        self.source = job.source or "en"
        self.pairs: list[tuple[str, str]] = []

    def check(self):
        if self.cancel and self.cancel():
            raise Cancelled()

    def note(self, m):
        if m not in self.report:
            self.report.append(m)

    def translate_all(self, segments: list[str], lo=0.1, hi=0.9) -> list[str]:
        """Detect (per segment for mixed documents) and translate."""
        self.check()
        tgt = self.job.target
        if self.job.source:
            groups = {self.job.source: list(range(len(segments)))}
            self.source = self.job.source
        else:
            if self.progress:
                self.progress(lo, "Detecting the language")
            self.detection = detect_segments(segments)
            if self.detection.overall is None:
                raise ValueError("No translatable text found (if this is a scan, install Tesseract for OCR)")
            self.source = self.detection.overall.code
            groups: dict[str, list[int]] = {}
            for i, d in enumerate(self.detection.per_segment):
                code = d.code if (d and d.confidence >= 0.5 and self.detection.mixed) else self.source
                groups.setdefault(code, []).append(i)
        out = list(segments)
        for k, (src, idx) in enumerate(groups.items()):
            if src == tgt:
                continue
            if not self.engine.supports(src, tgt):
                if len(groups) > 1:
                    self.note(f"{name(src)} parts left untranslated: {self.engine.missing_reason(src, tgt)}")
                    continue
                raise RuntimeError(self.engine.missing_reason(src, tgt))
            if hasattr(self.engine, "ensure_packages"):
                self.engine.ensure_packages(src, tgt, self.progress, self.cancel)
            span = (hi - lo) / len(groups)
            sub = (lambda f, m, a=lo + k * span: self.progress(a + span * f, m)) if self.progress else None
            res = self.engine.translate([segments[i] for i in idx], src, tgt, sub, self.cancel)
            for i, r in zip(idx, res):
                out[i] = r
        if self.detection and self.detection.mixed:
            self.note("mixed-language document: each paragraph translated from its own language "
                      f"({', '.join(name(c) for c in self.detection.shares)})")
        self.pairs = list(zip(segments, out))
        return out


def _out_path(job: TranslateJob, suffix: str | None = None) -> str:
    stem, ext = os.path.splitext(os.path.basename(job.path or "pasted.txt"))
    folder = job.out_dir or (os.path.dirname(os.path.abspath(job.path)) if job.path else os.getcwd())
    os.makedirs(folder, exist_ok=True)
    return os.path.join(folder, f"{stem}_{job.target}{suffix or ext}")


# ---------------------------------------------------------------------------
# DOCX: run by run, keeping styles, tables, headers and footers
# ---------------------------------------------------------------------------
def _run_fmt(r) -> tuple:
    f = r.font
    return (r.bold, r.italic, r.underline, f.name, f.size, str(f.color.rgb) if f.color and f.color.type else None,
            r.style.name if r.style is not None else None, f.superscript, f.subscript, f.highlight_color)


def _docx_paragraphs(d):
    """Every paragraph: body, tables (nested), headers and footers."""
    def walk(container):
        for p in container.paragraphs:
            yield p
        for t in getattr(container, "tables", []):
            for row in t.rows:
                seen = set()
                for cell in row.cells:
                    if id(cell._tc) in seen:
                        continue
                    seen.add(id(cell._tc))
                    yield from walk(cell)
    yield from walk(d)
    for s in d.sections:
        for part in (s.header, s.footer, s.first_page_header, s.first_page_footer,
                     s.even_page_header, s.even_page_footer):
            try:
                if part is not None and not part.is_linked_to_previous:
                    yield from walk(part)
            except Exception:
                continue


def _docx_groups(p):
    """Consecutive runs with identical formatting -> one segment."""
    groups, cur, cur_fmt = [], [], None
    for r in p.runs:
        f = _run_fmt(r)
        if cur and f != cur_fmt:
            groups.append(cur)
            cur = []
        cur.append(r)
        cur_fmt = f
    if cur:
        groups.append(cur)
    return groups


def _set_rtl(p, rtl: bool):
    from docx.oxml.ns import qn
    from docx.oxml import OxmlElement
    if not rtl:
        return
    ppr = p._p.get_or_add_pPr()
    if ppr.find(qn("w:bidi")) is None:
        ppr.append(OxmlElement("w:bidi"))
    for r in p.runs:
        rpr = r._r.get_or_add_rPr()
        if rpr.find(qn("w:rtl")) is None:
            rpr.append(OxmlElement("w:rtl"))


def translate_docx(ctx: _Ctx, src: str, out: str) -> None:
    import docx
    d = docx.Document(src)
    plan = []          # (paragraph, [run groups])
    segments = []
    for p in _docx_paragraphs(d):
        if not p.text.strip():
            continue
        groups = _docx_groups(p)
        plan.append((p, groups))
        segments += ["".join(r.text for r in g) for g in groups]
    if not segments:
        raise ValueError("The document has no text to translate")
    tr = ctx.translate_all(segments)
    rtl = ctx.job.target in RTL
    k = 0
    for p, groups in plan:
        for g in groups:
            g[0].text = tr[k]
            for r in g[1:]:
                r.text = ""
            k += 1
        _set_rtl(p, rtl)
    d.save(out)
    multi = sum(1 for _, g in plan if len(g) > 1)
    ctx.note("styles, tables, headers and footers kept" + (f"; {multi} paragraph(s) with mixed formatting "
             "translated piece by piece so bold/italic stay on the right words" if multi else ""))


# ---------------------------------------------------------------------------
# XLSX: text cells only
# ---------------------------------------------------------------------------
_NUMLIKE = re.compile(r"^[\s\d.,:%/+\-()$€£₹¥]*$")


def translate_xlsx(ctx: _Ctx, src: str, out: str) -> None:
    import openpyxl
    wb = openpyxl.load_workbook(src)          # formulas kept as formulas
    cells = []
    for ws in wb.worksheets:
        for row in ws.iter_rows():
            for c in row:
                v = c.value
                if isinstance(v, str) and v.strip() and not v.startswith("=") and not _NUMLIKE.match(v):
                    cells.append(c)
    if not cells:
        raise ValueError("No text cells to translate")
    tr = ctx.translate_all([c.value for c in cells])
    for c, t in zip(cells, tr):
        c.value = t
    wb.save(out)
    ctx.note(f"{len(cells)} text cell(s) translated; numbers, dates and formulas untouched")


# ---------------------------------------------------------------------------
# PPTX: every text frame, shrinking the font when the text grows
# ---------------------------------------------------------------------------
def translate_pptx(ctx: _Ctx, src: str, out: str) -> None:
    from pptx import Presentation
    from pptx.enum.shapes import MSO_SHAPE_TYPE
    from pptx.util import Pt
    prs = Presentation(src)

    def frames(shapes):
        for sh in shapes:
            if sh.shape_type == MSO_SHAPE_TYPE.GROUP:
                yield from frames(sh.shapes)
            elif sh.has_text_frame:
                yield sh.text_frame
            elif getattr(sh, "has_table", False) and sh.has_table:
                for row in sh.table.rows:
                    for cell in row.cells:
                        yield cell.text_frame

    plan, segments = [], []
    for slide in prs.slides:
        for tf in frames(slide.shapes):
            paras = []
            for p in tf.paragraphs:
                groups, cur, fmt = [], [], None
                for r in p.runs:
                    f = (r.font.bold, r.font.italic, r.font.underline, r.font.size, r.font.name)
                    if cur and f != fmt:
                        groups.append(cur)
                        cur = []
                    cur.append(r)
                    fmt = f
                if cur:
                    groups.append(cur)
                groups = [g for g in groups if "".join(r.text for r in g).strip()]
                if groups:
                    paras.append(groups)
                    segments += ["".join(r.text for r in g) for g in groups]
            if paras:
                plan.append((tf, paras))
        if slide.has_notes_slide:
            tf = slide.notes_slide.notes_text_frame
            if tf.text.strip():
                groups = [[r] for p in tf.paragraphs for r in p.runs if r.text.strip()]
                plan.append((tf, [groups]))
                segments += [g[0].text for g in groups]
    if not segments:
        raise ValueError("The presentation has no text to translate")
    tr = ctx.translate_all(segments)
    k, shrunk = 0, 0
    for tf, paras in plan:
        before = sum(len("".join(r.text for r in g)) for gs in paras for g in gs)
        after = 0
        for groups in paras:
            for g in groups:
                g[0].text = tr[k]
                for r in g[1:]:
                    r.text = ""
                after += len(tr[k])
                k += 1
        if before and after > before * 1.1:
            # the text got longer: shrink so it still fits its box
            factor = max(0.55, (before / after) ** 0.5)
            tf.word_wrap = True
            for groups in paras:
                for g in groups:
                    size = g[0].font.size or Pt(18)
                    g[0].font.size = Pt(max(7, round(size.pt * factor)))
            shrunk += 1
    prs.save(out)
    ctx.note("text frames, tables and speaker notes translated")
    if shrunk:
        ctx.note(f"font shrunk in {shrunk} text box(es) where the translation was longer")


# ---------------------------------------------------------------------------
# PDF: text blocks replaced in place; scanned pages OCR'd first
# ---------------------------------------------------------------------------
@dataclass
class _Block:
    page: int
    rect: pymupdf.Rect
    text: str
    size: float
    color: str
    bold: bool
    align: str = "left"


def _text_blocks(page: pymupdf.Page, pno: int) -> list[_Block]:
    out = []
    for b in page.get_text("dict")["blocks"]:
        if b.get("type") != 0:
            continue
        lines, sizes, colors, bold = [], [], [], 0
        for line in b["lines"]:
            if line.get("dir", (1, 0))[1] not in (0, 0.0):      # skip rotated text
                continue
            t = "".join(s["text"] for s in line["spans"])
            if t.strip():
                lines.append(t.strip())
            for s in line["spans"]:
                if s["text"].strip():
                    sizes.append(s["size"])
                    colors.append(s["color"])
                    bold += bool(s["flags"] & 16) or "bold" in s["font"].lower()
        if not lines:
            continue
        text = " ".join(lines)
        text = re.sub(r"(\w)- (\w)", r"\1\2", text)            # re-join hyphenated words
        size = sorted(sizes)[len(sizes) // 2] if sizes else 11
        color = f"#{(max(set(colors), key=colors.count) if colors else 0):06x}"
        out.append(_Block(pno, pymupdf.Rect(b["bbox"]), text, size, color, bold > len(sizes) / 2))
    return out


def _ocr_blocks(page: pymupdf.Page, pno: int, langs: str) -> list[_Block]:
    import pytesseract
    from PIL import Image
    zoom = 300 / 72
    pix = page.get_pixmap(matrix=pymupdf.Matrix(zoom, zoom), colorspace=pymupdf.csGRAY)
    img = Image.frombytes("L", (pix.width, pix.height), pix.samples)
    data = pytesseract.image_to_data(img, lang=langs, output_type=pytesseract.Output.DICT)
    paras: dict[tuple, dict] = {}
    for i, w in enumerate(data["text"]):
        if not w.strip() or float(data["conf"][i]) < 0:
            continue
        k = (data["block_num"][i], data["par_num"][i])
        x, y, ww, hh = data["left"][i], data["top"][i], data["width"][i], data["height"][i]
        p = paras.setdefault(k, {"words": [], "rect": pymupdf.Rect(x, y, x + ww, y + hh), "h": []})
        p["words"].append(w)
        p["rect"] |= pymupdf.Rect(x, y, x + ww, y + hh)
        p["h"].append(hh)
    out = []
    for p in paras.values():
        r = p["rect"] * (1 / zoom)
        size = max(6.0, sorted(p["h"])[len(p["h"]) // 2] / zoom * 1.1)
        out.append(_Block(pno, r, " ".join(p["words"]), size, "#000000", False))
    return out


def _tess_langs(code: str | None) -> str:
    from ..quality import tesseract_available
    import pytesseract
    if not tesseract_available():
        raise RuntimeError("This PDF is scanned. Install Tesseract (with your language) to translate it.")
    have = set(pytesseract.get_languages(config=""))
    wanted = ["eng"] + ([BY_CODE[code].tesseract] if code in BY_CODE else
                        [l.tesseract for l in BY_CODE.values() if l.tesseract in have and l.code in
                         ("hi", "ta", "ml", "te", "kn", "bn", "mr", "gu", "pa", "ur")])
    got = [w for w in dict.fromkeys(wanted) if w in have]
    return "+".join(got) or "eng"


def _html_for(text: str, b: _Block, rtl: bool) -> tuple[str, str]:
    fam = fonts.family_for(text)
    weight = "bold" if b.bold else "normal"
    align = "right" if rtl else "left"
    css = fonts.css() + (f"* {{font-family: {fam}; font-size: {b.size:.1f}pt; color: {b.color}; "
                         f"font-weight: {weight}; line-height: 1.15; margin: 0; padding: 0;}}"
                         f"p {{text-align: {align};}}")
    body = f'<p dir="{"rtl" if rtl else "ltr"}">{html.escape(text)}</p>'
    return body, css


def translate_pdf(ctx: _Ctx, src: str, out: str) -> None:
    doc = pymupdf.open(src)
    blocks: list[_Block] = []
    scanned_pages = []
    for pno, page in enumerate(doc):
        ctx.check()
        b = _text_blocks(page, pno)
        if not b and page.get_images():
            scanned_pages.append(pno)
        blocks += b
    if scanned_pages:
        # OCR with every installed Indian-language pack, detect, then OCR again precisely
        langs = _tess_langs(ctx.job.source)
        for n, pno in enumerate(scanned_pages):
            ctx.check()
            if ctx.progress:
                ctx.progress(0.05 * n / len(scanned_pages), f"OCR page {pno + 1}")
            blocks += _ocr_blocks(doc[pno], pno, langs)
        if not ctx.job.source:
            det = detect_segments([b.text for b in blocks if b.page in scanned_pages])
            if det.overall and det.overall.code in BY_CODE:
                precise = _tess_langs(det.overall.code)
                if precise != langs:
                    blocks = [b for b in blocks if b.page not in scanned_pages]
                    for pno in scanned_pages:
                        blocks += _ocr_blocks(doc[pno], pno, precise)
        ctx.note(f"{len(scanned_pages)} scanned page(s) read with OCR first")
    if not blocks:
        raise ValueError("No text found in this PDF")
    blocks.sort(key=lambda b: (b.page, b.rect.y0, b.rect.x0))
    tr = ctx.translate_all([b.text for b in blocks])
    rtl = ctx.job.target in RTL
    arch = fonts.archive()
    by_page: dict[int, list[tuple[_Block, str]]] = {}
    for b, t in zip(blocks, tr):
        by_page.setdefault(b.page, []).append((b, t))
    shrunk = 0
    for pno, items in by_page.items():
        ctx.check()
        page = doc[pno]
        scanned = pno in scanned_pages
        for b, _ in items:
            page.add_redact_annot(b.rect, fill=(1, 1, 1) if scanned else None)
        page.apply_redactions(images=pymupdf.PDF_REDACT_IMAGE_PIXELS if scanned else pymupdf.PDF_REDACT_IMAGE_NONE,
                              graphics=pymupdf.PDF_REDACT_LINE_ART_NONE if hasattr(pymupdf, "PDF_REDACT_LINE_ART_NONE") else 0)
        for b, t in items:
            body, css = _html_for(t, b, rtl)
            rect = pymupdf.Rect(b.rect)
            rect.x1 = max(rect.x1, rect.x0 + 20)
            rect.y1 = rect.y1 + b.size * 0.4          # a little room for descenders
            rc = page.insert_htmlbox(rect, body, css=css, archive=arch, scale_low=0)
            scale = rc[1] if isinstance(rc, tuple) else 1
            if scale < 0.999:
                shrunk += 1
    doc.save(out, garbage=3, deflate=True)
    doc.close()
    ctx.note("each text block replaced in place (same position, colour and size; shrunk to fit where needed)"
             + (f" - {shrunk} block(s) shrunk" if shrunk else ""))
    ctx.note("images, drawings and links kept")


# ---------------------------------------------------------------------------
# TXT / pasted text
# ---------------------------------------------------------------------------
def _split_paragraphs(text: str) -> list[str]:
    return re.split(r"(\n\s*\n)", text.replace("\r\n", "\n"))


def translate_text(ctx: _Ctx, text: str) -> str:
    parts = _split_paragraphs(text)
    idx = [i for i, p in enumerate(parts) if p.strip() and not re.fullmatch(r"\n\s*\n", p)]
    tr = ctx.translate_all([parts[i] for i in idx])
    for i, t in zip(idx, tr):
        parts[i] = t
    return "".join(parts)


# ---------------------------------------------------------------------------
# extra outputs
# ---------------------------------------------------------------------------
def bilingual_pdf(original_pdf: str | None, translated_pdf: str | None, pairs: list[tuple[str, str]],
                  out: str) -> str:
    """Side-by-side bilingual PDF: original page | translated page for PDFs,
    otherwise a two-column original/translation table."""
    if original_pdf and translated_pdf:
        src, tr = pymupdf.open(original_pdf), pymupdf.open(translated_pdf)
        o = pymupdf.open()
        for i in range(src.page_count):
            r = src[i].rect
            page = o.new_page(width=r.width * 2 + 18, height=r.height)
            page.show_pdf_page(pymupdf.Rect(0, 0, r.width, r.height), src, i)
            page.show_pdf_page(pymupdf.Rect(r.width + 18, 0, r.width * 2 + 18, r.height), tr, i)
            page.draw_line((r.width + 9, 20), (r.width + 9, r.height - 20), color=(.7, .7, .7), width=.5)
        o.save(out, garbage=3, deflate=True)
        for d in (src, tr, o):
            d.close()
        return out
    from ..convert.docs import html_to_pdf
    rows = "".join(
        f"<tr><td dir='{'rtl' if fonts.is_rtl(a) else 'ltr'}' style='font-family:{fonts.family_for(a)}'>{html.escape(a)}</td>"
        f"<td dir='{'rtl' if fonts.is_rtl(b) else 'ltr'}' style='font-family:{fonts.family_for(b)}'>{html.escape(b)}</td></tr>"
        for a, b in pairs)
    html_to_pdf(f"<table style='width:100%'><tr><th>Original</th><th>Translation</th></tr>{rows}</table>", out)
    return out


def text_only(pairs: list[tuple[str, str]], out: str, fmt: str, target: str) -> str:
    texts = [b for _, b in pairs]
    if fmt == "docx":
        import docx
        d = docx.Document()
        for t in texts:
            p = d.add_paragraph(t)
            _set_rtl(p, target in RTL)
        d.save(out)
    else:
        with open(out, "w", encoding="utf-8") as f:
            f.write("\n\n".join(texts) + "\n")
    return out


# ---------------------------------------------------------------------------
# entry point
# ---------------------------------------------------------------------------
def translate(job: TranslateJob, engine: Engine, progress: Progress | None = None,
              cancel: Callable[[], bool] | None = None) -> TranslateResult:
    ctx = _Ctx(engine, job, progress, cancel)
    outputs: list[str] = []
    text_result = None
    if job.path is None:
        text_result = translate_text(ctx, job.text or "")
        kind = "text"
    else:
        kind = FORMATS.get(os.path.splitext(job.path)[1].lower())
        if kind is None:
            raise ValueError("Translate works with PDF, DOCX, XLSX, PPTX and TXT files")
        out = _out_path(job)
        if kind == "docx":
            translate_docx(ctx, job.path, out)
        elif kind == "xlsx":
            translate_xlsx(ctx, job.path, out)
        elif kind == "pptx":
            translate_pptx(ctx, job.path, out)
        elif kind == "pdf":
            translate_pdf(ctx, job.path, out)
        else:
            with open(job.path, encoding="utf-8", errors="replace") as f:
                txt = translate_text(ctx, f.read())
            with open(out, "w", encoding="utf-8") as f:
                f.write(txt)
        outputs.append(out)
    if job.bilingual_pdf and ctx.pairs:
        bo = _out_path(job, "_bilingual.pdf") if job.path else os.path.join(job.out_dir or os.getcwd(), f"pasted_{job.target}_bilingual.pdf")
        bilingual_pdf(job.path if kind == "pdf" else None, outputs[0] if kind == "pdf" else None, ctx.pairs, bo)
        outputs.append(bo)
    if job.text_only and ctx.pairs and kind != "text":
        outputs.append(text_only(ctx.pairs, _out_path(job, f"_text.{job.text_only}"), job.text_only, job.target))
    if progress:
        progress(1.0, "Done")
    return TranslateResult(outputs, ctx.detection, ctx.source, job.target, ctx.pairs, ctx.report, text_result)


def sample_segments(path: str, limit: int = 300) -> tuple[list[str], bool]:
    """Quick text sample for language detection before translating.
    Returns (segments, needs_ocr)."""
    kind = FORMATS.get(os.path.splitext(path)[1].lower())
    segs: list[str] = []
    if kind == "docx":
        import docx
        segs = [p.text for p in _docx_paragraphs(docx.Document(path)) if p.text.strip()]
    elif kind == "xlsx":
        import openpyxl
        wb = openpyxl.load_workbook(path, read_only=True)
        try:
            for ws in wb.worksheets:
                for row in ws.iter_rows(values_only=True):
                    segs += [v for v in row if isinstance(v, str) and v.strip() and not v.startswith("=")]
                    if len(segs) > limit:
                        break
        finally:
            wb.close()
    elif kind == "pptx":
        from pptx import Presentation
        for slide in Presentation(path).slides:
            for sh in slide.shapes:
                if sh.has_text_frame and sh.text_frame.text.strip():
                    segs.append(sh.text_frame.text)
    elif kind == "pdf":
        with pymupdf.open(path) as d:
            for i, page in enumerate(d):
                segs += [b.text for b in _text_blocks(page, i)]
                if len(segs) > limit:
                    break
            if not segs:
                return [], any(p.get_images() for p in d)
    elif kind == "txt":
        with open(path, encoding="utf-8", errors="replace") as f:
            segs = [p for p in _split_paragraphs(f.read()) if p.strip()]
    return segs[:limit], False
