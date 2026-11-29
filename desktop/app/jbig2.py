"""Moved to app.core.jbig2 - this alias keeps old imports working."""
import sys

from .core import jbig2 as _impl

sys.modules[__name__] = _impl
