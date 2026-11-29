"""Moved to app.core.scanner - this alias keeps old imports working."""
import sys

from .core import scanner as _impl

sys.modules[__name__] = _impl
