"""User settings, persisted as JSON in the user's config folder."""
from __future__ import annotations

import json
import os
import time
from dataclasses import asdict, dataclass, field, fields

from .compressor import CompressSettings
from .scanner import ScanMode

APP_NAME = "ScanPress"
APP_VERSION = "1.0.0"


def config_dir() -> str:
    if os.name == "nt":
        base = os.environ.get("APPDATA") or os.path.expanduser("~")
    else:
        base = os.environ.get("XDG_CONFIG_HOME") or os.path.expanduser("~/.config")
    return os.path.join(base, APP_NAME)


@dataclass
class Settings:
    target_kb: float = 100.0
    default_mode: str = ScanMode.BW.value
    min_dpi: int = 150
    output_folder: str = ""            # "" = next to the source file
    ocr_check: bool = True
    confirm_corners: bool = True       # show the corner editor for photos on import
    use_jbig2: bool = True
    use_jpeg2000: bool = True
    # tools
    translate_engine: str = "argos"    # argos | google | deepl (keys live in the OS keyring)
    libreoffice_path: str = ""         # "" = auto-detect
    tesseract_path: str = ""           # "" = auto-detect
    budget: str = "total"              # book mode: total | per_page
    recent: list = field(default_factory=list)   # [{"path", "tool", "time"}]
    last_session: str = ""

    # ---- derived -------------------------------------------------------
    @property
    def mode(self) -> ScanMode:
        try:
            return ScanMode(self.default_mode)
        except ValueError:
            return ScanMode.BW

    def compress_settings(self) -> CompressSettings:
        return CompressSettings(
            target_kb=float(self.target_kb),
            min_dpi=int(min(max(self.min_dpi, 150), 300)),   # 150 is the hard floor
            try_jbig2=self.use_jbig2,
            try_jpeg2000=self.use_jpeg2000,
        )

    def add_recent(self, path: str, tool: str) -> None:
        self.recent = [r for r in self.recent if r.get("path") != path]
        self.recent.insert(0, {"path": path, "tool": tool, "time": time.time()})
        del self.recent[15:]
        self.save()

    def apply_paths(self) -> None:
        """Tell the engines about user-configured program paths."""
        from .core.convert import office
        from .core import quality
        office.set_path(self.libreoffice_path or None)
        quality.set_tesseract_path(self.tesseract_path or None)

    # ---- persistence ---------------------------------------------------
    @classmethod
    def path(cls) -> str:
        return os.path.join(config_dir(), "settings.json")

    @classmethod
    def load(cls) -> "Settings":
        try:
            with open(cls.path(), encoding="utf-8") as f:
                data = json.load(f)
            names = {f.name for f in fields(cls)}
            return cls(**{k: v for k, v in data.items() if k in names})
        except Exception:
            return cls()

    def save(self) -> None:
        try:
            os.makedirs(config_dir(), exist_ok=True)
            with open(self.path(), "w", encoding="utf-8") as f:
                json.dump(asdict(self), f, indent=2)
        except OSError:
            pass
