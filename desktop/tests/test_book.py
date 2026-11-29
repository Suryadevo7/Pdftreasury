"""Book mode: unlimited, disk-backed, continuous scanning."""
import os
import random
import time

import cv2
import numpy as np
import pymupdf
import pytest

from app import samples
from app.core import bookspread, scanner
from app.core.book import BookSession
from app.core.watch import FolderWatcher

KB = 1024


def numbered_pdf(path, numbers):
    """Pages with a big 'BOOK PAGE n' title so the order can be checked."""
    doc = pymupdf.open()
    for n in numbers:
        p = doc.new_page(width=612, height=792)
        p.insert_text((72, 100), f"BOOK PAGE {n}", fontsize=40, fontname="hebo")
        r = random.Random(n)
        y = 150
        for line in samples._paragraphs(r, 30, 92):
            p.insert_text((72, y), line, fontsize=11, fontname="tiro")
            y += 15.4
    doc.save(path)
    return path


def _fingerprint(img_rgb_or_gray) -> np.ndarray:
    g = scanner.to_gray(img_rgb_or_gray)
    g = cv2.resize(g, (85, 110), interpolation=cv2.INTER_AREA).astype(np.float32)
    g -= g.mean()
    return g / (np.linalg.norm(g) + 1e-6)


def _page_order(pdf_data: bytes, refs: list[np.ndarray]) -> list[int]:
    """For each output page, the index of the most similar reference page."""
    out = []
    with pymupdf.open(stream=pdf_data, filetype="pdf") as d:
        for page in d:
            pix = page.get_pixmap(dpi=40, colorspace=pymupdf.csGRAY)
            img = np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width)
            f = _fingerprint(img)
            out.append(int(np.argmax([float((f * r).sum()) for r in refs])))
    return out


def test_twenty_pages_in_three_batches_one_pdf_in_order(tmp_path):
    batches = [range(1, 8), range(8, 15), range(15, 21)]
    files = [numbered_pdf(str(tmp_path / f"batch{i}.pdf"), b) for i, b in enumerate(batches)]
    refs = []
    for f in files:
        with pymupdf.open(f) as d:
            for p in d:
                pix = p.get_pixmap(dpi=40, colorspace=pymupdf.csGRAY)
                refs.append(_fingerprint(np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width)))
    s = BookSession.create(str(tmp_path / "My book"))
    s.add_files([files[0]])
    s.scan_pending()                                # scanned before the next batch arrives
    s.add_files([files[1]])
    s.add_files([files[2]])                         # appended, nothing replaced
    assert len(s.pages) == 20
    r = s.finish(target_kb=600)
    assert r.ok and r.size <= 600 * KB
    with pymupdf.open(stream=r.data, filetype="pdf") as d:
        assert d.page_count == 20
    assert _page_order(r.data, refs) == list(range(20))
    # pages live on disk, not in memory
    assert len(os.listdir(os.path.join(s.data_dir, "pages"))) == 20


def test_session_save_reload_finish(tmp_path):
    src = numbered_pdf(str(tmp_path / "b.pdf"), range(1, 6))
    s = BookSession.create(str(tmp_path / "Book"), target_kb=80, budget="total")
    s.add_files([src])
    s.scan_one(s.pages[0])
    s.scan_one(s.pages[1])
    s.move(4, 0)                                    # last page to the front
    s.rotate({s.pages[1].id}, 1)
    s.set_mode({s.pages[2].id}, "gray")
    s.save()
    del s                                           # "close the app"
    s2 = BookSession.open(str(tmp_path / "Book.scanpress"))
    assert [p.index for p in s2.pages] == [4, 0, 1, 2, 3]
    assert s2.pages[1].rotation == 1 and s2.pages[2].mode == "gray"
    assert s2.target_kb == 80
    # pages 1 and 2 were scanned before closing; page 2 then changed mode -> 4 to (re)scan
    assert [p.index for p in s2.pending()] == [4, 1, 2, 3]
    s2.add_files([numbered_pdf(str(tmp_path / "c.pdf"), [6])])   # continue the book later
    r = s2.finish(target_kb=300)
    with pymupdf.open(stream=r.data, filetype="pdf") as d:
        assert d.page_count == 6
        assert d[1].rect.width > d[1].rect.height    # the rotated page is landscape


def test_per_page_budget(tmp_path):
    s = BookSession.create(str(tmp_path / "Book"))
    s.add_files([numbered_pdf(str(tmp_path / "b.pdf"), range(1, 5))])
    r = s.finish(target_kb=30, budget="per_page")
    assert r.ok and r.budget == "per_page"
    assert len(r.page_sizes) == 4 and max(r.page_sizes) <= 30 * KB
    impossible = s.finish(target_kb=4, budget="per_page")
    assert impossible.status == "too_large" and impossible.over_budget == [1, 2, 3, 4]


def test_too_large_offers_smallest_readable(tmp_path):
    s = BookSession.create(str(tmp_path / "Book"), default_mode="color")
    s.add_files([samples.make_photo_pdf(str(tmp_path / "photo.pdf"))])
    r = s.finish(target_kb=100)
    assert r.status == "too_large" and r.min_size_kb > 100
    assert r.lossy_dpi == 150 and r.quality == 40


def _spread(tmp_path):
    pages = [samples.render_text_page(samples.make_text_pdf(str(tmp_path / f"{i}.pdf"), 1, seed=i), 150)
             for i in (1, 2)]
    L, R = pages
    h, w = L.shape[:2]
    spread = np.concatenate([L, R], axis=1).astype(np.float32)
    xs = np.arange(spread.shape[1])
    curve = 40 * np.exp(-((xs - w) / (0.25 * w)) ** 2)            # page curl at the spine
    mx = np.tile(xs.astype(np.float32), (h, 1))
    my = (np.arange(h).reshape(-1, 1) - curve.reshape(1, -1)).astype(np.float32)
    img = cv2.remap(spread, mx, my, cv2.INTER_LINEAR, borderValue=(255, 255, 255))
    img *= (1 - 0.55 * np.exp(-((xs - w) / (0.04 * w)) ** 2)).reshape(1, -1, 1)   # gutter shadow
    return np.clip(img, 0, 255).astype(np.uint8), L, R, w


def test_spread_split_left_right_in_order(tmp_path):
    img, L, R, w = _spread(tmp_path)
    x, conf = bookspread.find_gutter(img)
    assert abs(x - w) < w * 0.02 and conf > 0.5
    left, right, _ = bookspread.split_spread(img)
    fl, fr = _fingerprint(left), _fingerprint(right)
    rl, rr = _fingerprint(L), _fingerprint(R)
    assert (fl * rl).sum() > (fl * rr).sum() and (fr * rr).sum() > (fr * rl).sum()
    # curl flattened
    before = bookspread.estimate_curl(scanner.to_gray(right))
    after = bookspread.estimate_curl(scanner.to_gray(bookspread.dewarp(right)))
    assert before is not None and np.abs(before).max() > 20
    assert after is None or np.abs(after).max() < 0.5 * np.abs(before).max()


def test_two_pages_per_photo_in_a_session(tmp_path):
    img, *_ = _spread(tmp_path)
    p = str(tmp_path / "spread.png")
    cv2.imwrite(p, cv2.cvtColor(img, cv2.COLOR_RGB2BGR))
    s = BookSession.create(str(tmp_path / "Book"), two_per_photo=True)
    s.add_files([p])
    assert [pg.half for pg in s.pages] == ["L", "R"]
    s.scan_pending()
    assert all(pg.status == "scanned" for pg in s.pages)
    r = s.finish(target_kb=200)
    with pymupdf.open(stream=r.data, filetype="pdf") as d:
        assert d.page_count == 2


def test_watch_folder_appends_new_images(tmp_path):
    folder = tmp_path / "phone"
    folder.mkdir()
    (folder / "old.jpg").write_bytes(b"x")          # existing files are ignored
    s = BookSession.create(str(tmp_path / "Book"))
    got = []
    w = FolderWatcher(str(folder), lambda p: (got.append(p), s.add_files([p]))).start()
    try:
        img = samples.render_text_page(samples.make_text_pdf(str(tmp_path / "t.pdf"), 1), 100)
        for i in range(3):
            cv2.imwrite(str(folder / f"IMG_{i}.jpg"), img)
            time.sleep(0.3)
        end = time.time() + 20
        while len(got) < 3 and time.time() < end:
            time.sleep(0.1)
    finally:
        w.stop()
    assert [os.path.basename(g) for g in got] == ["IMG_0.jpg", "IMG_1.jpg", "IMG_2.jpg"]
    assert len(s.pages) == 3


def test_add_webcam_frame(tmp_path):
    s = BookSession.create(str(tmp_path / "Book"))
    frame = samples.render_text_page(samples.make_text_pdf(str(tmp_path / "t.pdf"), 1), 100)
    s.add_image(frame)
    s.add_image(frame)
    assert len(s.pages) == 2 and all(p.kind == "image" for p in s.pages)
    s.scan_pending()
    assert all(p.status == "scanned" for p in s.pages)


@pytest.mark.skipif(not os.environ.get("SCANPRESS_BIG_BOOK"), reason="set SCANPRESS_BIG_BOOK=1 for the 200-page run")
def test_200_pages_low_memory(tmp_path):
    import resource
    src = numbered_pdf(str(tmp_path / "big.pdf"), range(1, 201))
    s = BookSession.create(str(tmp_path / "Big"))
    s.add_files([src])
    s.scan_pending()
    r = s.finish(target_kb=200 * 25, budget="total")
    with pymupdf.open(stream=r.data, filetype="pdf") as d:
        assert d.page_count == 200
    assert resource.getrusage(resource.RUSAGE_SELF).ru_maxrss < 1_500_000   # KB
