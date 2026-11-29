"""Compress-only, Merge and Split."""
import os
import zipfile

import pikepdf
import pymupdf
import pytest

from app import samples
from app.core import pdfops
from app.core.pdfcompress import PRESETS, compress_pdf

KB = 1024


# ---- Compress PDF (no scan step) ---------------------------------------------
def test_compress_text_pdf_keeps_text_and_fonts(sample_dir):
    src = sample_dir["text_5page"]
    r = compress_pdf(src, target_kb=100)
    assert r.ok and r.size <= 100 * KB
    assert r.size <= os.path.getsize(src)
    with pymupdf.open(src) as a, pymupdf.open(stream=r.data, filetype="pdf") as b:
        assert b.page_count == a.page_count
        for pa, pb in zip(a, b):
            assert pb.get_text() == pa.get_text()          # vector text untouched
            assert len(pb.get_fonts()) >= 1                # fonts still embedded/used
    with pikepdf.open(__import__("io").BytesIO(r.data)) as pdf:
        assert "/Info" not in pdf.trailer and "/Metadata" not in pdf.Root
    assert b"/ObjStm" in r.data


def test_compress_image_heavy_pdf(sample_dir):
    src = sample_dir["mixed"]              # text page + a 19 MB photo page
    orig = os.path.getsize(src)
    # fixed presets
    bal = compress_pdf(src, dpi=PRESETS["balanced"].dpi, quality=PRESETS["balanced"].quality)
    high = compress_pdf(src, dpi=PRESETS["high"].dpi, quality=PRESETS["high"].quality)
    assert bal.ok and high.ok and bal.size < high.size < orig / 5
    assert bal.images_recompressed == 1
    # target search: highest quality that fits, keeping the text page as text
    r = compress_pdf(src, target_kb=400)
    assert r.ok and r.size <= 400 * KB
    assert r.dpi >= 150 and r.quality >= 40
    with pymupdf.open(stream=r.data, filetype="pdf") as d:
        assert "Sample Document" in d[0].get_text()
        img = d[1].get_image_info()[0]
        px_per_in = img["width"] / (pymupdf.Rect(img["bbox"]).width / 72)
        assert px_per_in <= r.dpi + 1                      # downsampled to the chosen DPI
    # impossible target -> smallest readable size, at the floor
    tiny = compress_pdf(src, target_kb=50)
    assert tiny.status == "too_large" and tiny.dpi == 150 and tiny.quality == 40
    assert tiny.min_size_kb > 50
    assert any("smallest readable size" in n for n in tiny.notes)


# ---- Merge ----------------------------------------------------------------------
def _titles(data: bytes) -> list[str]:
    with pymupdf.open(stream=data, filetype="pdf") as d:
        return [p.get_text().splitlines()[0] for p in d]


def test_merge_three_pdfs_with_reordering(tmp_path):
    a = samples.make_text_pdf(str(tmp_path / "a.pdf"), 3, seed=1)
    b = samples.make_text_pdf(str(tmp_path / "b.pdf"), 2, seed=2)
    c = samples.make_text_pdf(str(tmp_path / "c.pdf"), 1, seed=3)
    with pymupdf.open(a) as d:                 # a link that must survive the merge
        d[0].insert_link({"kind": pymupdf.LINK_URI, "from": pymupdf.Rect(72, 60, 300, 90),
                          "uri": "https://example.com"})
        d.save(str(tmp_path / "a2.pdf"))
    a = str(tmp_path / "a2.pdf")
    # file order c, a, b ; inside a: pages 3,1,2 ; b page 2 rotated
    refs = [pdfops.PageRef(c, 0), pdfops.PageRef(a, 2), pdfops.PageRef(a, 0), pdfops.PageRef(a, 1),
            pdfops.PageRef(b, 0), pdfops.PageRef(b, 1, 90)]
    out = str(tmp_path / "merged.pdf")
    data = pdfops.merge(refs, out)
    assert os.path.exists(out)
    titles = _titles(data)
    assert titles == ["Sample Document - Page 1", "Sample Document - Page 3", "Sample Document - Page 1",
                      "Sample Document - Page 2", "Sample Document - Page 1", "Sample Document - Page 2"]
    with pymupdf.open(stream=data, filetype="pdf") as m:
        assert m.page_count == 6
        assert m[5].rotation == 90 and m[0].rotation == 0
        assert any(l.get("uri") == "https://example.com" for l in m[2].get_links())   # a p1 kept its link
        assert len(m[2].get_text()) > 1000                                           # text, not an image


def test_merge_images_become_pages(tmp_path):
    a = samples.make_text_pdf(str(tmp_path / "a.pdf"), 1)
    photo, _ = samples.make_phone_photo(str(tmp_path / "p.jpg"))
    data = pdfops.merge([pdfops.PageRef(photo, 0), pdfops.PageRef(a, 0)])
    with pymupdf.open(stream=data, filetype="pdf") as m:
        assert m.page_count == 2
        assert m[0].get_images() and len(m[1].get_text()) > 100
        w, h = m[0].rect.width, m[0].rect.height
        assert max(w, h) == pytest.approx(11.69 * 72, rel=0.01)       # sized like a page


# ---- Split -----------------------------------------------------------------------
def test_split_ranges_1_3_and_5(tmp_path):
    src = samples.make_text_pdf(str(tmp_path / "doc.pdf"), 6)
    files = pdfops.split(src, "ranges", str(tmp_path / "parts"), ranges="1-3,5")
    assert [os.path.basename(f) for f in files] == ["doc_p1-3.pdf", "doc_p5.pdf"]
    with pymupdf.open(files[0]) as d:
        assert [p.get_text().splitlines()[0] for p in d] == [f"Sample Document - Page {i}" for i in (1, 2, 3)]
    with pymupdf.open(files[1]) as d:
        assert d.page_count == 1 and d[0].get_text().startswith("Sample Document - Page 5")
    z = pdfops.package(files, str(tmp_path), "doc_split")
    assert z.endswith(".zip")
    with zipfile.ZipFile(z) as zf:
        assert sorted(zf.namelist()) == ["doc_p1-3.pdf", "doc_p5.pdf"]


def test_split_other_modes(tmp_path):
    src = samples.make_text_pdf(str(tmp_path / "doc.pdf"), 5)
    assert len(pdfops.split(src, "pages", str(tmp_path / "a"))) == 5
    parts = pdfops.split(src, "every", str(tmp_path / "b"), every=2)
    assert [pymupdf.open(p).page_count for p in parts] == [2, 2, 1]
    one = pdfops.split(src, "pick", str(tmp_path / "c"), picked=[4, 1])
    assert len(one) == 1
    with pymupdf.open(one[0]) as d:
        assert [p.get_text().splitlines()[0][-1] for p in d] == ["2", "5"]
    assert pdfops.package(one, str(tmp_path / "c"), "x") == one[0]      # single file: no zip


@pytest.mark.parametrize("text,msg", [
    ("", "Enter page ranges"), ("2-x", "is not a page or range"), ("0", "start at 1"),
    ("12", "only has 10 page"), ("5-3", "goes backwards"),
])
def test_range_errors_are_clear(text, msg):
    with pytest.raises(pdfops.RangeError, match=msg):
        pdfops.parse_ranges(text, 10)


def test_range_syntax():
    assert pdfops.parse_ranges("1-3, 5, 8-10", 10) == [[0, 1, 2], [4], [7, 8, 9]]
    assert pdfops.parse_ranges("9-end", 10) == [[8, 9]]
