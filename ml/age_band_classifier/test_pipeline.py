"""Unit tests verifying preprocessing parity, zero-leakage identity splits, and 5-frame rules."""

import numpy as np
import pandas as pd
from PIL import Image

from preprocessing import (
    UnionFind,
    age_to_binary_label,
    age_to_bucket,
    compute_aligned_square_crop,
    compute_dhash,
    hamming_distance,
    quality_gate_reason,
)
from dataset_builder import assign_person_disjoint_splits


def test_age_policy_boundary_14_vs_15():
    assert age_to_binary_label(0) == 0
    assert age_to_binary_label(10) == 0
    assert age_to_binary_label(14) == 0
    assert age_to_binary_label(15) == 1
    assert age_to_binary_label(22) == 1
    assert age_to_bucket(5) == "0-5"
    assert age_to_bucket(10) == "6-10"
    assert age_to_bucket(14) == "11-14"
    assert age_to_bucket(15) == "15-17"
    assert age_to_bucket(22) == "18-25"
    assert age_to_bucket(26) == "26+"


def test_crop_geometry_matches_android_contract():
    crop = compute_aligned_square_crop(100, 120, 300, 360, image_width=640, image_height=480)
    assert crop is not None
    assert crop.width == crop.height
    assert crop.width == int(240 * 1.18)


def test_quality_gate_rejects_dark_and_washed_out():
    dark = np.full((64, 64, 3), 0.05, dtype=np.float32)
    assert quality_gate_reason(dark) == "LOW_LIGHT_TOO_DARK"
    bright = np.full((64, 64, 3), 0.96, dtype=np.float32)
    assert quality_gate_reason(bright) == "OVEREXPOSED_WASHED_OUT"
    flat = np.full((64, 64, 3), 0.50, dtype=np.float32)
    assert quality_gate_reason(flat) == "LOW_CONTRAST_FLAT"


def test_person_disjoint_split_prevents_leakage(tmp_path):
    # Create synthetic crops: 2 shares same photo, 2 identical images with different filenames (dhash)
    rows = []
    rng = np.random.default_rng(7)
    base_img = (rng.integers(20, 230, size=(64, 64, 3))).astype(np.uint8)
    for i in range(48):
        p = tmp_path / f"img_{i}.png"
        arr = base_img.copy() if i in (0, 1) else (rng.integers(20, 230, size=(64, 64, 3))).astype(np.uint8)
        Image.fromarray(arr).save(p)
        age = [4, 9, 13, 16, 21, 34][i % 6]
        rows.append(
            {
                "sample_id": f"s_{i}",
                "dataset": "SYNTH",
                "license": "TEST",
                "raw_path": str(p),
                "crop_224_path": str(p),
                "train_ctx_256_path": str(p),
                "age": age,
                "bucket": age_to_bucket(age),
                "label": age_to_binary_label(age),
                "explicit_subject_id": f"subj_{i // 2}",
                "photo_group": f"photo_{i if i > 3 else 0}",
            }
        )
    df = assign_person_disjoint_splits(pd.DataFrame(rows))
    assert df.loc[0, "identity_cluster_id"] == df.loc[1, "identity_cluster_id"]
    assert df.loc[0, "split"] == df.loc[1, "split"] == df.loc[2, "split"] == df.loc[3, "split"]
    tr = set(df.loc[df["split"] == "train", "identity_cluster_id"])
    va = set(df.loc[df["split"] == "val", "identity_cluster_id"])
    te = set(df.loc[df["split"] == "test", "identity_cluster_id"])
    assert len(tr & va) == 0 and len(tr & te) == 0 and len(va & te) == 0


def test_dhash_near_identical():
    a = np.zeros((32, 32, 3), dtype=np.uint8)
    a[:, :16] = 200
    b = a.copy()
    b[0, 0] = 50
    assert hamming_distance(compute_dhash(Image.fromarray(a)), compute_dhash(Image.fromarray(b))) <= 2
    uf = UnionFind(["a", "b", "c"])
    uf.union("a", "b")
    assert uf.find("a") == uf.find("b") != uf.find("c")
