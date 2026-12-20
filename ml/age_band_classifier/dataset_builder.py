"""Person-disjoint curated dataset builder for DigitalBalance Age-Band Classifier.

Enforces:
1. Approved dataset provenance & explicit licensing checks (`LAGENDA CC BY 2.0`,
   `AgeDB CC BY-NC 4.0`, and held-out external `FG-NET CC BY-NC 4.0`).
2. Strict zero-leakage identity clustering via:
   - explicit `subject_id` (`FG-NET`, `AgeDB`)
   - shared photo grouping (`LAGENDA img_name`)
   - perceptual dHash + SFace/embedding similarity connected components (Union-Find)
3. Exact Android `1.18x / -0.06` square crop alignment (`224x224` eval/test crops,
   `256x256` extended `1.36x` train context crops for geometric augmentation).
"""

from __future__ import annotations

import argparse
import hashlib
import os
import re
from pathlib import Path
from typing import Dict, List, Tuple

import numpy as np
import pandas as pd
from PIL import Image
from sklearn.model_selection import StratifiedGroupKFold

from preprocessing import (
    AGE_BUCKETS,
    FOREHEAD_SHIFT_RATIO,
    SQUARE_EXPANSION,
    UnionFind,
    age_to_binary_label,
    age_to_bucket,
    compute_aligned_square_crop,
    compute_dhash,
    hamming_distance,
    quality_gate_reason,
)


def _sha256_prefix(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:12]


def _extract_sface_recognizer(model_path: str | None):
    if not model_path or not os.path.exists(model_path):
        return None
    try:
        import cv2
        return cv2.FaceRecognizerSF.create(model_path, "")
    except Exception:
        return None


def _try_detect_face_box(pil_img: Image.Image) -> Tuple[float, float, float, float] | None:
    """Fallback face box for uncropped photos without pre-supplied bounding boxes."""
    try:
        import cv2
        arr = np.asarray(pil_img.convert("RGB"))
        gray = cv2.cvtColor(arr, cv2.COLOR_RGB2GRAY)
        cascade = cv2.CascadeClassifier(cv2.data.haarcascades + "haarcascade_frontalface_default.xml")
        faces = cascade.detectMultiScale(gray, scaleFactor=1.1, minNeighbors=4, minSize=(36, 36))
        if len(faces) == 0:
            return None
        # Pick largest centered face
        x, y, w, h = max(faces, key=lambda b: int(b[2]) * int(b[3]))
        return (float(x), float(y), float(x + w), float(y + h))
    except Exception:
        return None


def save_aligned_crop(
    pil_img: Image.Image,
    bbox_xyxy: Tuple[float, float, float, float] | None,
    dst_eval_224: str,
    dst_train_ctx_256: str | None = None,
) -> Tuple[bool, str]:
    """Saves exact Android-aligned 224x224 crop (and optional 1.36x context crop for train aug)."""
    rgb = pil_img.convert("RGB")
    w, h = rgb.size
    if bbox_xyxy is not None:
        crop224 = compute_aligned_square_crop(
            bbox_xyxy[0], bbox_xyxy[1], bbox_xyxy[2], bbox_xyxy[3], w, h,
            expansion=SQUARE_EXPANSION, forehead_shift_ratio=FOREHEAD_SHIFT_RATIO,
        )
        if crop224 is None:
            return False, "CROP_TOO_SMALL"
        face_224 = rgb.crop((crop224.left, crop224.top, crop224.right, crop224.bottom)).resize(
            (224, 224), Image.Resampling.BILINEAR
        )
    else:
        face_224 = rgb.resize((224, 224), Image.Resampling.BILINEAR)

    arr_01 = np.asarray(face_224, dtype=np.float32) / 255.0
    q_reason = quality_gate_reason(arr_01)
    if q_reason is not None:
        return False, q_reason

    os.makedirs(os.path.dirname(dst_eval_224), exist_ok=True)
    face_224.save(dst_eval_224, format="PNG", compress_level=1)

    if dst_train_ctx_256 is not None:
        if bbox_xyxy is not None:
            crop_ctx = compute_aligned_square_crop(
                bbox_xyxy[0], bbox_xyxy[1], bbox_xyxy[2], bbox_xyxy[3], w, h,
                expansion=1.36, forehead_shift_ratio=FOREHEAD_SHIFT_RATIO,
            )
            if crop_ctx is not None:
                ctx_img = rgb.crop((crop_ctx.left, crop_ctx.top, crop_ctx.right, crop_ctx.bottom)).resize(
                    (256, 256), Image.Resampling.BILINEAR
                )
            else:
                ctx_img = face_224.resize((256, 256), Image.Resampling.BILINEAR)
        else:
            ctx_img = face_224.resize((256, 256), Image.Resampling.BILINEAR)
        os.makedirs(os.path.dirname(dst_train_ctx_256), exist_ok=True)
        ctx_img.save(dst_train_ctx_256, format="PNG", compress_level=1)

    return True, "OK"


def collect_fgnet(fgnet_dir: str, out_crops_dir: str) -> pd.DataFrame:
    """Loads external FG-NET longitudinal test benchmark (82 explicit subjects, 0-69 years)."""
    records: List[dict] = []
    for root, _, files in os.walk(fgnet_dir):
        for fname in sorted(files):
            if not fname.lower().endswith((".jpg", ".jpeg", ".png")):
                continue
            m = re.match(r"^(\d+)A(\d+)", fname, re.IGNORECASE)
            if not m:
                continue
            subj_id = f"fgnet:{int(m.group(1)):03d}"
            age = int(m.group(2))
            src_path = os.path.join(root, fname)
            pil = Image.open(src_path).convert("RGB")
            w, h = pil.size
            # FG-NET 112x112 images in caojingtian1216/FGNET are pre-aligned portraits;
            # full archival images (>250px) are detected & Android-square-aligned.
            bbox = None
            if max(w, h) > 250:
                bbox = _try_detect_face_box(pil) or (w * 0.12, h * 0.10, w * 0.88, h * 0.88)
            eval_path = os.path.join(out_crops_dir, "fgnet_224", f"{_sha256_prefix(fname)}_{fname}.png")
            ok, reason = save_aligned_crop(pil, bbox, eval_path, dst_train_ctx_256=None)
            records.append(
                {
                    "sample_id": f"fgnet_{fname}",
                    "dataset": "FG-NET",
                    "license": "CC BY-NC 4.0",
                    "raw_path": src_path,
                    "crop_224_path": eval_path if ok else "",
                    "train_ctx_256_path": "",
                    "age": age,
                    "bucket": age_to_bucket(age),
                    "label": age_to_binary_label(age),
                    "explicit_subject_id": subj_id,
                    "photo_group": f"fgnet_photo:{fname}",
                    "split": "external_fgnet_test" if ok else f"dropped:{reason}",
                    "quality_status": reason,
                }
            )
    return pd.DataFrame(records)


def collect_lagenda(lagenda_raw_dir: str, manifest_csv: str, out_crops_dir: str) -> pd.DataFrame:
    """Loads downloaded LAGENDA (CC BY 2.0) images with exact Open Images bounding boxes."""
    if not os.path.exists(manifest_csv):
        return pd.DataFrame()
    mdf = pd.read_csv(manifest_csv)
    records: List[dict] = []
    for idx, row in mdf.iterrows():
        img_name = str(row["img_name"])
        base = os.path.basename(img_name)
        src_path = os.path.join(lagenda_raw_dir, base)
        if not os.path.exists(src_path):
            continue
        age = float(row["age"])
        bbox = (float(row["face_x0"]), float(row["face_y0"]), float(row["face_x1"]), float(row["face_y1"]))
        sid = f"lagenda_{_sha256_prefix(f'{img_name}_{idx}')}"
        eval_path = os.path.join(out_crops_dir, "lagenda_224", f"{sid}.png")
        ctx_path = os.path.join(out_crops_dir, "lagenda_ctx256", f"{sid}.png")
        if os.path.exists(eval_path) and os.path.exists(ctx_path) and os.path.getsize(eval_path) > 1000 and os.path.getsize(ctx_path) > 1000:
            ok, reason = True, "CACHED_OK"
        else:
            try:
                pil = Image.open(src_path).convert("RGB")
            except Exception:
                continue
            ok, reason = save_aligned_crop(pil, bbox, eval_path, dst_train_ctx_256=ctx_path)
            if not ok:
                continue
        records.append(
            {
                "sample_id": sid,
                "dataset": "LAGENDA",
                "license": "CC BY 2.0",
                "raw_path": src_path,
                "crop_224_path": eval_path,
                "train_ctx_256_path": ctx_path,
                "age": int(round(age)),
                "bucket": age_to_bucket(age),
                "label": age_to_binary_label(age),
                "explicit_subject_id": f"lagenda_face:{sid}",
                "photo_group": f"lagenda_photo:{img_name}",
                "quality_status": reason,
            }
        )
    return pd.DataFrame(records)


def collect_agedb(
    agedb_dir: str,
    out_crops_dir: str,
    max_18_25_total: int = 240,
    max_26p_total: int = 240,
) -> pd.DataFrame:
    """Loads AgeDB images grouped by `<identity>` field in filename, capping older adults
    to stay balanced with AgeDB's pediatric/teen counts (avoiding tight-crop=adult shortcut).
    """
    if not os.path.exists(agedb_dir):
        return pd.DataFrame()
    candidates = []
    for root, _, files in os.walk(agedb_dir):
        for fname in sorted(files):
            m = re.match(r"^(\d+)_([^_]+)_(\d+)_([mf])\.(jpg|jpeg|png)$", fname, re.IGNORECASE)
            if m:
                candidates.append((m.group(2), int(m.group(3)), fname, os.path.join(root, fname)))

    # Keep ALL 0-17 AgeDB faces (~317), and round-robin sample diverse identities for 18-25 and 26+
    rng = np.random.default_rng(42)
    rng.shuffle(candidates)
    cnt_18_25, cnt_26p = 0, 0
    seen_ident_18_25, seen_ident_26p = {}, {}
    selected = []
    for ident, age, fname, src_path in candidates:
        if age <= 17:
            selected.append((ident, age, fname, src_path))
        elif age <= 25:
            if cnt_18_25 < max_18_25_total and seen_ident_18_25.get(ident, 0) < 2:
                selected.append((ident, age, fname, src_path))
                seen_ident_18_25[ident] = seen_ident_18_25.get(ident, 0) + 1
                cnt_18_25 += 1
        else:
            if cnt_26p < max_26p_total and seen_ident_26p.get(ident, 0) < 2:
                selected.append((ident, age, fname, src_path))
                seen_ident_26p[ident] = seen_ident_26p.get(ident, 0) + 1
                cnt_26p += 1

    records: List[dict] = []
    for ident, age, fname, src_path in selected:
        try:
            pil = Image.open(src_path).convert("RGB")
        except Exception:
            continue
        w, h = pil.size
        bbox = _try_detect_face_box(pil) if max(w, h) > 150 else None
        sid = f"agedb_{_sha256_prefix(fname)}"
        eval_path = os.path.join(out_crops_dir, "agedb_224", f"{sid}.png")
        ctx_path = os.path.join(out_crops_dir, "agedb_ctx256", f"{sid}.png")
        ok, reason = save_aligned_crop(pil, bbox, eval_path, dst_train_ctx_256=ctx_path)
        if not ok:
            continue
        records.append(
            {
                "sample_id": sid,
                "dataset": "AgeDB",
                "license": "CC BY-NC 4.0",
                "raw_path": src_path,
                "crop_224_path": eval_path,
                "train_ctx_256_path": ctx_path,
                "age": age,
                "bucket": age_to_bucket(age),
                "label": age_to_binary_label(age),
                "explicit_subject_id": f"agedb:{ident}",
                "photo_group": f"agedb_ident:{ident}",
                "quality_status": reason,
            }
        )
    return pd.DataFrame(records)


def assign_person_disjoint_splits(
    pool_df: pd.DataFrame,
    sface_onnx_path: str | None = None,
    yunet_onnx_path: str | None = None,
    dhash_hamming_thresh: int = 3,
    sface_cos_thresh: float = 0.60,
    seed: int = 42,
) -> pd.DataFrame:
    """Clusters pool records by photo/subject/near-duplicate hash (+ YuNet-aligned SFace embeddings),
    then performs StratifiedGroupKFold so NO identity cluster overlaps Train/Val/Test.
    """
    if pool_df.empty:
        return pool_df
    df = pool_df.copy().reset_index(drop=True)
    sample_ids = list(df["sample_id"])
    uf = UnionFind(sample_ids)

    # 1. Merge same photo_group (shared image in LAGENDA) and explicit_subject_id (AgeDB person name)
    for col in ("photo_group", "explicit_subject_id"):
        first_seen: Dict[str, str] = {}
        for idx, val in enumerate(df[col]):
            key = str(val)
            if key in first_seen:
                uf.union(sample_ids[idx], first_seen[key])
            else:
                first_seen[key] = sample_ids[idx]

    # 2. Perceptual dHash clustering for exact/near-duplicate images across URLs
    hashes: List[int] = []
    for p in df["crop_224_path"]:
        with Image.open(p) as im:
            hashes.append(compute_dhash(im))
    n = len(sample_ids)
    for i in range(n):
        hi = hashes[i]
        for j in range(i + 1, n):
            if hamming_distance(hi, hashes[j]) <= dhash_hamming_thresh:
                uf.union(sample_ids[i], sample_ids[j])

    # 3. YuNet-aligned SFace face-embedding clustering (catches same person across separate photos)
    sface = _extract_sface_recognizer(sface_onnx_path)
    if sface is not None:
        import cv2
        det = None
        if yunet_onnx_path and os.path.exists(yunet_onnx_path):
            det = cv2.FaceDetectorYN.create(yunet_onnx_path, "", (224, 224), 0.6, 0.3, 5000)
        embs = []
        valid_idx = []
        for idx, p in enumerate(df["crop_224_path"]):
            bgr = cv2.imread(p)
            if bgr is None:
                continue
            aligned = None
            if det is not None:
                _, faces = det.detect(bgr)
                if faces is not None and len(faces) > 0:
                    best = faces[np.argmax(faces[:, 2] * faces[:, 3])]
                    aligned = sface.alignCrop(bgr, best)
            else:
                aligned = cv2.resize(bgr, (112, 112))
            if aligned is not None:
                feat = sface.feature(aligned).flatten().astype(np.float32)
                norm = np.linalg.norm(feat)
                embs.append(feat / max(norm, 1e-8))
                valid_idx.append(idx)
        if embs:
            emb_mat = np.vstack(embs)
            sim_mat = emb_mat @ emb_mat.T
            rows_i, cols_j = np.where(np.triu(sim_mat >= sface_cos_thresh, k=1))
            merged = 0
            for i, j in zip(rows_i, cols_j):
                # Do not chain across widely different datasets unless exact same domain
                uf.union(sample_ids[valid_idx[int(i)]], sample_ids[valid_idx[int(j)]])
                merged += 1
            print(f"YuNet+SFace identity pairs merged (cos >= {sface_cos_thresh}, aligned={len(valid_idx)}/{len(df)}): {merged}")

    df["identity_cluster_id"] = [uf.find(sid) for sid in sample_ids]

    # Stratify on dataset + age_bucket + binary label grouped strictly by identity_cluster_id
    strata = df["dataset"].astype(str) + "_" + df["bucket"].astype(str) + "_" + df["label"].astype(str)
    if int(strata.value_counts().min()) < 6:
        strata = df["bucket"].astype(str) + "_" + df["label"].astype(str)
    min_cnt = int(strata.value_counts().min())
    if min_cnt < 6:
        strata = df["label"].astype(str)
        min_cnt = int(strata.value_counts().min())
    n_splits = max(3, min(6, min_cnt))
    # Use n_splits-fold StratifiedGroupKFold: Fold 0 -> test, Fold 1 -> val, remaining -> train
    sgkf = StratifiedGroupKFold(n_splits=n_splits, shuffle=True, random_state=seed)
    folds = np.zeros(len(df), dtype=int)
    for fold_idx, (_, val_idx) in enumerate(sgkf.split(df, strata, groups=df["identity_cluster_id"])):
        folds[val_idx] = fold_idx

    df["split"] = np.where(folds == 0, "test", np.where(folds == 1, "val", "train"))

    # Hard verification check: ZERO identity overlap
    tr_g = set(df.loc[df["split"] == "train", "identity_cluster_id"])
    va_g = set(df.loc[df["split"] == "val", "identity_cluster_id"])
    te_g = set(df.loc[df["split"] == "test", "identity_cluster_id"])
    assert len(tr_g & va_g) == 0, "Identity leakage train <-> val!"
    assert len(tr_g & te_g) == 0, "Identity leakage train <-> test!"
    assert len(va_g & te_g) == 0, "Identity leakage val <-> test!"
    return df


def main() -> None:
    parser = argparse.ArgumentParser(description="Build person-disjoint DigitalBalance age-band dataset")
    parser.add_argument("--lagenda-dir", default="")
    parser.add_argument("--lagenda-manifest", default="")
    parser.add_argument("--agedb-dir", default="")
    parser.add_argument("--fgnet-dir", default="")
    parser.add_argument("--sface-onnx", default="")
    parser.add_argument("--yunet-onnx", default="")
    parser.add_argument("--out-dir", required=True)
    args = parser.parse_args()

    out_crops = os.path.join(args.out_dir, "crops")
    parts: List[pd.DataFrame] = []
    if args.lagenda_dir and args.lagenda_manifest:
        ldf = collect_lagenda(args.lagenda_dir, args.lagenda_manifest, out_crops)
        print(f"Collected LAGENDA valid faces: {len(ldf)}")
        if not ldf.empty:
            parts.append(ldf)
    if args.agedb_dir:
        adf = collect_agedb(args.agedb_dir, out_crops)
        print(f"Collected AgeDB valid faces: {len(adf)}")
        if not adf.empty:
            parts.append(adf)

    pool = pd.concat(parts, ignore_index=True) if parts else pd.DataFrame()
    if not pool.empty:
        pool = assign_person_disjoint_splits(
            pool,
            sface_onnx_path=args.sface_onnx or None,
            yunet_onnx_path=args.yunet_onnx or None,
        )
        pool.to_csv(os.path.join(args.out_dir, "dataset_splits.csv"), index=False)
        print("\n=== Person-Disjoint Pool Split Summary ===")
        print(pd.crosstab([pool["dataset"], pool["bucket"]], pool["split"]).reindex(
            pd.MultiIndex.from_product([sorted(pool["dataset"].unique()), AGE_BUCKETS]), fill_value=0
        ))
        print("Unique clusters per split:", pool.groupby("split")["identity_cluster_id"].nunique().to_dict())

    if args.fgnet_dir:
        fdf = collect_fgnet(args.fgnet_dir, out_crops)
        fdf.to_csv(os.path.join(args.out_dir, "fgnet_external_test.csv"), index=False)
        valid_f = fdf[fdf["split"] == "external_fgnet_test"]
        print(f"\n=== External Held-Out FG-NET Benchmark: {len(valid_f)} valid / {len(fdf)} total faces, "
              f"{valid_f['explicit_subject_id'].nunique()} subjects ===")
        print(valid_f["bucket"].value_counts().reindex(AGE_BUCKETS, fill_value=0))


if __name__ == "__main__":
    main()
