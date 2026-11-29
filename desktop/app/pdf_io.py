"""Moved to app.core.pdf_io - this alias keeps old imports working."""
import sys

from .core import pdf_io as _impl

sys.modules[__name__] = _impl
