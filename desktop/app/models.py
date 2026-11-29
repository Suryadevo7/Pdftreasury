"""Moved to app.core.models - this alias keeps old imports working."""
import sys

from .core import models as _impl

sys.modules[__name__] = _impl
