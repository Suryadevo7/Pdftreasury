"""Image "scanning": turn a raw page render or phone photo into a clean scan.

All functions work on NumPy arrays (uint8, either HxW gray or HxWx3 RGB).
Nothing here touches the GUI, so it is fully unit-testable.

Pipeline for one page (see ``scan_page``):
    raw 300-DPI image
      -> (photos only) perspective warp using 4 corners
      -> deskew
      -> shadow / uneven lighting removal (background division)
      -> contrast boost
      -> mode specific finish (B&W = Sauvola threshold, Gray = light denoise,
         Color = keep colour)
"""
from __future__ import annotations

from dataclasses import dataclass
from enum import Enum

import cv2
import numpy as np

# Physical size we assume for a flattened photo of a document: the long side
# of an A4 sheet.  Used to give photos a sensible "DPI" without upscaling.
A4_LONG_IN = 11.69
BASE_DPI = 300


class ScanMode(str, Enum):
    BW = "bw"
    GRAY = "gray"
    COLOR = "color"

    @property
    def label(self) -> str:
        return {"bw": "B&W Document", "gray": "Grayscale", "color": "Color"}[self.value]

    @classmethod
    def from_label(cls, label: str) -> "ScanMode":
        for m in cls:
            if m.label == label or m.value == label:
                return m
        raise ValueError(label)


# --------------------------------------------------------------------------
# Small helpers
# --------------------------------------------------------------------------
def to_gray(img: np.ndarray) -> np.ndarray:
    if img.ndim == 2:
        return img
    return cv2.cvtColor(img, cv2.COLOR_RGB2GRAY)


def resize_max(img: np.ndarray, max_side: int) -> tuple[np.ndarray, float]:
    """Downscale so the longest side is <= max_side. Never upscales."""
    h, w = img.shape[:2]
    s = min(1.0, max_side / float(max(h, w)))
    if s >= 1.0:
        return img, 1.0
    return cv2.resize(img, (max(1, round(w * s)), max(1, round(h * s))),
                      interpolation=cv2.INTER_AREA), s


def resize_to_dpi(img: np.ndarray, src_dpi: float, dst_dpi: float) -> np.ndarray:
    """Resample from src_dpi to dst_dpi. Never upscales."""
    if dst_dpi >= src_dpi - 1e-6:
        return img
    s = dst_dpi / src_dpi
    h, w = img.shape[:2]
    return cv2.resize(img, (max(1, round(w * s)), max(1, round(h * s))),
                      interpolation=cv2.INTER_AREA)


def rotate90(img: np.ndarray, quarter_turns: int) -> np.ndarray:
    """Rotate clockwise by 90 degrees * quarter_turns."""
    k = quarter_turns % 4
    if k == 0:
        return img
    return np.ascontiguousarray(np.rot90(img, -k))


# --------------------------------------------------------------------------
# Document edge detection + perspective warp (phone photos)
# --------------------------------------------------------------------------
def order_corners(pts: np.ndarray) -> np.ndarray:
    """Order 4 points as top-left, top-right, bottom-right, bottom-left."""
    pts = np.asarray(pts, dtype=np.float32).reshape(4, 2)
    s = pts.sum(axis=1)
    d = np.diff(pts, axis=1).ravel()
    out = np.zeros((4, 2), np.float32)
    out[0] = pts[np.argmin(s)]
    out[2] = pts[np.argmax(s)]
    out[1] = pts[np.argmin(d)]
    out[3] = pts[np.argmax(d)]
    return out


def full_image_corners(img: np.ndarray) -> np.ndarray:
    h, w = img.shape[:2]
    return np.array([[0, 0], [w - 1, 0], [w - 1, h - 1], [0, h - 1]], np.float32)


def detect_document_corners(img: np.ndarray) -> tuple[np.ndarray, bool]:
    """Find the 4 corners of a document in a photo.

    Returns (corners in full-resolution pixel coords, found_flag). When no
    convincing quadrilateral is found the full image rectangle is returned
    with found_flag=False, so the user can still adjust it by hand.
    """
    small, s = resize_max(img, 1000)
    gray = to_gray(small)
    gray = cv2.GaussianBlur(gray, (5, 5), 0)
    area_img = gray.shape[0] * gray.shape[1]

    candidates = []
    # Two edge maps: Canny (good for textured backgrounds) and Otsu (good for
    # a bright page on a darker table).
    edges = cv2.Canny(gray, 50, 150)
    edges = cv2.dilate(edges, np.ones((3, 3), np.uint8), iterations=2)
    _, otsu = cv2.threshold(gray, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    otsu = cv2.morphologyEx(otsu, cv2.MORPH_CLOSE, np.ones((9, 9), np.uint8))
    for emap in (edges, otsu):
        contours, _ = cv2.findContours(emap, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        for c in sorted(contours, key=cv2.contourArea, reverse=True)[:5]:
            area = cv2.contourArea(c)
            if area < 0.2 * area_img:
                continue
            peri = cv2.arcLength(c, True)
            for eps in (0.02, 0.03, 0.05):
                approx = cv2.approxPolyDP(c, eps * peri, True)
                if len(approx) == 4 and cv2.isContourConvex(approx):
                    candidates.append((cv2.contourArea(approx), approx))
                    break
            else:
                # Fall back to the min-area rectangle of a big blob.
                if area > 0.3 * area_img:
                    box = cv2.boxPoints(cv2.minAreaRect(c))
                    candidates.append((area * 0.9, box.reshape(4, 1, 2)))
    # Reject the trivial "whole frame" quad
    good = []
    for a, q in candidates:
        if a > 0.98 * area_img:
            continue
        good.append((a, q))
    if not good:
        return full_image_corners(img), False
    _, best = max(good, key=lambda t: t[0])
    corners = order_corners(best.reshape(4, 2) / s)
    h, w = img.shape[:2]
    corners[:, 0] = np.clip(corners[:, 0], 0, w - 1)
    corners[:, 1] = np.clip(corners[:, 1], 0, h - 1)
    return corners, True


def warp_document(img: np.ndarray, corners: np.ndarray) -> np.ndarray:
    """Perspective-flatten the quad given by corners (TL, TR, BR, BL)."""
    c = order_corners(corners)
    tl, tr, br, bl = c
    w = int(round(max(np.linalg.norm(tr - tl), np.linalg.norm(br - bl))))
    h = int(round(max(np.linalg.norm(bl - tl), np.linalg.norm(br - tr))))
    w, h = max(w, 16), max(h, 16)
    dst = np.array([[0, 0], [w - 1, 0], [w - 1, h - 1], [0, h - 1]], np.float32)
    m = cv2.getPerspectiveTransform(c, dst)
    out = cv2.warpPerspective(img, m, (w, h), flags=cv2.INTER_CUBIC,
                              borderMode=cv2.BORDER_REPLICATE)
    # trim a hair off each edge so no sliver of table/background survives
    inset = int(round(0.006 * min(w, h)))
    if inset and w > 4 * inset and h > 4 * inset:
        out = out[inset:h - inset, inset:w - inset]
    return np.ascontiguousarray(out)


def photo_to_page(img: np.ndarray, corners: np.ndarray | None) -> tuple[np.ndarray, float]:
    """Flatten a photo and normalise it to <= 300 DPI on an A4-long-side page.

    Returns (image, effective_dpi). The image is only ever downscaled.
    """
    if corners is not None:
        img = warp_document(img, corners)
    long_px = max(img.shape[:2])
    target_long = int(A4_LONG_IN * BASE_DPI)
    if long_px > target_long:
        img, _ = resize_max(img, target_long)
        return img, float(BASE_DPI)
    return img, long_px / A4_LONG_IN


# --------------------------------------------------------------------------
# Deskew
# --------------------------------------------------------------------------
def estimate_skew(gray: np.ndarray, max_angle: float = 8.0) -> float:
    """Estimate text skew in degrees (positive = rotate counter-clockwise to fix)
    using a projection-profile search on a downscaled binarised image."""
    small, _ = resize_max(gray, 1200)
    _, bw = cv2.threshold(small, 0, 255, cv2.THRESH_BINARY_INV + cv2.THRESH_OTSU)
    if bw.mean() < 0.5:  # blank page
        return 0.0
    h, w = bw.shape
    center = (w / 2, h / 2)

    def score(angle: float) -> float:
        m = cv2.getRotationMatrix2D(center, angle, 1.0)
        r = cv2.warpAffine(bw, m, (w, h), flags=cv2.INTER_NEAREST, borderValue=0)
        prof = r.sum(axis=1, dtype=np.float64)
        return float(np.var(prof))

    best = 0.0
    best_s = score(0.0)
    for step, span in ((1.0, max_angle), (0.2, 1.0), (0.05, 0.2)):
        center_a = best
        a = center_a - span
        while a <= center_a + span + 1e-9:
            s = score(a)
            if s > best_s:
                best_s, best = s, a
            a += step
    return best


def rotate_bound(img: np.ndarray, angle: float) -> np.ndarray:
    """Rotate by angle degrees (CCW) keeping the same canvas, filling with white."""
    h, w = img.shape[:2]
    m = cv2.getRotationMatrix2D((w / 2, h / 2), angle, 1.0)
    border = 255 if img.ndim == 2 else (255, 255, 255)
    return cv2.warpAffine(img, m, (w, h), flags=cv2.INTER_CUBIC,
                          borderMode=cv2.BORDER_CONSTANT, borderValue=border)


def deskew(img: np.ndarray) -> tuple[np.ndarray, float]:
    angle = estimate_skew(to_gray(img))
    if abs(angle) < 0.1:
        return img, 0.0
    return rotate_bound(img, angle), angle


# --------------------------------------------------------------------------
# Lighting / contrast
# --------------------------------------------------------------------------
def _background(channel: np.ndarray) -> np.ndarray:
    """Estimate the paper background (text removed) of one channel."""
    small, s = resize_max(channel, 800)
    k = max(3, int(round(min(small.shape) / 60)) | 1)
    bg = cv2.dilate(small, cv2.getStructuringElement(cv2.MORPH_RECT, (k, k)))
    bg = cv2.medianBlur(bg, max(3, (k * 3) | 1))
    bg = cv2.GaussianBlur(bg, (0, 0), k)
    bg = cv2.resize(bg, (channel.shape[1], channel.shape[0]), interpolation=cv2.INTER_LINEAR)
    return np.maximum(bg, 1)


def remove_shadows(img: np.ndarray) -> np.ndarray:
    """Background division: divide each channel by its estimated background
    so shadows and uneven lighting become flat white paper."""
    chans = [img] if img.ndim == 2 else [img[..., i] for i in range(3)]
    out = []
    for ch in chans:
        bg = _background(ch).astype(np.float32)
        norm = ch.astype(np.float32) / bg * 255.0
        out.append(np.clip(norm, 0, 255).astype(np.uint8))
    return out[0] if img.ndim == 2 else np.dstack(out)


def boost_contrast(img: np.ndarray, low_pct: float = 1.0, white_point: int = 235) -> np.ndarray:
    """Stretch so the darkest ink becomes black and paper becomes pure white."""
    gray = to_gray(img)
    lo = float(np.percentile(gray, low_pct))
    lo = min(lo, 120.0)  # don't over-darken pages with no dark content
    hi = float(white_point)
    if hi - lo < 10:
        return img
    lut = np.clip((np.arange(256, dtype=np.float32) - lo) * 255.0 / (hi - lo), 0, 255)
    # gentle gamma to keep mid-tones (photos) from washing out
    lut = 255.0 * (lut / 255.0) ** 1.1
    lut = lut.astype(np.uint8)
    return cv2.LUT(img, lut)


# --------------------------------------------------------------------------
# Mode specific finishing
# --------------------------------------------------------------------------
def sauvola_threshold(gray: np.ndarray, dpi: float = 300, k: float = 0.2,
                      r: float = 128.0) -> np.ndarray:
    """Sauvola adaptive threshold -> bool array (True = white paper)."""
    win = int(round(25 * dpi / 300.0)) | 1
    win = max(win, 7)
    g = gray.astype(np.float32)
    mean = cv2.boxFilter(g, cv2.CV_32F, (win, win), borderType=cv2.BORDER_REPLICATE)
    sqmean = cv2.boxFilter(g * g, cv2.CV_32F, (win, win), borderType=cv2.BORDER_REPLICATE)
    std = np.sqrt(np.maximum(sqmean - mean * mean, 0))
    thresh = mean * (1.0 + k * (std / r - 1.0))
    return g > thresh


def despeckle(white: np.ndarray, max_area: int) -> np.ndarray:
    """Remove isolated black specks smaller than max_area pixels."""
    if max_area <= 0:
        return white
    ink = (~white).astype(np.uint8)
    n, labels, stats, _ = cv2.connectedComponentsWithStats(ink, connectivity=8)
    if n <= 1:
        return white
    small = stats[:, cv2.CC_STAT_AREA] <= max_area
    small[0] = False
    remove = small[labels]
    out = white.copy()
    out[remove] = True
    return out


def binarize(gray: np.ndarray, dpi: float) -> np.ndarray:
    """Gray (already lighting-corrected) -> bool image (True = white)."""
    white = sauvola_threshold(gray, dpi=dpi)
    # specks of ~ a 0.25 mm dot or smaller are noise at any DPI
    area = int(round(2 * (dpi / 300.0) ** 2))
    return despeckle(white, area)


def finish_gray(gray: np.ndarray) -> np.ndarray:
    """Light denoise for grayscale mode + clean white paper."""
    out = cv2.medianBlur(gray, 3)
    out[out > 245] = 255
    return out


def finish_color(rgb: np.ndarray) -> np.ndarray:
    out = cv2.bilateralFilter(rgb, 5, 20, 5) if max(rgb.shape[:2]) <= 4000 else rgb
    # make near-white paper pure white (saves bytes, looks like a scan)
    mask = out.min(axis=2) > 240
    out = out.copy()
    out[mask] = 255
    return out


@dataclass
class ScanResult:
    """A lighting/contrast corrected page at its base DPI (<= 300).

    ``base`` is grayscale for BW/GRAY and RGB for COLOR. The final 1-bit
    image for B&W mode is produced later, *at the target DPI*, from this
    grayscale base (thresholding after resampling keeps strokes crisp and we
    never resample an already-thresholded image).
    """
    base: np.ndarray
    mode: ScanMode
    dpi: float
    skew_angle: float = 0.0

    def render(self, dpi: float | None = None) -> np.ndarray:
        """Final page pixels for display / encoding at `dpi` (<= base dpi).

        Returns uint8 gray/RGB, or bool (True=white) for B&W.
        """
        dpi = self.dpi if dpi is None else min(dpi, self.dpi)
        img = resize_to_dpi(self.base, self.dpi, dpi)
        if self.mode == ScanMode.BW:
            return binarize(img, dpi)
        return img


def scan_page(raw: np.ndarray, mode: ScanMode, dpi: float = BASE_DPI,
              do_deskew: bool = True) -> ScanResult:
    """Run the scan pipeline on a raw RGB (or gray) page image."""
    if raw.ndim == 3 and raw.shape[2] == 4:
        raw = raw[..., :3]
    img = raw if mode == ScanMode.COLOR else to_gray(raw)
    angle = 0.0
    if do_deskew:
        img, angle = deskew(img)
    img = remove_shadows(img)
    img = boost_contrast(img)
    if mode == ScanMode.GRAY:
        img = finish_gray(img)
    elif mode == ScanMode.COLOR:
        if img.ndim == 2:
            img = cv2.cvtColor(img, cv2.COLOR_GRAY2RGB)
        img = finish_color(img)
    return ScanResult(base=np.ascontiguousarray(img), mode=mode, dpi=dpi, skew_angle=angle)


def to_display(img: np.ndarray) -> np.ndarray:
    """Convert any page image (bool / gray / RGB) to uint8 RGB for display."""
    if img.dtype == bool:
        img = img.astype(np.uint8) * 255
    if img.ndim == 2:
        img = cv2.cvtColor(img, cv2.COLOR_GRAY2RGB)
    return np.ascontiguousarray(img)
