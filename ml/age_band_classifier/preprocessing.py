"""Shared preprocessing helpers aligned with Android `TfliteAgeEstimator`.

Replicates exact square portrait alignment (`1.18x` expansion, `-6%` forehead shift)
and lighting/contrast quality checks so Python training/evaluation and Android TFLite
inference observe the exact same input distribution.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Iterable, Tuple

import numpy as np
from PIL import Image

AGE_BUCKETS = ("0-5", "6-10", "11-14", "15-17", "18-25", "26+")
AGE_BUCKET_EDGES = (-1, 5, 10, 14, 17, 25, 200)

SQUARE_EXPANSION = 1.18
FOREHEAD_SHIFT_RATIO = 0.06
MIN_MEAN_LUMA = 0.14
MAX_MEAN_LUMA = 0.90
MIN_DYNAMIC_RANGE = 0.15


@dataclass(frozen=True)
class CropBox:
    left: int
    top: int
    right: int
    bottom: int

    @property
    def width(self) -> int:
        return max(0, self.right - self.left)

    @property
    def height(self) -> int:
        return max(0, self.bottom - self.top)


def age_to_bucket(age: float | int) -> str:
    a = float(age)
    if a <= 5:
        return "0-5"
    if a <= 10:
        return "6-10"
    if a <= 14:
        return "11-14"
    if a <= 17:
        return "15-17"
    if a <= 25:
        return "18-25"
    return "26+"


def age_to_binary_label(age: float | int) -> int:
    """0 = CHILD (0-14), 1 = PERMITTED_AGE_BAND (15+)."""
    return 0 if float(age) <= 14.0 else 1


def compute_aligned_square_crop(
    box_left: float,
    box_top: float,
    box_right: float,
    box_bottom: float,
    image_width: int,
    image_height: int,
    expansion: float = SQUARE_EXPANSION,
    forehead_shift_ratio: float = FOREHEAD_SHIFT_RATIO,
) -> CropBox | None:
    """Exact replica of Android `computeUtkFaceAlignedSquareCrop`."""
    if image_width < 24 or image_height < 24:
        return None
    box_w = max(1.0, float(box_right) - float(box_left))
    box_h = max(1.0, float(box_bottom) - float(box_top))
    if box_w < 16 or box_h < 16:
        return None

    max_square_side = min(image_width, image_height)
    side = int(max(box_w, box_h) * expansion)
    side = max(24, min(max_square_side, side))

    center_x = float(box_left) + box_w * 0.5
    center_y = float(box_top) + box_h * 0.5 - (box_h * forehead_shift_ratio)

    left = int(center_x - side * 0.5)
    top = int(center_y - side * 0.5)

    left = max(0, min(image_width - side, left))
    top = max(0, min(image_height - side, top))

    right = min(image_width, left + side)
    bottom = min(image_height, top + side)
    if (right - left) < 24 or (bottom - top) < 24:
        return None
    return CropBox(left=left, top=top, right=right, bottom=bottom)


def crop_and_resize_rgb(
    image: Image.Image,
    bbox_xyxy: Tuple[float, float, float, float] | None,
    target_size: int = 224,
    expansion: float = SQUARE_EXPANSION,
    forehead_shift_ratio: float = FOREHEAD_SHIFT_RATIO,
) -> np.ndarray | None:
    """Returns float32 RGB array normalized to [0.0, 1.0], shape (target_size, target_size, 3)."""
    rgb = image.convert("RGB")
    w, h = rgb.size
    if bbox_xyxy is not None:
        crop = compute_aligned_square_crop(
            bbox_xyxy[0],
            bbox_xyxy[1],
            bbox_xyxy[2],
            bbox_xyxy[3],
            w,
            h,
            expansion=expansion,
            forehead_shift_ratio=forehead_shift_ratio,
        )
        if crop is None:
            return None
        rgb = rgb.crop((crop.left, crop.top, crop.right, crop.bottom))
    resized = rgb.resize((target_size, target_size), Image.Resampling.BILINEAR)
    arr = np.asarray(resized, dtype=np.float32) / 255.0
    return arr


def quality_gate_reason(rgb_01: np.ndarray) -> str | None:
    """Replicates Android luma/dynamic-range gate on float32 [0,1] RGB array."""
    if rgb_01.size == 0:
        return "EMPTY"
    mean_rgb = rgb_01.mean(axis=(0, 1))
    mean_luma = float(0.299 * mean_rgb[0] + 0.587 * mean_rgb[1] + 0.114 * mean_rgb[2])
    dyn_range = float(rgb_01.max() - rgb_01.min())
    if mean_luma < MIN_MEAN_LUMA:
        return "LOW_LIGHT_TOO_DARK"
    if mean_luma > MAX_MEAN_LUMA:
        return "OVEREXPOSED_WASHED_OUT"
    if dyn_range < MIN_DYNAMIC_RANGE:
        return "LOW_CONTRAST_FLAT"
    return None


def compute_dhash(rgb_01_or_pil: Image.Image | np.ndarray, hash_size: int = 8) -> int:
    """64-bit difference hash on grayscale face crop for near-duplicate grouping."""
    if isinstance(rgb_01_or_pil, np.ndarray):
        arr = np.clip(rgb_01_or_pil * 255.0, 0, 255).astype(np.uint8)
        pil = Image.fromarray(arr).convert("L")
    else:
        pil = rgb_01_or_pil.convert("L")
    small = np.asarray(pil.resize((hash_size + 1, hash_size), Image.Resampling.BILINEAR), dtype=np.int16)
    diff = small[:, 1:] > small[:, :-1]
    bits = 0
    for b in diff.flatten():
        bits = (bits << 1) | int(bool(b))
    return bits


def hamming_distance(a: int, b: int) -> int:
    return (a ^ b).bit_count()


class UnionFind:
    """Disjoint-set structure for strict identity / photo clustering."""

    def __init__(self, items: Iterable[str]):
        self.parent = {x: x for x in items}

    def find(self, x: str) -> str:
        while self.parent[x] != x:
            self.parent[x] = self.parent[self.parent[x]]
            x = self.parent[x]
        return x

    def union(self, a: str, b: str) -> None:
        ra, rb = self.find(a), self.find(b)
        if ra != rb:
            if ra < rb:
                self.parent[rb] = ra
            else:
                self.parent[ra] = rb
