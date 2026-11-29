"""Open-book photos: find the spine, split into left/right pages, flatten
the page curl and lighten the dark gutter shadow."""
from __future__ import annotations

import cv2
import numpy as np

from .scanner import resize_max, to_gray


def find_gutter(img: np.ndarray, search=(0.35, 0.65)) -> tuple[int, float]:
    """x position of the spine and a confidence in [0, 1].

    The gutter is a vertical low-intensity band (shadow / binding) near the
    middle. Looks for the darkest smoothed column in the central region and
    compares it with the page brightness on both sides."""
    gray = to_gray(img)
    small, s = resize_max(gray, 1200)
    h, w = small.shape
    # ignore the top/bottom 10% (often table or fingers)
    band = small[int(h * 0.1): int(h * 0.9)].astype(np.float32)
    # text makes columns dark too; use a high percentile per column = paper brightness
    col = np.percentile(band, 80, axis=0)
    k = max(3, (w // 80) | 1)
    col = cv2.GaussianBlur(col.reshape(1, -1), (k, 1), 0).ravel()
    lo, hi = int(w * search[0]), int(w * search[1])
    x = lo + int(np.argmin(col[lo:hi]))
    paper = float(np.median(np.concatenate([col[: lo], col[hi:]]))) or 1.0
    depth = (paper - col[x]) / paper
    conf = float(np.clip(depth / 0.15, 0, 1))
    if conf < 0.2:                 # no visible gutter: split at the centre
        x = w // 2
    return int(round(x / s)), conf


def split_spread(img: np.ndarray, margin: float = 0.01) -> tuple[np.ndarray, np.ndarray, int]:
    """(left page, right page, gutter x). Trims a small strip at the spine."""
    x, _ = find_gutter(img)
    w = img.shape[1]
    m = int(round(w * margin))
    left = img[:, : max(1, x - m)]
    right = img[:, min(w - 1, x + m):]
    return np.ascontiguousarray(left), np.ascontiguousarray(right), x


def estimate_curl(gray: np.ndarray, strips: int = 24, max_shift: float = 0.04) -> np.ndarray | None:
    """Vertical displacement of the text lines across the page width.

    Each vertical strip's row-ink profile is aligned to the centre strip by
    cross-correlation; a smooth polynomial through those shifts is the curl.
    Returns per-column shift in pixels (len = width), or None if flat."""
    small, s = resize_max(gray, 1400)
    h, w = small.shape
    _, ink = cv2.threshold(small, 0, 1, cv2.THRESH_BINARY_INV + cv2.THRESH_OTSU)
    ink = ink.astype(np.float32)
    if ink.mean() < 0.005:
        return None
    sw = w // strips
    profiles, centers = [], []
    for i in range(strips):
        p = ink[:, i * sw:(i + 1) * sw].sum(axis=1)
        profiles.append(cv2.GaussianBlur(p.reshape(-1, 1), (1, 5), 1.5).ravel())
        centers.append((i + 0.5) * sw)
    ref_i = int(np.argmax([p.sum() for p in profiles[strips // 3: 2 * strips // 3]])) + strips // 3
    # text-line period from the autocorrelation of the reference profile
    r0 = profiles[ref_i] - profiles[ref_i].mean()
    ac = np.correlate(r0, r0, "full")[h - 1:]
    period = 0
    for lag in range(4, min(h // 4, 400)):
        if ac[lag] > ac[lag - 1] and ac[lag] >= ac[lag + 1] and ac[lag] > 0.2 * ac[0]:
            period = lag
            break
    step = max(2, int(0.45 * period)) if period else max(2, int(h * 0.01))

    def best_shift(a, b, around, limit):
        """d in [around-limit, around+limit] maximising corr(a[y+d], b[y])."""
        a = a - a.mean(); b = b - b.mean()
        bd, bv = around, -1e18
        for d in range(around - limit, around + limit + 1):
            v = float(np.dot(a[max(0, d): h + min(0, d)], b[max(0, -d): h - max(0, d)]))
            if v > bv:
                bv, bd = v, d
        return bd

    ok = [p.sum() >= 0.2 * profiles[ref_i].sum() for p in profiles]
    shift = {ref_i: 0}
    for direction in (-1, 1):                 # walk outward, strip by strip
        prev, prev_d = ref_i, 0
        i = ref_i + direction
        while 0 <= i < strips:
            if ok[i]:
                d = best_shift(profiles[prev], profiles[i], 0, step)
                prev_d += d
                shift[i] = prev_d
                prev = i
            i += direction
    xs = np.array([centers[i] for i in sorted(shift)])
    shifts = np.array([-shift[i] for i in sorted(shift)], np.float64)
    weights = np.array([profiles[i].sum() for i in sorted(shift)])
    if abs(shifts).max() > h * max_shift * 2:
        return None
    if len(xs) < 6:
        return None
    coef = np.polyfit(xs, shifts, 3, w=np.sqrt(weights))
    curve = np.polyval(coef, np.arange(w))
    curve -= np.polyval(coef, centers[ref_i])
    if np.abs(curve).max() < 1.5:
        return None
    full = cv2.resize(curve.reshape(1, -1).astype(np.float32), (gray.shape[1], 1),
                      interpolation=cv2.INTER_LINEAR).ravel() / s
    return full


def dewarp(img: np.ndarray) -> np.ndarray:
    """Straighten curved text lines (page curl near the spine)."""
    for _ in range(3):                      # a few passes: each removes most of the rest
        curve = estimate_curl(to_gray(img))
        if curve is None:
            break
        img = _apply_curve(img, curve)
    return img


def _apply_curve(img: np.ndarray, curve: np.ndarray) -> np.ndarray:
    h, w = img.shape[:2]
    map_x = np.tile(np.arange(w, dtype=np.float32), (h, 1))
    map_y = np.arange(h, dtype=np.float32).reshape(-1, 1) + curve.reshape(1, -1).astype(np.float32)
    border = 255 if img.ndim == 2 else (255, 255, 255)
    return cv2.remap(img, map_x, map_y, cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT,
                     borderValue=border)


def lighten_gutter(img: np.ndarray, side: str) -> np.ndarray:
    """Even out the dark shadow along the spine edge of one page.
    side = 'L' (spine on the right edge) or 'R' (spine on the left edge).
    The scan step's background division then removes what's left."""
    gray = to_gray(img).astype(np.float32)
    h, w = gray.shape
    col = np.percentile(gray[int(h * .1): int(h * .9)], 85, axis=0)
    col = cv2.GaussianBlur(col.reshape(1, -1), (max(3, (w // 40) | 1), 1), 0).ravel()
    target = float(np.median(col))
    gain = np.clip(target / np.maximum(col, 1), 1.0, 3.0)
    # only act on the spine side third
    ramp = np.linspace(0, 1, w) if side == "L" else np.linspace(1, 0, w)
    gain = 1 + (gain - 1) * np.clip((ramp - 0.66) / 0.34, 0, 1)
    out = img.astype(np.float32) * (gain.reshape(1, -1, 1) if img.ndim == 3 else gain.reshape(1, -1))
    return np.clip(out, 0, 255).astype(np.uint8)
