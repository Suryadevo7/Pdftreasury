"""Document-aware translation (Argos offline, Google / DeepL online)."""
from .detect import Detection, detect, detect_segments  # noqa: F401
from .documents import TranslateJob, TranslateResult, translate  # noqa: F401
from .engines import (ArgosEngine, Cache, DeepLEngine, Engine, GoogleEngine, load_api_key,  # noqa: F401
                      make_engine, save_api_key, secure_keyring_available)
from .languages import BY_CODE, LANGS, PINNED, RTL, name, ordered  # noqa: F401
