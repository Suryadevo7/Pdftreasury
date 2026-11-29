"""Office-document converters in pure Python (python-docx, openpyxl,
python-pptx, markdown, mammoth, PyMuPDF Story)."""
from __future__ import annotations

import csv
import datetime as dt
import html
import io
import re
import zipfile
from html.parser import HTMLParser

from .registry import register


# ---------------------------------------------------------------------------
# DOCX -> XLSX: every table to its own sheet, paragraphs to a "Text" sheet
# ---------------------------------------------------------------------------
def _cell_is_bold(cell) -> bool:
    runs = [r for p in cell.paragraphs for r in p.runs if r.text.strip()]
    return bool(runs) and all(r.bold or (r.style is not None and r.style.font.bold) for r in runs)


def _number(text: str):
    s = text.strip()
    if re.fullmatch(r"[-+]?\d{1,3}(,\d{3})+(\.\d+)?|[-+]?\d+\.\d+|[-+]?\d+", s):
        f = float(s.replace(",", ""))
        return int(f) if f.is_integer() and "." not in s else f
    return text


@register("docx", "xlsx", "Good")
def docx_to_xlsx(src, out, ctx):
    import docx
    import openpyxl
    from openpyxl.styles import Alignment, Font
    from openpyxl.utils import get_column_letter
    d = docx.Document(src)
    wb = openpyxl.Workbook()
    wb.remove(wb.active)
    merged_total = 0
    for ti, table in enumerate(d.tables):
        ctx.check()
        ws = wb.create_sheet(f"Table {ti + 1}")
        grid = [[c for c in row.cells] for row in table.rows]
        seen: dict[int, tuple[int, int, int, int]] = {}
        for r, row in enumerate(grid):
            for c, cell in enumerate(row):
                k = id(cell._tc)
                if k in seen:
                    r0, c0, r1, c1 = seen[k]
                    seen[k] = (r0, c0, max(r1, r), max(c1, c))
                    continue
                seen[k] = (r, c, r, c)
                xc = ws.cell(r + 1, c + 1, _number(cell.text))
                xc.alignment = Alignment(wrap_text=True, vertical="top")
                if _cell_is_bold(cell) or (r == 0 and table.style is not None and "Header" in table.style.name):
                    xc.font = Font(bold=True)
        for r0, c0, r1, c1 in seen.values():
            if (r1, c1) != (r0, c0):
                ws.merge_cells(start_row=r0 + 1, start_column=c0 + 1, end_row=r1 + 1, end_column=c1 + 1)
                merged_total += 1
        for c in range(1, ws.max_column + 1):
            width = max((len(str(ws.cell(r, c).value or "")) for r in range(1, ws.max_row + 1)), default=8)
            ws.column_dimensions[get_column_letter(c)].width = min(60, max(8, width + 2))
    paras = [p for p in d.paragraphs if p.text.strip()]
    if paras or not d.tables:
        ws = wb.create_sheet("Text", 0 if not d.tables else None)
        for p in paras:
            ws.append([p.text])
            if p.style is not None and p.style.name.startswith(("Heading", "Title")):
                ws.cell(ws.max_row, 1).font = Font(bold=True)
        ws.column_dimensions["A"].width = 100
    ctx.note(f"{len(d.tables)} table(s) → {len(d.tables)} sheet(s)"
             + (f", {merged_total} merged cell range(s) kept" if merged_total else "")
             + ", bold kept, numbers stored as numbers")
    if paras:
        ctx.note(f"{len(paras)} paragraph(s) → the 'Text' sheet, one per row")
    if d.inline_shapes:
        ctx.note(f"{len(d.inline_shapes)} picture(s) not included")
    wb.save(out)


# ---------------------------------------------------------------------------
# XLSX -> DOCX: every sheet to a heading + a real Word table
# ---------------------------------------------------------------------------
_DATE_TOKENS = [("yyyy", "%Y"), ("yy", "%y"), ("mmmm", "%B"), ("mmm", "%b"), ("dddd", "%A"),
                ("ddd", "%a"), ("dd", "%d"), ("hh", "%H"), ("ss", "%S")]


def format_value(v, fmt: str | None) -> str:
    """Approximate Excel's displayed text for a value + number format."""
    if v is None:
        return ""
    fmt = (fmt or "General").split(";")[0]
    if isinstance(v, bool):
        return "TRUE" if v else "FALSE"
    if isinstance(v, (dt.datetime, dt.date, dt.time)):
        f = fmt.lower().replace("\\", "").replace('"', "")
        if f in ("general", "") or not re.search(r"[dmyhs]", f):
            return v.strftime("%Y-%m-%d") if isinstance(v, dt.date) else str(v)
        py = f
        for a, b in _DATE_TOKENS:
            py = py.replace(a, b)
        py = re.sub(r"(?<!%)\bm\b|(?<![%a-z])mm(?![a-z])", "%m", py)
        py = py.replace("d", "%d") if "%d" not in py and "d" in py else py
        try:
            return v.strftime(py)
        except Exception:
            return str(v)
    if isinstance(v, (int, float)):
        if fmt == "General":
            return f"{v:g}" if isinstance(v, float) else str(v)
        prefix = "".join(ch for ch in re.findall(r'[$€£₹¥]', fmt)[:1])
        pct = "%" in fmt
        x = v * 100 if pct else v
        dec = len(m.group(1)) if (m := re.search(r"0\.(0+)", fmt)) else 0
        s = f"{x:,.{dec}f}" if "," in fmt else f"{x:.{dec}f}"
        return f"{prefix}{s}{'%' if pct else ''}"
    return str(v)


@register("xlsx", "docx", "Good")
def xlsx_to_docx(src, out, ctx):
    import docx
    import openpyxl
    from docx.enum.section import WD_ORIENT
    from docx.shared import Inches, Pt
    wb_v = openpyxl.load_workbook(src, data_only=True)
    wb_f = openpyxl.load_workbook(src, data_only=False)
    d = docx.Document()
    style = d.styles["Normal"]
    style.font.size = Pt(9)
    n_formulas = n_uncached = 0
    wide = []
    first = True
    for name in wb_v.sheetnames:
        ctx.check()
        wsv, wsf = wb_v[name], wb_f[name]
        rows, cols = wsv.max_row, wsv.max_column
        if rows == 1 and cols == 1 and wsv.cell(1, 1).value is None:
            continue
        landscape = ctx.options.landscape == "yes" or (ctx.options.landscape == "auto" and cols > 20)
        if cols > 20:
            wide.append(name)
        if not first:
            d.add_section()
        sec = d.sections[-1]
        if landscape and sec.orientation != WD_ORIENT.LANDSCAPE:
            sec.orientation = WD_ORIENT.LANDSCAPE
            sec.page_width, sec.page_height = sec.page_height, sec.page_width
        elif not landscape and sec.orientation == WD_ORIENT.LANDSCAPE:
            sec.orientation = WD_ORIENT.PORTRAIT
            sec.page_width, sec.page_height = sec.page_height, sec.page_width
        sec.left_margin = sec.right_margin = Inches(0.6)
        first = False
        d.add_heading(name, level=1)
        t = d.add_table(rows=rows, cols=cols)
        t.style = "Table Grid"
        merged = {}
        for rng in wsv.merged_cells.ranges:
            merged[(rng.min_row, rng.min_col)] = (rng.max_row, rng.max_col)
        for r in range(1, rows + 1):
            for c in range(1, cols + 1):
                cv, cf = wsv.cell(r, c), wsf.cell(r, c)
                if isinstance(cf.value, str) and cf.value.startswith("="):
                    n_formulas += 1
                    if cv.value is None:
                        n_uncached += 1
                text = format_value(cv.value if cv.value is not None or not isinstance(cf.value, str)
                                    else cf.value, cv.number_format)
                cell = t.cell(r - 1, c - 1)
                cell.text = text
                if cv.font is not None and cv.font.b:
                    for p in cell.paragraphs:
                        for run in p.runs:
                            run.bold = True
                if isinstance(cv.value, (int, float)) and not isinstance(cv.value, bool):
                    cell.paragraphs[0].alignment = 2     # right-align numbers
        for (r0, c0), (r1, c1) in merged.items():
            a, b = t.cell(r0 - 1, c0 - 1), t.cell(r1 - 1, c1 - 1)
            keep = a.text
            a.merge(b).text = keep
        # column widths in proportion to the sheet, fitted to the page
        from openpyxl.utils import get_column_letter
        widths = [(wsv.column_dimensions[get_column_letter(c)].width or 10) for c in range(1, cols + 1)]
        usable = (sec.page_width - sec.left_margin - sec.right_margin)
        total = sum(widths)
        for c, w in enumerate(widths):
            emu = int(usable * w / total)
            for cell in t.columns[c].cells:
                cell.width = emu
    d.save(out)
    ctx.note(f"{len(wb_v.sheetnames)} sheet(s) → heading + table each (column widths, bold, displayed number formats kept)")
    if n_formulas:
        ctx.note(f"{n_formulas} formula(s) saved as values"
                 + (f" ({n_uncached} had no saved result and are shown as formulas)" if n_uncached else ""))
    if wide:
        ctx.note(f"sheet(s) wider than 20 columns ({', '.join(wide)}): "
                 + ("put on landscape pages" if ctx.options.landscape != "no" else "may be cramped - try landscape"))
    with zipfile.ZipFile(src) as z:
        charts = [n for n in z.namelist() if n.startswith("xl/charts/chart")]
        pics = [n for n in z.namelist() if n.startswith("xl/media/")]
    if charts:
        ctx.note(f"{len(charts)} chart(s) not converted (convert to PDF to keep charts)")
    if pics:
        ctx.note(f"{len(pics)} picture(s) not included")


# ---------------------------------------------------------------------------
# CSV <-> XLSX
# ---------------------------------------------------------------------------
def _read_text(path: str) -> str:
    raw = open(path, "rb").read()
    for enc in ("utf-8-sig", "utf-16", "cp1252", "latin-1"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="replace")


@register("csv", "xlsx", "Exact")
def csv_to_xlsx(src, out, ctx):
    import openpyxl
    text = _read_text(src)
    try:
        dialect = csv.Sniffer().sniff(text[:4096], delimiters=",;\t|")
    except csv.Error:
        dialect = csv.excel
    wb = openpyxl.Workbook()
    ws = wb.active
    ws.title = "Sheet1"
    for row in csv.reader(io.StringIO(text), dialect):
        ws.append([_number(c) for c in row])
    wb.save(out)
    ctx.note("numbers stored as numbers")


@register("xlsx", "csv", "Good")
def xlsx_to_csv(src, out, ctx):
    import openpyxl
    wb = openpyxl.load_workbook(src, data_only=True, read_only=True)
    sheets = []
    try:
        for ws in wb.worksheets:
            buf = io.StringIO()
            w = csv.writer(buf)
            for row in ws.iter_rows(values_only=True):
                w.writerow(["" if v is None else v for v in row])
            sheets.append((ws.title, buf.getvalue()))
    finally:
        wb.close()          # read-only workbooks hold the file open (Windows can't move it)
    if len(sheets) == 1:
        with open(out, "w", encoding="utf-8-sig", newline="") as f:
            f.write(sheets[0][1])
    else:
        with zipfile.ZipFile(out + ".zip", "w", zipfile.ZIP_DEFLATED) as z:
            for title, data in sheets:
                z.writestr(re.sub(r'[\\/:*?"<>|]', "_", title) + ".csv", "﻿" + data)
        ctx.note(f"{len(sheets)} sheets → {len(sheets)} CSV files in a ZIP")
    ctx.note("values only (formatting and formulas are not part of CSV)")


# ---------------------------------------------------------------------------
# HTML / Markdown / TXT -> DOCX
# ---------------------------------------------------------------------------
class _HtmlToDocx(HTMLParser):
    """Small HTML -> python-docx builder: headings, paragraphs, bold/italic/
    underline/code, lists, tables, line breaks, links (as text)."""

    BLOCK = {"p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "pre", "blockquote", "td", "th"}

    def __init__(self, document):
        super().__init__(convert_charrefs=True)
        self.d = document
        self.para = None
        self.fmt = {"b": 0, "i": 0, "u": 0, "code": 0}
        self.lists: list[str] = []
        self.table_stack: list[dict] = []
        self.skipped_images = 0
        self.in_pre = False
        self._skip = 0

    def _new_para(self, style=None):
        if self.table_stack and self.table_stack[-1].get("cell") is not None:
            cell = self.table_stack[-1]["cell"]
            self.para = cell.paragraphs[0] if not cell.paragraphs[0].text else cell.add_paragraph()
        else:
            self.para = self.d.add_paragraph(style=style)

    def handle_starttag(self, tag, attrs):
        if tag in ("script", "style", "head", "title"):
            self._skip += 1
        elif tag in ("h1", "h2", "h3", "h4", "h5", "h6"):
            self.para = self.d.add_heading(level=int(tag[1]))
        elif tag == "p" or tag == "div":
            self._new_para()
        elif tag == "blockquote":
            self._new_para("Quote" if "Quote" in [s.name for s in self.d.styles] else None)
        elif tag == "pre":
            self.in_pre = True
            self._new_para()
            self.fmt["code"] += 1
        elif tag in ("ul", "ol"):
            self.lists.append(tag)
        elif tag == "li":
            kind = self.lists[-1] if self.lists else "ul"
            self._new_para("List Bullet" if kind == "ul" else "List Number")
        elif tag in ("td", "th") and self.table_stack:
            t = self.table_stack[-1]
            if not t["rows"]:
                t["rows"].append([])
            t["rows"][-1].append({"text": [], "bold": tag == "th"})
            t["cur"] = t["rows"][-1][-1]
        elif tag in ("b", "strong", "th"):
            self.fmt["b"] += 1
        elif tag in ("i", "em"):
            self.fmt["i"] += 1
        elif tag == "u":
            self.fmt["u"] += 1
        elif tag == "code":
            self.fmt["code"] += 1
        elif tag == "br":
            if self.para is not None:
                self.para.add_run().add_break()
        elif tag == "table":
            self.table_stack.append({"rows": [], "cell": None})
        elif tag == "tr" and self.table_stack:
            self.table_stack[-1]["rows"].append([])
        elif tag in ("td", "th") and self.table_stack:
            t = self.table_stack[-1]
            if not t["rows"]:
                t["rows"].append([])
            t["rows"][-1].append({"text": [], "bold": tag == "th"})
            t["cur"] = t["rows"][-1][-1]
        elif tag == "img":
            self.skipped_images += 1

    def handle_endtag(self, tag):
        if tag in ("script", "style", "head", "title"):
            self._skip = max(0, self._skip - 1)
        elif tag in ("td", "th") and self.table_stack:
            self.table_stack[-1]["cur"] = None
        elif tag in ("b", "strong", "th"):
            self.fmt["b"] = max(0, self.fmt["b"] - 1)
        elif tag in ("i", "em"):
            self.fmt["i"] = max(0, self.fmt["i"] - 1)
        elif tag == "u":
            self.fmt["u"] = max(0, self.fmt["u"] - 1)
        elif tag == "code":
            self.fmt["code"] = max(0, self.fmt["code"] - 1)
        elif tag == "pre":
            self.in_pre = False
            self.fmt["code"] = max(0, self.fmt["code"] - 1)
            self.para = None
        elif tag in ("ul", "ol") and self.lists:
            self.lists.pop()
        elif tag in ("td", "th") and self.table_stack:
            self.table_stack[-1]["cur"] = None
        elif tag == "table" and self.table_stack:
            t = self.table_stack.pop()
            rows = [r for r in t["rows"] if r]
            if rows:
                ncol = max(len(r) for r in rows)
                tbl = self.d.add_table(rows=len(rows), cols=ncol)
                tbl.style = "Table Grid"
                for i, r in enumerate(rows):
                    for j, cell in enumerate(r):
                        c = tbl.cell(i, j)
                        run = c.paragraphs[0].add_run(" ".join("".join(cell["text"]).split()))
                        run.bold = cell["bold"]
            self.para = None
        elif tag in self.BLOCK:
            self.para = None

    def handle_data(self, data):
        if self._skip:
            return
        if self.table_stack and self.table_stack[-1].get("cur") is not None:
            self.table_stack[-1]["cur"]["text"].append(data)
            if self.fmt["b"]:
                self.table_stack[-1]["cur"]["bold"] = True
            return
        if not self.in_pre:
            data = re.sub(r"\s+", " ", data)
            if not data.strip() and self.para is None:
                return
        if self.para is None:
            self._new_para()
        run = self.para.add_run(data)
        run.bold = bool(self.fmt["b"]) or None
        run.italic = bool(self.fmt["i"]) or None
        run.underline = bool(self.fmt["u"]) or None
        if self.fmt["code"]:
            run.font.name = "Consolas"


def html_to_docx_file(html_text: str, out: str, ctx) -> None:
    import docx
    d = docx.Document()
    p = _HtmlToDocx(d)
    p.feed(html_text)
    p.close()
    d.save(out)
    if p.skipped_images:
        ctx.note(f"{p.skipped_images} image(s) not included")


def md_to_html(text: str) -> str:
    import markdown
    return markdown.markdown(text, extensions=["tables", "fenced_code", "sane_lists"])


@register("html", "docx", "Good")
def html_to_docx(src, out, ctx):
    html_to_docx_file(_read_text(src), out, ctx)
    ctx.note("headings, paragraphs, bold/italic, lists and tables kept; CSS styling and scripts dropped")


@register("md", "docx", "Good")
def md_to_docx(src, out, ctx):
    html_to_docx_file(md_to_html(_read_text(src)), out, ctx)
    ctx.note("Markdown headings, emphasis, lists, code and tables converted to Word styles")


@register("txt", "docx", "Exact")
def txt_to_docx(src, out, ctx):
    import docx
    d = docx.Document()
    for para in re.split(r"\n\s*\n", _read_text(src).replace("\r\n", "\n")):
        if para.strip():
            p = d.add_paragraph()
            lines = para.split("\n")
            for i, line in enumerate(lines):
                p.add_run(line)
                if i < len(lines) - 1:
                    p.add_run().add_break()
    d.save(out)


@register("md", "html", "Exact")
def md_to_html_file(src, out, ctx):
    body = md_to_html(_read_text(src))
    with open(out, "w", encoding="utf-8") as f:
        f.write(f"<!doctype html><html><head><meta charset='utf-8'></head><body>{body}</body></html>")


@register("txt", "md", "Exact")
def txt_to_md(src, out, ctx):
    text = _read_text(src)
    with open(out, "w", encoding="utf-8") as f:   # escape characters Markdown would interpret
        f.write(re.sub(r"([\\`*_#\[\]])", r"\\\1", text))


@register("md", "txt", "Approximate")
def md_to_txt(src, out, ctx):
    from html.parser import HTMLParser as _P

    class T(_P):
        def __init__(self):
            super().__init__()
            self.parts = []

        def handle_data(self, d):
            self.parts.append(d)
    t = T()
    t.feed(md_to_html(_read_text(src)))
    with open(out, "w", encoding="utf-8") as f:
        f.write(re.sub(r"\n{3,}", "\n\n", "".join(t.parts)).strip() + "\n")
    ctx.note("Markdown formatting removed")


# ---------------------------------------------------------------------------
# DOCX -> TXT / HTML / MD
# ---------------------------------------------------------------------------
@register("docx", "txt", "Good")
def docx_to_txt(src, out, ctx):
    import docx
    d = docx.Document(src)
    lines = [p.text for p in d.paragraphs]
    for t in d.tables:
        lines.append("")
        for row in t.rows:
            lines.append("\t".join(c.text for c in row.cells))
    with open(out, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    ctx.note("text only; tables written as tab-separated lines")


@register("docx", "html", "Good")
def docx_to_html(src, out, ctx):
    import mammoth
    with open(src, "rb") as f:
        r = mammoth.convert_to_html(f)
    with open(out, "w", encoding="utf-8") as f:
        f.write(f"<!doctype html><html><head><meta charset='utf-8'></head><body>{r.value}</body></html>")
    ctx.note("structure kept (headings, lists, tables, bold/italic, images); page layout and fonts not kept")


@register("docx", "md", "Good")
def docx_to_md(src, out, ctx):
    import mammoth
    with open(src, "rb") as f:
        r = mammoth.convert_to_markdown(f)
    with open(out, "w", encoding="utf-8") as f:
        f.write(r.value)
    ctx.note("headings, emphasis, lists and links kept; tables simplified")


# ---------------------------------------------------------------------------
# PPTX -> DOCX
# ---------------------------------------------------------------------------
@register("pptx", "docx", "Approximate")
def pptx_to_docx(src, out, ctx):
    import docx
    from docx.shared import Inches
    from pptx import Presentation
    from pptx.enum.shapes import MSO_SHAPE_TYPE
    prs = Presentation(src)
    d = docx.Document()
    n_pics = n_tables = n_charts = 0

    def shapes(container):
        for sh in container:
            if sh.shape_type == MSO_SHAPE_TYPE.GROUP:
                yield from shapes(sh.shapes)
            else:
                yield sh

    for i, slide in enumerate(prs.slides, 1):
        ctx.check()
        title = slide.shapes.title.text.strip() if slide.shapes.title is not None and slide.shapes.title.has_text_frame else ""
        d.add_heading(f"Slide {i}" + (f": {title}" if title else ""), level=1)
        for sh in shapes(slide.shapes):
            if slide.shapes.title is not None and sh.shape_id == slide.shapes.title.shape_id:
                continue
            if sh.has_text_frame:
                for para in sh.text_frame.paragraphs:
                    if not "".join(r.text for r in para.runs).strip():
                        continue
                    p = d.add_paragraph(style="List Bullet" if para.level > 0 else None)
                    for r in para.runs:
                        run = p.add_run(r.text)
                        run.bold, run.italic = r.font.bold, r.font.italic
            elif getattr(sh, "has_table", False) and sh.has_table:
                tbl = sh.table
                t = d.add_table(rows=len(tbl.rows), cols=len(tbl.columns))
                t.style = "Table Grid"
                for r_i, row in enumerate(tbl.rows):
                    for c_i, cell in enumerate(row.cells):
                        t.cell(r_i, c_i).text = cell.text
                n_tables += 1
            elif sh.shape_type == MSO_SHAPE_TYPE.PICTURE:
                try:
                    d.add_picture(io.BytesIO(sh.image.blob), width=Inches(5.5))
                    n_pics += 1
                except Exception:
                    pass
            elif getattr(sh, "has_chart", False) and sh.has_chart:
                n_charts += 1
        if slide.has_notes_slide and slide.notes_slide.notes_text_frame.text.strip():
            p = d.add_paragraph()
            p.add_run("Notes: " + slide.notes_slide.notes_text_frame.text.strip()).italic = True
    d.save(out)
    ctx.note(f"{len(prs.slides)} slide(s) → headings with their text"
             + (f", {n_tables} table(s)" if n_tables else "") + (f", {n_pics} picture(s)" if n_pics else ""))
    ctx.note("slide layout, backgrounds and animations are not kept")
    if n_charts:
        ctx.note(f"{n_charts} chart(s) not converted")


# ---------------------------------------------------------------------------
# TXT / MD / HTML -> PDF without LibreOffice (PyMuPDF Story, bundled fonts)
# ---------------------------------------------------------------------------
def html_to_pdf(html_body: str, out: str) -> None:
    import pymupdf

    from .. import fonts
    css = fonts.css() + (
        "body {font-family: %s; font-size: 11pt; line-height: 1.35;}"
        "h1 {font-size: 20pt;} h2 {font-size: 16pt;} h3 {font-size: 13pt;}"
        "pre, code {font-family: monospace; font-size: 9.5pt;}"
        "table {border-collapse: collapse;} td, th {border: 0.5pt solid #888; padding: 3pt;}"
    ) % fonts.family_for(html.unescape(re.sub("<[^>]+>", " ", html_body)))
    story = pymupdf.Story(html=html_body, user_css=css, archive=fonts.archive())
    writer = pymupdf.DocumentWriter(out)
    rect = pymupdf.paper_rect("a4")
    where = rect + (54, 54, -54, -54)
    more = True
    while more:
        dev = writer.begin_page(rect)
        more, _ = story.place(where)
        story.draw(dev)
        writer.end_page()
    writer.close()


@register("txt", "pdf", "Good")
def txt_to_pdf(src, out, ctx):
    text = _read_text(src)
    body = "".join(f"<p>{html.escape(p).replace(chr(10), '<br/>')}</p>"
                   for p in re.split(r"\n\s*\n", text) if p.strip())
    html_to_pdf(body or "<p></p>", out)


@register("md", "pdf", "Good")
def md_to_pdf(src, out, ctx):
    html_to_pdf(md_to_html(_read_text(src)), out)


@register("html", "pdf", "Approximate")
def html_to_pdf_file(src, out, ctx):
    body = _read_text(src)
    body = re.sub(r"(?is)<(script|style|head)\b.*?</\1>", "", body)
    html_to_pdf(body, out)
    ctx.note("page CSS and scripts ignored (install LibreOffice for higher fidelity)")
