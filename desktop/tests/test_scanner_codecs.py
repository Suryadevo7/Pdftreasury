"""Unit tests for the scan steps and the encoders."""
import numpy as np
import pymupdf
import pytest

from app import compressor, jbig2, scanner
from app.compressor import CompressSettings
from app.models import open_document
from app.pdf_io import EncodedPage, build_pdf
from app import samples


# ---- scanner ---------------------------------------------------------------
def test_photo_corner_detection(tmp_path):
    path, truth = samples.make_phone_photo(str(tmp_path / "p.jpg"))
    doc = open_document(path)
    p = doc.pages[0]
    assert p.corners_found
    err = np.abs(p.corners - scanner.order_corners(truth)).max()
    assert err < 30, err          # within ~1% of a 3000px photo


def test_corner_detection_falls_back_to_full_image():
    flat = np.full((400, 300, 3), 128, np.uint8)
    corners, found = scanner.detect_document_corners(flat)
    assert not found
    assert np.allclose(corners, scanner.full_image_corners(flat))


@pytest.mark.parametrize("angle", [2.5, -4.0])
def test_deskew_recovers_angle(sample_dir, angle):
    raw, _, _ = open_document(sample_dir["text_1page"]).pages[0].raw()
    tilted = scanner.rotate_bound(raw, angle)
    est = scanner.estimate_skew(scanner.to_gray(tilted))
    assert est == pytest.approx(-angle, abs=0.3)


def test_shadow_removal_flattens_background():
    h, w = 600, 500
    grad = np.tile(np.linspace(90, 250, w, dtype=np.float32), (h, 1))
    img = grad.astype(np.uint8)
    img[200:210, 50:450] = (img[200:210, 50:450] * 0.2).astype(np.uint8)  # a text line
    out = scanner.remove_shadows(img)
    bg = np.delete(out, np.s_[190:220], axis=0)
    assert bg.std() < 8 and bg.mean() > 235           # background is flat & white
    assert out[200:210, 60:440].mean() < 120          # the "text" is still dark


def test_scan_modes_output_types(sample_dir):
    page = open_document(sample_dir["text_1page"]).pages[0]
    raw, dpi, _ = page.raw()
    bw = scanner.scan_page(raw, scanner.ScanMode.BW, dpi).render()
    gray = scanner.scan_page(raw, scanner.ScanMode.GRAY, dpi).render()
    color = scanner.scan_page(raw, scanner.ScanMode.COLOR, dpi).render()
    assert bw.dtype == bool and bw.ndim == 2
    assert gray.dtype == np.uint8 and gray.ndim == 2
    assert color.dtype == np.uint8 and color.shape[2] == 3
    assert 0.01 < (~bw).mean() < 0.2                  # some ink, mostly paper


def test_never_upscale(tmp_path):
    """A small low-resolution photo must not be enlarged."""
    from PIL import Image
    small = np.full((500, 380, 3), 255, np.uint8)
    small[100:110, 40:340] = 0
    path = str(tmp_path / "small.png")
    Image.fromarray(small).save(path)
    doc = open_document(path, detect_corners=False)
    s = doc.pages[0].scan()
    assert s.base.shape[0] <= 500 and s.base.shape[1] <= 380
    r = compressor.compress_pages(doc.pages, CompressSettings())
    for p in r.pages:
        assert p.dpi <= s.dpi + 1e-6
    with pymupdf.open(stream=r.data, filetype="pdf") as d:
        info = d[0].get_images(full=True)[0]
        assert info[2] <= 380 and info[3] <= 500


# ---- encoders --------------------------------------------------------------
def _decode_bilevel(ep):
    with pymupdf.open(stream=build_pdf([ep]), filetype="pdf") as d:
        pix = pymupdf.Pixmap(d, d[0].get_images(full=True)[0][0])
        if pix.n != 1:
            pix = pymupdf.Pixmap(pymupdf.csGRAY, pix)
        return np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width) > 127


@pytest.mark.parametrize("seed,shape,density", [
    (0, (37, 40), 0.5), (1, (200, 333), 0.05), (2, (321, 517), 0.002), (3, (64, 64), 0.0),
])
@pytest.mark.parametrize("tpgd", [True, False])
def test_jbig2_lossless_roundtrip(seed, shape, density, tpgd):
    rng = np.random.default_rng(seed)
    white = rng.random(shape) >= density
    data = jbig2.encode_pdf_stream(white, tpgd)
    ep = EncodedPage("jbig2", data, shape[1], shape[0], "gray", 72, 72, 72)
    assert np.array_equal(_decode_bilevel(ep), white)


def test_ccitt_g4_lossless_roundtrip(sample_dir):
    page = open_document(sample_dir["text_1page"]).pages[0]
    white = page.scan().render(150)
    data = compressor.encode_ccitt_g4(white)
    ep = EncodedPage("ccitt", data, white.shape[1], white.shape[0], "gray", 612, 792, 150)
    assert np.array_equal(_decode_bilevel(ep), white)


def test_jbig2_much_smaller_than_g4_on_text(sample_dir):
    white = open_document(sample_dir["text_1page"]).pages[0].scan().render(200)
    assert len(jbig2.encode_pdf_stream(white)) < 0.75 * len(compressor.encode_ccitt_g4(white))


def test_jpeg2000_only_used_when_smaller(sample_dir):
    doc = open_document(sample_dir["photo_page"], scanner.ScanMode.COLOR)
    c = compressor._PageCache(doc.pages[0], CompressSettings())
    ep = c.encode(150, 60)
    alt = c.jpx_alternative(ep)
    if alt is not None:
        assert alt.nbytes < ep.nbytes
        img = c.pixels(150)
        assert compressor.psnr(img, compressor.decode_image(alt.data)) >= \
            compressor.psnr(img, compressor.decode_image(ep.data)) - 0.25
