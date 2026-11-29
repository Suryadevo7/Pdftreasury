"""Languages offered by the Translate tool."""
from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class Lang:
    code: str          # ISO 639-1 (engine code)
    name: str
    native: str
    tesseract: str     # Tesseract traineddata name
    lingua: str        # lingua Language enum name


# pinned at the top of the dropdown, in this order
PINNED = ["hi", "ta", "ml", "te", "kn", "bn", "mr", "gu", "pa", "ur", "en"]

LANGS = [
    Lang("hi", "Hindi", "हिन्दी", "hin", "HINDI"),
    Lang("ta", "Tamil", "தமிழ்", "tam", "TAMIL"),
    Lang("ml", "Malayalam", "മലയാളം", "mal", "MALAYALAM"),   # lingua: no Malayalam model -> script check
    Lang("te", "Telugu", "తెలుగు", "tel", "TELUGU"),
    Lang("kn", "Kannada", "ಕನ್ನಡ", "kan", "KANNADA"),
    Lang("bn", "Bengali", "বাংলা", "ben", "BENGALI"),
    Lang("mr", "Marathi", "मराठी", "mar", "MARATHI"),
    Lang("gu", "Gujarati", "ગુજરાતી", "guj", "GUJARATI"),
    Lang("pa", "Punjabi", "ਪੰਜਾਬੀ", "pan", "PUNJABI"),
    Lang("ur", "Urdu", "اردو", "urd", "URDU"),
    Lang("en", "English", "English", "eng", "ENGLISH"),
    Lang("ar", "Arabic", "العربية", "ara", "ARABIC"),
    Lang("zh", "Chinese", "中文", "chi_sim", "CHINESE"),
    Lang("ja", "Japanese", "日本語", "jpn", "JAPANESE"),
    Lang("ko", "Korean", "한국어", "kor", "KOREAN"),
    Lang("fr", "French", "Français", "fra", "FRENCH"),
    Lang("de", "German", "Deutsch", "deu", "GERMAN"),
    Lang("es", "Spanish", "Español", "spa", "SPANISH"),
    Lang("pt", "Portuguese", "Português", "por", "PORTUGUESE"),
    Lang("it", "Italian", "Italiano", "ita", "ITALIAN"),
    Lang("nl", "Dutch", "Nederlands", "nld", "DUTCH"),
    Lang("ru", "Russian", "Русский", "rus", "RUSSIAN"),
    Lang("uk", "Ukrainian", "Українська", "ukr", "UKRAINIAN"),
    Lang("pl", "Polish", "Polski", "pol", "POLISH"),
    Lang("tr", "Turkish", "Türkçe", "tur", "TURKISH"),
    Lang("fa", "Persian", "فارسی", "fas", "PERSIAN"),
    Lang("he", "Hebrew", "עברית", "heb", "HEBREW"),
    Lang("th", "Thai", "ไทย", "tha", "THAI"),
    Lang("vi", "Vietnamese", "Tiếng Việt", "vie", "VIETNAMESE"),
    Lang("id", "Indonesian", "Bahasa Indonesia", "ind", "INDONESIAN"),
    Lang("ms", "Malay", "Bahasa Melayu", "msa", "MALAY"),
    Lang("sw", "Swahili", "Kiswahili", "swa", "SWAHILI"),
    Lang("el", "Greek", "Ελληνικά", "ell", "GREEK"),
    Lang("sv", "Swedish", "Svenska", "swe", "SWEDISH"),
    Lang("cs", "Czech", "Čeština", "ces", "CZECH"),
    Lang("ro", "Romanian", "Română", "ron", "ROMANIAN"),
    Lang("hu", "Hungarian", "Magyar", "hun", "HUNGARIAN"),
    Lang("ne", "Nepali", "नेपाली", "nep", ""),
    Lang("si", "Sinhala", "සිංහල", "sin", ""),
]
BY_CODE = {l.code: l for l in LANGS}
RTL = {"ur", "ar", "fa", "he"}


def ordered() -> list[Lang]:
    """Pinned Indian languages + English first, then the rest A-Z."""
    rest = sorted((l for l in LANGS if l.code not in PINNED), key=lambda l: l.name)
    return [BY_CODE[c] for c in PINNED] + rest


def name(code: str) -> str:
    l = BY_CODE.get(code)
    return l.name if l else code
