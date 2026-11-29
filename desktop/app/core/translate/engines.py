"""Translation engines: Argos (offline, default), Google Cloud, DeepL.

Results are cached on disk, texts are sent in batches, and every engine
reports progress and honours cancel."""
from __future__ import annotations

import hashlib
import json
import os
import re
import sqlite3
import sys
import threading
import types
import urllib.parse
import urllib.request
from typing import Callable

from ..compressor import Cancelled

Progress = Callable[[float, str], None]
KEYRING_SERVICE = "ScanPress"


def data_dir() -> str:
    from ...config import config_dir
    d = os.path.join(config_dir(), "translate")
    os.makedirs(d, exist_ok=True)
    return d


# ---------------------------------------------------------------------------
# cache
# ---------------------------------------------------------------------------
class Cache:
    def __init__(self, path: str | None = None):
        self.path = path or os.path.join(data_dir(), "cache.sqlite3")
        self._lock = threading.Lock()
        with self._conn() as c:
            c.execute("create table if not exists t (k text primary key, v text)")

    def _conn(self):
        return sqlite3.connect(self.path, timeout=10)

    @staticmethod
    def key(engine, src, tgt, text) -> str:
        return hashlib.sha1(f"{engine}|{src}|{tgt}|{text}".encode()).hexdigest()

    def get_many(self, keys: list[str]) -> dict[str, str]:
        out = {}
        with self._lock, self._conn() as c:
            for i in range(0, len(keys), 500):
                part = keys[i:i + 500]
                q = f"select k, v from t where k in ({','.join('?' * len(part))})"
                out.update(dict(c.execute(q, part).fetchall()))
        return out

    def put_many(self, items: dict[str, str]) -> None:
        with self._lock, self._conn() as c:
            c.executemany("insert or replace into t values (?, ?)", list(items.items()))


# ---------------------------------------------------------------------------
# engines
# ---------------------------------------------------------------------------
class Engine:
    key = "base"
    label = "Engine"
    batch_size = 32

    def supports(self, src: str, tgt: str) -> bool:
        return True

    def missing_reason(self, src: str, tgt: str) -> str:
        return ""

    def _translate(self, texts: list[str], src: str, tgt: str) -> list[str]:
        raise NotImplementedError

    def translate(self, texts: list[str], src: str, tgt: str, progress: Progress | None = None,
                  cancel: Callable[[], bool] | None = None, cache: Cache | None = None) -> list[str]:
        """Translate (deduplicated, cached, batched). Empty / whitespace-only
        strings and strings without letters are returned unchanged."""
        if src == tgt:
            return list(texts)
        cache = cache if cache is not None else Cache()
        todo = sorted({t for t in texts if _needs_translation(t)})
        keys = {t: Cache.key(self.key, src, tgt, t) for t in todo}
        known = cache.get_many(list(keys.values()))
        result = {t: known[k] for t, k in keys.items() if k in known}
        rest = [t for t in todo if t not in result]
        for i in range(0, len(rest), self.batch_size):
            if cancel and cancel():
                raise Cancelled()
            if progress:
                progress(i / max(1, len(rest)), f"Translating {i + 1}-{min(i + self.batch_size, len(rest))} of {len(rest)}")
            batch = rest[i:i + self.batch_size]
            out = self._translate(batch, src, tgt)
            new = dict(zip(batch, out))
            result.update(new)
            cache.put_many({keys[t]: v for t, v in new.items()})
        if progress:
            progress(1.0, "Translated")
        return [result.get(t, t) for t in texts]


def _needs_translation(t: str) -> bool:
    return bool(t and t.strip() and re.search(r"[^\W\d_]", t))


def _keep_spaces(src: str, out: str) -> str:
    """Restore the leading/trailing whitespace of the source segment."""
    lead = src[: len(src) - len(src.lstrip())]
    trail = src[len(src.rstrip()):]
    return lead + out.strip() + trail


# ---- Argos (offline) --------------------------------------------------------
def _sentences(text: str) -> list[str]:
    """Light sentence splitter (Latin, Devanagari danda, Arabic, CJK)."""
    parts = re.split(r"(?<=[.!?।॥؟。！？])\s+", text.strip())
    return [p for p in parts if p.strip()] or [text]


class _RegexSentencizer:
    def __init__(self, pkg=None):
        self.pkg = pkg

    def split_sentences(self, text: str) -> list[str]:
        return _sentences(text)


def _prepare_argos():
    """Import argostranslate without its heavy optional stack.

    argostranslate imports stanza (PyTorch) and minisbd (onnxruntime) at module
    level but only needs a sentence splitter; we provide a light one."""
    for mod in ("stanza", "minisbd"):
        if mod not in sys.modules:
            try:
                __import__(mod)
            except Exception:
                stub = types.ModuleType(mod)
                stub.Pipeline = None
                stub.SBDetect = None
                stub.models = types.SimpleNamespace(cache_dir="", list_models=lambda: [])
                sys.modules[mod] = stub
    os.environ.setdefault("ARGOS_PACKAGES_DIR", os.path.join(data_dir(), "argos-packages"))
    os.environ.setdefault("ARGOS_DEVICE_TYPE", "cpu")
    import argostranslate.package as package
    import argostranslate.translate as translate
    translate.StanzaSentencizer = _RegexSentencizer
    translate.MiniSBDSentencizer = _RegexSentencizer
    return package, translate


class ArgosEngine(Engine):
    key = "argos"
    label = "Offline (Argos Translate, free)"
    batch_size = 16

    def __init__(self):
        self.package, self.tr = _prepare_argos()
        self._index = None

    # language packs ------------------------------------------------------------
    def installed_pairs(self) -> set[tuple[str, str]]:
        return {(p.from_code, p.to_code) for p in self.package.get_installed_packages()}

    def index(self) -> list:
        if self._index is None:
            try:
                self.package.update_package_index()
            except Exception:
                pass
            self._index = self.package.get_available_packages()
        return self._index

    def available_pairs(self) -> set[tuple[str, str]]:
        try:
            return {(p.from_code, p.to_code) for p in self.index()} | self.installed_pairs()
        except Exception:
            return self.installed_pairs()

    def plan(self, src: str, tgt: str) -> list[tuple[str, str]] | None:
        """Language-pack pairs needed (direct, or pivot through English)."""
        pairs = self.available_pairs()
        if (src, tgt) in pairs:
            return [(src, tgt)]
        if src != "en" and tgt != "en" and (src, "en") in pairs and ("en", tgt) in pairs:
            return [(src, "en"), ("en", tgt)]
        return None

    def supports(self, src, tgt):
        return src == tgt or self.plan(src, tgt) is not None

    def missing_reason(self, src, tgt):
        from .languages import name
        return (f"The offline engine has no {name(src)} → {name(tgt)} model. "
                f"Choose the online engine (Google or DeepL) in Settings for this pair.")

    def ensure_packages(self, src: str, tgt: str, progress: Progress | None = None,
                        cancel: Callable[[], bool] | None = None) -> None:
        """Download + install any missing language pack (with progress)."""
        plan = self.plan(src, tgt)
        if plan is None:
            raise RuntimeError(self.missing_reason(src, tgt))
        have = self.installed_pairs()
        for a, b in plan:
            if (a, b) in have:
                continue
            pkg = next(p for p in self.index() if (p.from_code, p.to_code) == (a, b))
            path = os.path.join(data_dir(), f"{a}_{b}.argosmodel")
            url = next(l for l in pkg.links if l.startswith("http"))
            _download(url, path, lambda f, m: progress and progress(f, f"Downloading {a}→{b} language pack: {m}"),
                      cancel)
            self.package.install_from_path(path)
            os.remove(path)
        self.tr.get_installed_languages.cache_clear() if hasattr(self.tr.get_installed_languages, "cache_clear") else None

    def _translation(self, src, tgt):
        langs = {l.code: l for l in self.tr.get_installed_languages()}
        if src in langs and tgt in langs:
            t = langs[src].get_translation(langs[tgt])
            if t is not None:
                return t
        raise RuntimeError(f"Language pack {src}→{tgt} is not installed")

    def _translate(self, texts, src, tgt):
        plan = self.plan(src, tgt) or [(src, tgt)]
        out = list(texts)
        for a, b in plan:                      # pivot through English if needed
            t = self._translation(a, b)
            out = [_keep_spaces(s, t.translate(s)) for s in out]
        return out


def _download(url: str, path: str, progress, cancel) -> None:
    req = urllib.request.Request(url, headers={"User-Agent": "ScanPress"})
    with urllib.request.urlopen(req, timeout=60) as r, open(path + ".part", "wb") as f:
        total = int(r.headers.get("Content-Length") or 0)
        got = 0
        while True:
            if cancel and cancel():
                raise Cancelled()
            chunk = r.read(1 << 16)
            if not chunk:
                break
            f.write(chunk)
            got += len(chunk)
            if progress:
                progress(got / total if total else 0.0,
                         f"{got / 1e6:.0f} of {total / 1e6:.0f} MB" if total else f"{got / 1e6:.0f} MB")
    os.replace(path + ".part", path)


# ---- online engines ----------------------------------------------------------------
def _post_json(url: str, data: dict | bytes, headers: dict) -> dict:
    body = data if isinstance(data, bytes) else json.dumps(data).encode()
    req = urllib.request.Request(url, body, {"Content-Type": "application/json", **headers})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        detail = e.read().decode(errors="replace")[:300]
        if e.code in (401, 403):
            raise RuntimeError(f"The API key was rejected ({e.code}). Check it in Settings.") from e
        raise RuntimeError(f"Translation service error {e.code}: {detail}") from e


class GoogleEngine(Engine):
    key = "google"
    label = "Online: Google Cloud Translation (API key)"
    batch_size = 100

    def __init__(self, api_key: str):
        if not api_key:
            raise RuntimeError("Add your Google Cloud Translation API key in Settings")
        self.api_key = api_key

    def _translate(self, texts, src, tgt):
        url = "https://translation.googleapis.com/language/translate/v2?" + urllib.parse.urlencode({"key": self.api_key})
        r = _post_json(url, {"q": texts, "source": src, "target": tgt, "format": "text"}, {})
        import html as _h
        return [_keep_spaces(s, _h.unescape(t["translatedText"])) for s, t in zip(texts, r["data"]["translations"])]


class DeepLEngine(Engine):
    key = "deepl"
    label = "Online: DeepL (API key)"
    batch_size = 50
    # DeepL language list (no Indian languages except via others)
    SUPPORTED = {"ar", "bg", "cs", "da", "de", "el", "en", "es", "et", "fi", "fr", "hu", "id", "it", "ja",
                 "ko", "lt", "lv", "nb", "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sv", "tr", "uk", "zh",
                 "hi", "he", "th", "vi"}

    def __init__(self, api_key: str):
        if not api_key:
            raise RuntimeError("Add your DeepL API key in Settings")
        self.api_key = api_key

    def supports(self, src, tgt):
        return src in self.SUPPORTED and tgt in self.SUPPORTED

    def missing_reason(self, src, tgt):
        from .languages import name
        return f"DeepL doesn't support {name(src)} → {name(tgt)}. Use Google or the offline engine."

    def _translate(self, texts, src, tgt):
        host = "api-free.deepl.com" if self.api_key.endswith(":fx") else "api.deepl.com"
        target = {"en": "EN-US", "pt": "PT-PT", "zh": "ZH-HANS"}.get(tgt, tgt.upper())
        r = _post_json(f"https://{host}/v2/translate",
                       {"text": texts, "source_lang": src.upper(), "target_lang": target},
                       {"Authorization": f"DeepL-Auth-Key {self.api_key}"})
        return [_keep_spaces(s, t["text"]) for s, t in zip(texts, r["translations"])]


# ---------------------------------------------------------------------------
# API keys in the OS keyring (never in plain text)
# ---------------------------------------------------------------------------
def secure_keyring_available() -> tuple[bool, str]:
    try:
        import keyring
        kr = keyring.get_keyring()
        name = type(kr).__module__ + "." + type(kr).__name__
        if "fail" in name.lower() or "plaintext" in name.lower() or "null" in name.lower():
            return False, "No secure credential store found on this computer"
        if getattr(kr, "priority", 1) <= 0:
            return False, "No secure credential store found on this computer"
        return True, name
    except Exception as e:
        return False, f"Credential store unavailable: {e}"


def save_api_key(engine: str, key: str) -> None:
    ok, why = secure_keyring_available()
    if not ok:
        raise RuntimeError(why + " - the key was not saved.")
    import keyring
    if key:
        keyring.set_password(KEYRING_SERVICE, engine, key)
    else:
        try:
            keyring.delete_password(KEYRING_SERVICE, engine)
        except Exception:
            pass


def load_api_key(engine: str) -> str:
    try:
        import keyring
        return keyring.get_password(KEYRING_SERVICE, engine) or ""
    except Exception:
        return ""


def make_engine(key: str) -> Engine:
    if key == "google":
        return GoogleEngine(load_api_key("google"))
    if key == "deepl":
        return DeepLEngine(load_api_key("deepl"))
    return ArgosEngine()
