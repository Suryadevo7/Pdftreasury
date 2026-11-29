"""Convert: registry, chaining, quality labels, and real conversions."""
import csv
import io
import os
import zipfile

import docx
import openpyxl
import pymupdf
import pytest
from PIL import Image

from app import samples
from app.core import convert as cv
from app.core.convert import office

HAS_LO = office.available()
needs_lo = pytest.mark.skipif(not HAS_LO, reason="LibreOffice is not installed")


# ---- validation of any output -------------------------------------------------
OLE = b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1"


def validate(path: str, fmt: str) -> None:
    """Raise if `path` is not a valid `fmt` file (or a ZIP of them)."""
    assert os.path.getsize(path) > 0, "empty file"
    if path.endswith(".zip"):
        with zipfile.ZipFile(path) as z:
            names = z.namelist()
            assert names
            for n in names:
                data = z.read(n)
                tmp = io.BytesIO(data)
                if fmt in cv.registry.IMAGES:
                    Image.open(tmp).verify()
                elif fmt == "csv":
                    assert list(csv.reader(io.StringIO(data.decode("utf-8-sig"))))
        return
    if fmt == "pdf":
        with pymupdf.open(path) as d:
            assert d.page_count > 0
            d[0].get_pixmap(dpi=20)
    elif fmt == "docx":
        docx.Document(path)
    elif fmt == "xlsx":
        assert openpyxl.load_workbook(path).worksheets
    elif fmt == "pptx":
        from pptx import Presentation
        assert len(Presentation(path).slides) > 0
    elif fmt in ("doc", "xls", "ppt"):
        assert open(path, "rb").read(8) == OLE
    elif fmt in ("odt", "ods", "odp"):
        with zipfile.ZipFile(path) as z:
            assert z.read("mimetype").decode().startswith("application/vnd.oasis.opendocument")
    elif fmt == "rtf":
        assert open(path, "rb").read(5) == b"{\\rtf"
    elif fmt in ("txt", "md", "html", "csv"):
        assert open(path, encoding="utf-8", errors="strict").read().strip()
    elif fmt in cv.registry.IMAGES:
        with Image.open(path) as im:
            im.verify()
    else:
        raise AssertionError(f"no validator for {fmt}")


@pytest.fixture(scope="module")
def inputs(tmp_path_factory):
    d = str(tmp_path_factory.mktemp("conv_in"))
    files = samples.make_text_files(d)
    files["docx"] = samples.make_docx(os.path.join(d, "report.docx"))
    files["xlsx"] = samples.make_xlsx(os.path.join(d, "book.xlsx"))
    files["pptx"] = samples.make_pptx(os.path.join(d, "deck.pptx"))
    files["pdf"] = samples.make_text_pdf(os.path.join(d, "doc.pdf"), 2)
    # images that contain text, so OCR routes (image -> txt/docx) have something to read
    page = Image.fromarray(samples.render_text_page(samples.make_text_pdf(os.path.join(d, "img.pdf"), 1), 150))
    for f, pil in (("png", "PNG"), ("jpg", "JPEG"), ("tiff", "TIFF"), ("webp", "WEBP"), ("heic", "HEIF")):
        files[f] = os.path.join(d, f"scan.{f}")
        page.save(files[f], pil)
    if HAS_LO:
        for src, dst in (("docx", "doc"), ("docx", "odt"), ("docx", "rtf"), ("xlsx", "xls"),
                         ("xlsx", "ods"), ("pptx", "ppt"), ("pptx", "odp")):
            files[dst] = cv.convert(files[src], dst, d).output
    return files


# ---- registry ---------------------------------------------------------------------
def test_targets_only_valid_with_quality_labels(inputs):
    routes = {r.dst: r for r in cv.targets_for(inputs["docx"])}
    assert "docx" not in routes                       # never "convert to itself"
    for want in ("pdf", "xlsx", "txt", "md", "html", "png"):
        assert want in routes, want
    for r in routes.values():
        assert r.quality in ("Exact", "Good", "Approximate")
        assert r.quality in r.label
    # images -> PDF is exact (no re-compression); chains show their path
    assert cv.targets_for(inputs["png"])[0].dst == "pdf"
    assert {r.dst: r for r in cv.targets_for(inputs["png"])}["pdf"].quality == "Exact"
    chained = [r for r in cv.targets_for(inputs["csv"]) if len(r.steps) > 1]
    assert chained and all(" via " in r.label for r in chained)


def test_detect_by_extension():
    assert cv.detect("a/b/C.DOCX") == "docx" and cv.detect("x.jpeg") == "jpg" and cv.detect("x.zip") is None


# ---- specific converters ------------------------------------------------------------
def test_docx_xlsx_round_trip_with_two_tables(inputs, tmp_path):
    r = cv.convert(inputs["docx"], "xlsx", str(tmp_path))
    wb = openpyxl.load_workbook(r.output)
    assert wb.sheetnames == ["Table 1", "Table 2", "Text"]
    t1 = wb["Table 1"]
    assert [c.value for c in t1[1]] == ["Item", "Quantity", "Price"]
    assert all(c.font.bold for c in t1[1])                       # bold header kept
    assert t1["B2"].value == 10 and t1["C2"].value == 12.5        # numbers are numbers
    assert any(str(m) == "A4:B4" for m in t1.merged_cells.ranges)   # merged cell kept
    texts = [row[0].value for row in wb["Text"].iter_rows()]
    assert "Please review the summary below before the meeting." in texts
    assert any("merged" in n for n in r.report)
    # and back
    back = cv.convert(r.output, "docx", str(tmp_path))
    d = docx.Document(back.output)
    assert len(d.tables) == 3                                     # two tables + the Text sheet
    assert d.tables[0].cell(0, 0).text == "Item"
    assert d.tables[0].cell(0, 0).paragraphs[0].runs[0].bold
    assert d.tables[0].cell(1, 2).text == "12.5"


def test_xlsx_to_docx_three_sheets(inputs, tmp_path):
    r = cv.convert(inputs["xlsx"], "docx", str(tmp_path))
    d = docx.Document(r.output)
    headings = [p.text for p in d.paragraphs if p.style.name.startswith("Heading")]
    assert headings == ["Sheet 1", "Sheet 2", "Sheet 3"]
    assert len(d.tables) == 3
    t = d.tables[0]
    assert t.cell(0, 0).text == "Name" and t.cell(0, 0).paragraphs[0].runs[0].bold
    assert t.cell(1, 1).text == "1,234.50"          # "#,##0.00"
    assert t.cell(1, 2).text == "10%"               # "0%"
    assert t.cell(1, 3).text == "2026-01-01"        # "yyyy-mm-dd"
    assert any("formula" in n for n in r.report)


def test_xlsx_to_docx_wide_sheet_goes_landscape(tmp_path):
    wb = openpyxl.Workbook()
    ws = wb.active
    ws.append([f"Col {i}" for i in range(25)])
    ws.append(list(range(25)))
    p = str(tmp_path / "wide.xlsx")
    wb.save(p)
    r = cv.convert(p, "docx", str(tmp_path))
    from docx.enum.section import WD_ORIENT
    assert docx.Document(r.output).sections[0].orientation == WD_ORIENT.LANDSCAPE
    assert any("wider than 20 columns" in n for n in r.report)


def test_pdf_to_docx_text(inputs, tmp_path):
    r = cv.convert(inputs["pdf"], "docx", str(tmp_path))
    text = "\n".join(p.text for p in docx.Document(r.output).paragraphs)
    assert "Sample Document - Page 1" in text and "Sample Document - Page 2" in text


def test_scanned_pdf_to_docx_uses_ocr(inputs, tmp_path):
    from app.core.quality import tesseract_available
    if not tesseract_available():
        pytest.skip("Tesseract not installed")
    scan = cv.convert(inputs["png"], "pdf", str(tmp_path)).output       # image-only PDF
    r = cv.convert(scan, "docx", str(tmp_path))
    text = " ".join(p.text for p in docx.Document(r.output).paragraphs)
    assert "Sample Document" in text
    assert any("OCR" in n for n in r.report)


def test_pdf_to_xlsx_tables(tmp_path):
    doc = pymupdf.open()
    page = doc.new_page()
    rows = [("Item", "Qty"), ("Pen", "10"), ("Book", "2")]
    for i, (a, b) in enumerate(rows):
        y = 100 + i * 20
        page.insert_text((80, y), a)
        page.insert_text((230, y), b)
        page.draw_line((70, y - 15), (300, y - 15))
    page.draw_line((70, 145), (300, 145))
    for x in (70, 200, 300):
        page.draw_line((x, 85), (x, 145))
    p = str(tmp_path / "table.pdf")
    doc.save(p)
    r = cv.convert(p, "xlsx", str(tmp_path))
    ws = openpyxl.load_workbook(r.output).worksheets[0]
    values = [[c for c in row if c is not None] for row in ws.iter_rows(values_only=True)]
    assert ["Pen", 10] in values and ["Book", 2] in values


def test_pdf_to_images_zip_and_pptx(inputs, tmp_path):
    r = cv.convert(inputs["pdf"], "png", str(tmp_path))
    assert r.output.endswith(".zip")                 # 2 pages -> 2 images
    with zipfile.ZipFile(r.output) as z:
        assert len(z.namelist()) == 2
    p = cv.convert(inputs["pdf"], "pptx", str(tmp_path))
    from pptx import Presentation
    prs = Presentation(p.output)
    assert len(prs.slides) == 2
    assert "Sample Document" in prs.slides[0].notes_slide.notes_text_frame.text


def test_csv_xlsx_and_text_formats(inputs, tmp_path):
    x = cv.convert(inputs["csv"], "xlsx", str(tmp_path))
    ws = openpyxl.load_workbook(x.output).active
    assert [c.value for c in ws[3]] == ["Bob", 3400.5]
    back = cv.convert(x.output, "csv", str(tmp_path))
    assert "Bob,3400.5" in open(back.output, encoding="utf-8-sig").read()
    md = cv.convert(inputs["md"], "docx", str(tmp_path))
    d = docx.Document(md.output)
    assert d.paragraphs[0].style.name == "Heading 1"
    assert any(r.bold for p in d.paragraphs for r in p.runs if r.text == "bold")
    assert len(d.tables) == 1
    html = cv.convert(inputs["html"], "docx", str(tmp_path))
    assert docx.Document(html.output).tables[0].cell(1, 1).text == "2.50"
    pdf = cv.convert(inputs["md"], "pdf", str(tmp_path))
    with pymupdf.open(pdf.output) as dd:
        assert "Project" in dd[0].get_text()


def test_pptx_to_docx(inputs, tmp_path):
    r = cv.convert(inputs["pptx"], "docx", str(tmp_path))
    d = docx.Document(r.output)
    text = "\n".join(p.text for p in d.paragraphs)
    assert "Slide 1: Project status" in text and "Budget approved" in text
    assert len(d.tables) == 1 and d.tables[0].cell(1, 1).text == "1200"


@needs_lo
def test_docx_to_pdf_with_libreoffice(inputs, tmp_path):
    r = cv.convert(inputs["docx"], "pdf", str(tmp_path))
    assert r.route.needs_libreoffice
    with pymupdf.open(r.output) as d:
        assert "Quarterly report" in d[0].get_text()


def test_compress_output_option(inputs, tmp_path):
    r = cv.convert(inputs["png"], "pdf", str(tmp_path), cv.Options(compress_pdf=True))
    assert any("compressed" in n for n in r.report)


def test_every_listed_pair_produces_a_valid_file(inputs, tmp_path):
    """Every target the dropdown offers, for every input format, must work."""
    failures, n = [], 0
    for src_fmt, path in sorted(inputs.items()):
        for route in cv.targets_for(path):
            n += 1
            try:
                res = cv.convert(path, route.dst, str(tmp_path / src_fmt))
                validate(res.output, route.dst)
                assert res.report
            except Exception as e:
                failures.append(f"{src_fmt}->{route.dst}: {type(e).__name__}: {str(e)[:120]}")
    print(f"{n} conversions checked")
    assert n >= (300 if HAS_LO else 100)
    assert not failures, "\n".join(failures)
