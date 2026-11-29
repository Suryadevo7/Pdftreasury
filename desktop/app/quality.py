"""Moved to app.core.quality - this alias keeps old imports working."""
import sys

from .core import quality as _impl

sys.modules[__name__] = _impl
