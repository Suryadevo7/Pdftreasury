"""Translate: detection, engines, layout-keeping document translation."""
import os

import docx
import openpyxl
import pymupdf
import pytest

from app import samples
from app.core import fonts
from app.core import translate as T
from app.core.translate import engines


@pytest.fixture(autouse=True)
def _isolated_config(tmp_path, monkeypatch):
    # translation cache in a temp dir; Argos packs are shared (download once)
    monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "cfg"))
    monkeypatch.setenv("APPDATA", str(tmp_path / "cfg"))
    shared = os.path.join(os.path.expanduser("~"), ".cache", "scanpress-test-argos")
    os.makedirs(shared, exist_ok=True)
    monkeypatch.setenv("ARGOS_PACKAGES_DIR", shared)


# ---- detection ---------------------------------------------------------------------
@pytest.mark.parametrize("text,code", [
    ("The quarterly budget was approved by the manager yesterday.", "en"),
    ("बजट को कल प्रबंधक ने मंजूरी दे दी थी।", "hi"),
    ("வரவு செலவுத் திட்டம் நேற்று மேலாளரால் அங்கீகரிக்கப்பட்டது.", "ta"),
])
def test_detect_english_hindi_tamil(text, code):
    d = T.detect(text)
    assert d.code == code and d.confidence > 0.5
    assert T.name(code) in d.label and "%" in d.label


def test_detect_mixed_document_per_paragraph():
    det = T.detect_segments(["This is a long English paragraph about the budget and the meeting.",
                             "यह बजट और बैठक के बारे में एक लंबा हिंदी अनुच्छेद है और इसे पढ़ें।", "Item"])
    assert det.overall.code == "en" and det.mixed
    assert [d.code if d else None for d in det.per_segment] == ["en", "hi", None]


def test_language_list_pins_indian_languages():
    codes = [l.code for l in T.ordered()]
    assert codes[:11] == ["hi", "ta", "ml", "te", "kn", "bn", "mr", "gu", "pa", "ur", "en"]


# ---- engines -------------------------------------------------------------------------
class FakeEngine(engines.Engine):
    """Deterministic stand-in: wraps text so tests can check placement."""
    key = "fake"

    def __init__(self):
        self.calls = 0

    def _translate(self, texts, src, tgt):
        self.calls += 1
        return [engines._keep_spaces(t, f"[{tgt}]{t.strip()}") for t in texts]


def test_cache_and_batches(tmp_path):
    e = FakeEngine()
    cache = engines.Cache(str(tmp_path / "c.sqlite3"))
    texts = [f"Sentence number {i}" for i in range(70)] + ["Sentence number 1", "123", "  "]
    out = e.translate(texts, "en", "hi", cache=cache)
    assert out[0] == "[hi]Sentence number 0" and out[-2] == "123" and out[-1] == "  "
    assert e.calls == 3                                 # 70 unique / batch 32
    e2 = FakeEngine()
    assert e2.translate(texts, "en", "hi", cache=cache) == out and e2.calls == 0   # all cached


def test_cancel_stops_translation():
    from app.core.compressor import Cancelled
    with pytest.raises(Cancelled):
        FakeEngine().translate([f"text {i}" for i in range(100)], "en", "hi", cancel=lambda: True,
                               cache=engines.Cache())


def test_online_engines_request_format(monkeypatch):
    sent = {}

    def fake_post(url, data, headers):
        sent.update(url=url, data=data, headers=headers)
        if "googleapis" in url:
            return {"data": {"translations": [{"translatedText": "नमस्ते &amp; दुनिया"}]}}
        return {"translations": [{"text": "Hallo Welt"}]}
    monkeypatch.setattr(engines, "_post_json", fake_post)
    g = engines.GoogleEngine("KEY")
    assert g._translate(["Hello & world"], "en", "hi") == ["नमस्ते & दुनिया"]
    assert "key=KEY" in sent["url"] and sent["data"]["target"] == "hi"
    dl = engines.DeepLEngine("abc:fx")
    assert dl._translate([" Hello world "], "en", "de") == [" Hallo Welt "]
    assert sent["url"].startswith("https://api-free.deepl.com") and "DeepL-Auth-Key abc:fx" in sent["headers"]["Authorization"]
    assert not dl.supports("en", "ta")


def test_api_key_never_stored_in_plain_text(monkeypatch):
    import keyring
    import keyring.backends.fail
    monkeypatch.setattr(keyring, "get_keyring", lambda: keyring.backends.fail.Keyring())
    ok, _ = engines.secure_keyring_available()
    assert not ok
    with pytest.raises(RuntimeError, match="not saved"):
        engines.save_api_key("google", "secret")


# ---- documents (fake engine: fast, offline, checks layout) ------------------------------
def test_docx_layout_kept_with_fake_engine(tmp_path):
    src = samples.make_docx(str(tmp_path / "r.docx"))
    r = T.translate(T.TranslateJob(src, "hi", "en", text_only="txt", out_dir=str(tmp_path)), FakeEngine())
    d = docx.Document(r.outputs[0])
    p = d.paragraphs[1]
    assert [(run.text, run.bold) for run in p.runs] == [
        ("[hi]The total amount is ", None), ("[hi]important", True),
        ("[hi]and the payment is due next month.", None)] or \
        [run.bold for run in p.runs if run.text] == [None, True, None]
    assert len(d.tables) == 2 and d.tables[0].cell(1, 0).text == "[hi]Product 1"
    assert d.tables[0].cell(0, 0).paragraphs[0].runs[0].bold
    assert d.tables[0].cell(1, 1).text == "10"                    # numbers untouched
    assert open(r.outputs[1], encoding="utf-8").read().startswith("[hi]Quarterly report")


def test_xlsx_only_text_cells(tmp_path):
    src = samples.make_xlsx(str(tmp_path / "b.xlsx"))
    r = T.translate(T.TranslateJob(src, "ta", "en", out_dir=str(tmp_path)), FakeEngine())
    ws = openpyxl.load_workbook(r.outputs[0]).worksheets[0]
    assert ws["A1"].value == "[ta]Name" and ws["A2"].value == "[ta]Customer 1"
    assert ws["B2"].value == 1234.5 and ws["B7"].value == "=SUM(B2:B6)"
    assert ws["D2"].value.year == 2026


def test_pptx_text_and_font_shrink(tmp_path):
    from pptx import Presentation
    src = samples.make_pptx(str(tmp_path / "s.pptx"))
    r = T.translate(T.TranslateJob(src, "hi", "en", out_dir=str(tmp_path)), FakeEngine())
    prs = Presentation(r.outputs[0])
    assert prs.slides[0].shapes.title.text == "[hi]Project status"
    assert prs.slides[1].shapes[1].table.cell(1, 0).text == "[hi]Design"
    assert any("shrunk" in n for n in r.report)


def test_pdf_translation_in_place_and_bilingual(tmp_path):
    src = samples.make_text_pdf(str(tmp_path / "t.pdf"), 1, seed=3)
    r = T.translate(T.TranslateJob(src, "hi", "en", bilingual_pdf=True, out_dir=str(tmp_path)), FakeEngine())
    with pymupdf.open(r.outputs[0]) as d:
        assert "[hi]Sample Document - Page 1" in d[0].get_text().replace("\n", " ")
    with pymupdf.open(r.outputs[1]) as b, pymupdf.open(src) as o:
        assert b[0].rect.width > 2 * o[0].rect.width               # side by side


def test_pasted_text():
    r = T.translate(T.TranslateJob(None, "hi", "en", text="First paragraph.\n\nSecond one."), FakeEngine())
    assert r.text == "[hi]First paragraph.\n\n[hi]Second one."


# ---- real offline translation (Argos EN -> HI) ---------------------------------------------
@pytest.fixture(scope="module")
def argos():
    try:
        e = engines.ArgosEngine()
        if ("en", "hi") not in e.installed_pairs():
            e.ensure_packages("en", "hi")
        return e
    except Exception as ex:   # no network on first run
        pytest.skip(f"Argos EN→HI pack unavailable: {ex}")


def _no_missing_glyphs(page) -> tuple[int, int]:
    bad = tot = 0
    for span in page.get_texttrace():
        for ch in span["chars"]:
            if chr(ch[0]).strip():
                tot += 1
                bad += ch[1] == 0                       # glyph 0 = .notdef ("tofu" box)
    return bad, tot


def test_offline_en_to_hi_docx_keeps_table_and_bold(argos, tmp_path):
    src = samples.make_docx(str(tmp_path / "r.docx"))
    r = T.translate(T.TranslateJob(src, "hi", out_dir=str(tmp_path)), argos)
    assert r.detection.overall.code == "en"
    d = docx.Document(r.outputs[0])
    dev = lambda s: any("ऀ" <= c <= "ॿ" for c in s)
    assert dev(d.paragraphs[0].text)                               # heading translated
    bold = [run for run in d.paragraphs[1].runs if run.bold]
    assert bold and dev(bold[0].text)                              # bold word stays bold, in Hindi
    assert len(d.tables) == 2
    assert d.tables[0].cell(0, 0).paragraphs[0].runs[0].bold      # bold header kept
    assert dev(d.tables[0].cell(1, 0).text) and d.tables[0].cell(1, 1).text == "10"


def test_translated_pdf_renders_devanagari_without_tofu(argos, tmp_path):
    src = samples.make_text_pdf(str(tmp_path / "t.pdf"), 1, seed=5)
    r = T.translate(T.TranslateJob(src, "hi", out_dir=str(tmp_path)), argos)
    with pymupdf.open(r.outputs[0]) as d:
        page = d[0]
        text = page.get_text()
        assert sum("ऀ" <= c <= "ॿ" for c in text) > 200
        bad, tot = _no_missing_glyphs(page)
        assert tot > 200 and bad == 0
        assert any("Devanagari" in f[3] for f in page.get_fonts())   # the bundled Noto font


def test_all_bundled_fonts_cover_their_scripts():
    from fontTools.ttLib import TTFont
    samples_by_script = {"devanagari": "नमस्ते", "tamil": "வணக்கம்", "malayalam": "നമസ്കാരം",
                         "telugu": "నమస్కారం", "kannada": "ನಮಸ್ಕಾರ", "bengali": "নমস্কার",
                         "gujarati": "નમસ્તે", "gurmukhi": "ਸਤਿ ਸ੍ਰੀ", "arabic": "سلام", "cjk": "你好"}
    for script, word in samples_by_script.items():
        f = os.path.join(fonts.font_dir(), fonts.FAMILIES[script][1])
        font = TTFont(f, fontNumber=0)
        cmap = font.getBestCmap()
        missing = [c for c in word if c.strip() and ord(c) not in cmap]
        assert not missing, f"{script}: {missing}"
        assert fonts.script_of(word) == script
    assert fonts.is_rtl("یہ ایک امتحان ہے")
