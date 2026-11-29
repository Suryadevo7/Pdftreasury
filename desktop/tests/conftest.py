import os
import sys

import pymupdf
import pytest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)

from app import samples  # noqa: E402


@pytest.fixture(scope="session")
def sample_dir(tmp_path_factory):
    d = tmp_path_factory.mktemp("samples")
    files = samples.make_all(str(d))
    # mixed document: text page + photo page (for the "drop pages" path)
    mixed = os.path.join(str(d), "mixed.pdf")
    out = pymupdf.open()
    for name in ("text_1page", "photo_page"):
        with pymupdf.open(files[name]) as src:
            out.insert_pdf(src)
    out.save(mixed, deflate=True)
    out.close()
    files["mixed"] = mixed
    return files


@pytest.fixture
def out_dir(tmp_path):
    return str(tmp_path)
