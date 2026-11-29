"""Generate sample inputs: text PDFs, a photo-heavy PDF and a fake phone photo.

Used by the test-suite, the --selftest CLI flag and tools/make_samples.py.
"""
from __future__ import annotations

import os
import random

import cv2
import numpy as np
import pymupdf
from PIL import Image

WORDS = ("the quick brown fox jumps over lazy dog invoice payment total amount "
         "contract agreement section clause party date signature account number "
         "address customer service delivery order quantity price tax receipt "
         "report summary analysis result period annual quarterly budget review "
         "approval manager department office meeting schedule project status").split()


def _paragraphs(rng: random.Random, n_lines: int, width: int = 88) -> list[str]:
    lines, cur = [], ""
    while len(lines) < n_lines:
        w = rng.choice(WORDS)
        if rng.random() < 0.08:
            w = str(rng.randint(10, 99999))
        if len(cur) + len(w) + 1 > width:
            lines.append(cur)
            cur = w.capitalize() if rng.random() < 0.2 else w
        else:
            cur = (cur + " " + w).strip()
    return lines


def make_text_pdf(path: str, pages: int = 1, seed: int = 1, font_size: float = 11,
                  fontname: str = "tiro", chars_per_line: int = 92,
                  lines_per_paragraph: int = 6) -> str:
    """A Letter-size typed document (11pt serif, 1in margins, paragraphs)
    with a real text layer. Use lines_per_paragraph=0 for a solid wall of text."""
    rng = random.Random(seed)
    doc = pymupdf.open()
    lh = font_size * 1.4
    for p in range(pages):
        page = doc.new_page(width=612, height=792)
        page.insert_text((72, 80), f"Sample Document - Page {p + 1}", fontsize=16, fontname="hebo")
        y, n = 115.0, 0
        lines = _paragraphs(rng, 200, chars_per_line)
        while y < 792 - 72:
            page.insert_text((72, y), lines[n], fontsize=font_size, fontname=fontname)
            y += lh
            n += 1
            if lines_per_paragraph and n % lines_per_paragraph == 0:
                y += lh
    doc.set_metadata({"title": "Sample", "author": "ScanPress test", "producer": "sample-gen"})
    doc.save(path)
    doc.close()
    return path


def synthetic_photo(w: int, h: int, seed: int = 7) -> np.ndarray:
    """A detailed 'photograph': multi-scale texture, gradients and edges, so it
    compresses like a real photo (badly)."""
    rng = np.random.default_rng(seed)
    img = np.zeros((h, w, 3), np.float32)
    for scale, amp in ((64, 90), (16, 50), (4, 40), (2, 35), (1, 40)):
        sw, sh = max(2, w // scale), max(2, h // scale)
        noise = rng.random((sh, sw, 3)).astype(np.float32)
        img += cv2.resize(noise, (w, h), interpolation=cv2.INTER_CUBIC) * amp
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    img[..., 0] += 60 * np.sin(xx / 37.0) * np.cos(yy / 53.0)
    img[..., 2] += 50 * (yy / h)
    for _ in range(40):
        c = tuple(int(v) for v in rng.integers(0, 255, 3))
        cv2.circle(img, (int(rng.integers(0, w)), int(rng.integers(0, h))),
                   int(rng.integers(10, max(11, w // 8))), c, int(rng.integers(2, 8)))
    return np.clip(img, 0, 255).astype(np.uint8)


def make_photo_pdf(path: str, seed: int = 7) -> str:
    """A page that is one big, detailed photograph (~300 DPI)."""
    photo = synthetic_photo(2400, 3000, seed)
    tmp = path + ".src.png"
    Image.fromarray(photo).save(tmp)
    doc = pymupdf.open()
    page = doc.new_page(width=612, height=792)
    page.insert_image(pymupdf.Rect(18, 18, 594, 774), filename=tmp)
    doc.save(path, deflate=True)
    doc.close()
    os.remove(tmp)
    return path


def render_text_page(path_pdf: str, dpi: int = 200) -> np.ndarray:
    with pymupdf.open(path_pdf) as d:
        z = dpi / 72
        pix = d[0].get_pixmap(matrix=pymupdf.Matrix(z, z), alpha=False)
        return np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, 3).copy()


def make_phone_photo(path: str, seed: int = 3, size=(3024, 4032)) -> tuple[str, np.ndarray]:
    """Fake phone photo: a document page, perspective-warped onto a dark
    textured table with a soft shadow. Returns (path, true corners TL,TR,BR,BL)."""
    rng = np.random.default_rng(seed)
    W, H = size
    tmp_pdf = path + ".src.pdf"
    make_text_pdf(tmp_pdf, 1, seed=seed)
    page = render_text_page(tmp_pdf, 220)
    os.remove(tmp_pdf)
    ph, pw = page.shape[:2]
    # table background
    bg = synthetic_photo(W, H, seed + 10).astype(np.float32) * 0.35 + 30
    corners = np.array([[W * 0.16, H * 0.12], [W * 0.86, H * 0.15],
                        [W * 0.92, H * 0.88], [W * 0.10, H * 0.85]], np.float32)
    corners += rng.normal(0, 15, corners.shape).astype(np.float32)
    src = np.array([[0, 0], [pw - 1, 0], [pw - 1, ph - 1], [0, ph - 1]], np.float32)
    m = cv2.getPerspectiveTransform(src, corners)
    warped = cv2.warpPerspective(page, m, (W, H), flags=cv2.INTER_LINEAR)
    mask = cv2.warpPerspective(np.full((ph, pw), 255, np.uint8), m, (W, H)) > 128
    out = bg.copy()
    out[mask] = warped[mask].astype(np.float32)
    # uneven lighting: a shadow falling across the page
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    shade = 0.55 + 0.45 * np.clip((xx + 0.6 * yy) / (W + 0.6 * H) * 1.6, 0, 1)
    out *= shade[..., None]
    out = np.clip(out + rng.normal(0, 3, out.shape), 0, 255).astype(np.uint8)
    Image.fromarray(out).save(path, quality=92)
    return path, corners


def make_all(folder: str) -> dict[str, str]:
    os.makedirs(folder, exist_ok=True)
    out = {
        "text_1page": make_text_pdf(os.path.join(folder, "text_1page.pdf"), 1, seed=1),
        "text_5page": make_text_pdf(os.path.join(folder, "text_5page.pdf"), 5, seed=2),
        "text_dense": make_text_pdf(os.path.join(folder, "text_dense.pdf"), 1, seed=4,
                                    font_size=10, fontname="helv", chars_per_line=95,
                                    lines_per_paragraph=0),
        "photo_page": make_photo_pdf(os.path.join(folder, "photo_page.pdf")),
    }
    out["phone_photo"] = make_phone_photo(os.path.join(folder, "phone_photo.jpg"))[0]
    return out


# ---------------------------------------------------------------------------
# Office samples (Convert / Translate tests)
# ---------------------------------------------------------------------------
def make_docx(path: str, text: str = "Quarterly report", tables: int = 2) -> str:
    """Heading, a paragraph with bold text, and `tables` tables (bold header
    row, numbers, one merged cell)."""
    import docx
    d = docx.Document()
    d.add_heading(text, level=1)
    p = d.add_paragraph("The total amount is ")
    p.add_run("important").bold = True
    p.add_run(" and the payment is due next month.")
    d.add_paragraph("Please review the summary below before the meeting.")
    for t_i in range(tables):
        t = d.add_table(rows=4, cols=3)
        t.style = "Table Grid"
        heads = ["Item", "Quantity", "Price"]
        for c, h in enumerate(heads):
            t.cell(0, c).paragraphs[0].add_run(h).bold = True
        for r in range(1, 4):
            t.cell(r, 0).text = f"Product {t_i * 3 + r}"
            t.cell(r, 1).text = str(r * 10)
            t.cell(r, 2).text = f"{r * 12.5:.2f}"
        t.cell(3, 0).merge(t.cell(3, 1))       # merged cell
        d.add_paragraph(f"Table {t_i + 1} lists the orders.")
    d.save(path)
    return path


def make_xlsx(path: str, sheets: int = 3) -> str:
    import datetime as _dt
    import openpyxl
    from openpyxl.styles import Font
    wb = openpyxl.Workbook()
    wb.remove(wb.active)
    for s in range(sheets):
        ws = wb.create_sheet(f"Sheet {s + 1}")
        ws.append(["Name", "Amount", "Share", "Date"])
        for c in ws[1]:
            c.font = Font(bold=True)
        for r in range(1, 6):
            ws.append([f"Customer {r}", 1234.5 * r, r / 10, _dt.date(2026, r, 1)])
            ws.cell(r + 1, 2).number_format = "#,##0.00"
            ws.cell(r + 1, 3).number_format = "0%"
            ws.cell(r + 1, 4).number_format = "yyyy-mm-dd"
        ws["A7"] = "Total"
        ws["A7"].font = Font(bold=True)
        ws["B7"] = "=SUM(B2:B6)"
        ws.merge_cells("C7:D7")
        ws.column_dimensions["A"].width = 18
    wb.save(path)
    return path


def make_pptx(path: str) -> str:
    from pptx import Presentation
    from pptx.util import Inches
    prs = Presentation()
    s = prs.slides.add_slide(prs.slide_layouts[1])
    s.shapes.title.text = "Project status"
    body = s.placeholders[1].text_frame
    body.text = "Budget approved for the next quarter"
    body.add_paragraph().text = "Delivery planned in March"
    s2 = prs.slides.add_slide(prs.slide_layouts[5])
    s2.shapes.title.text = "Numbers"
    tbl = s2.shapes.add_table(3, 2, Inches(1), Inches(2), Inches(6), Inches(1.5)).table
    for r, (a, b) in enumerate([("Item", "Cost"), ("Design", "1200"), ("Build", "3400")]):
        tbl.cell(r, 0).text, tbl.cell(r, 1).text = a, b
    prs.save(path)
    return path


def make_text_files(folder: str) -> dict[str, str]:
    os.makedirs(folder, exist_ok=True)
    out = {}
    out["txt"] = os.path.join(folder, "notes.txt")
    with open(out["txt"], "w", encoding="utf-8") as f:
        f.write("Meeting notes\n\nThe budget was approved.\nDelivery is planned for March.\n")
    out["md"] = os.path.join(folder, "readme.md")
    with open(out["md"], "w", encoding="utf-8") as f:
        f.write("# Project\n\nSome **bold** and *italic* text.\n\n- one\n- two\n\n"
                "| Item | Cost |\n|---|---|\n| Design | 1200 |\n")
    out["html"] = os.path.join(folder, "page.html")
    with open(out["html"], "w", encoding="utf-8") as f:
        f.write("<html><body><h1>Invoice</h1><p>Total <b>amount</b> due.</p>"
                "<table><tr><th>Item</th><th>Price</th></tr><tr><td>Pen</td><td>2.50</td></tr></table>"
                "</body></html>")
    out["csv"] = os.path.join(folder, "data.csv")
    with open(out["csv"], "w", encoding="utf-8", newline="") as f:
        f.write("name,amount\nAlice,1200\nBob,3400.5\n")
    return out
