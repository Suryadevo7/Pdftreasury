"""Moved to app.core.pipeline - this alias keeps old imports working."""
import sys

from .core import pipeline as _impl

sys.modules[__name__] = _impl
