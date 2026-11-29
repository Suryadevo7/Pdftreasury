"""Moved to app.core.compressor - this alias keeps old imports working."""
import sys

from .core import compressor as _impl

sys.modules[__name__] = _impl
