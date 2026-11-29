"""Regenerate core/src/test/resources/golden: bi-level PNGs + the JBIG2 streams the
desktop (Python) encoder produces for them. The Kotlin encoder must match byte for byte."""
import os
import sys
import tempfile

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "desktop"))
from app import jbig2, samples  # noqa: E402
from app.models import open_document  # noqa: E402

OUT = os.path.join(HERE, "..", "core", "src", "test", "resources", "golden")
os.makedirs(OUT, exist_ok=True)
rng = np.random.default_rng(42)
cases = {
    "random_dense": rng.random((50, 61)) >= 0.5,
    "random_sparse": rng.random((200, 333)) >= 0.02,
    "blank": np.ones((40, 37), bool),
}
with tempfile.TemporaryDirectory() as td:
    pdf = samples.make_text_pdf(os.path.join(td, "t.pdf"), 1, seed=9)
    cases["text_page_150dpi"] = open_document(pdf).pages[0].scan().render(150)
for name, white in cases.items():
    Image.fromarray(white.astype(np.uint8) * 255).save(os.path.join(OUT, name + ".png"))
    for tpgd in (True, False):
        with open(os.path.join(OUT, f"{name}.tpgd{int(tpgd)}.jb2"), "wb") as f:
            f.write(jbig2.encode_pdf_stream(white, tpgd))
print(sorted(os.listdir(OUT)))
