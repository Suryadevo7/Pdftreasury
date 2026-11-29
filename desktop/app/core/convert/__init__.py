"""Format conversion: `targets_for(path)` lists valid targets with quality
labels, `convert(path, fmt, out_dir)` does it (chaining when needed)."""
from . import docs, office, pdfconv  # noqa: F401  (register converters)
from .registry import (FORMATS, Options, Result, Route, convert, detect, ext_of,  # noqa: F401
                       routes_from, targets_for)

INSTALL_LIBREOFFICE_URL = office.INSTALL_URL
