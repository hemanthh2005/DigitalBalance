"""Evaluate existing baseline (`model_age_nonq.tflite`) vs new calibrated TFLite classifiers.

Reports separately across all required cohorts (`0-5`, `6-10`, `11-14`, `15-17`, `18-25`, `26+`)
on person-disjoint held-out test sets:
- Child False Acceptance Rate (Child FAR): 0-14 misclassified as PERMITTED
- Child Detection Recall & Precision
- Permitted Classification Recall, Precision, & False Rejection Rate
- Uncertain Abstention Rate
- 3-way confusion counts, ECE, confidence distributions (mean/std/p10/p50/p90)
- Single-frame AND simulated 5-frame camera-burst aggregation evaluation
- Host CPU inference latency (p50/p95).
"""

from __future__ import annotations

import argparse
import json
import os
import time
from typing import Dict, List, Tuple

import numpy as np
import pandas as pd
from PIL import Image, ImageEnhance

os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "2")
import tensorflow as tf

from preprocessing import AGE_BUCKETS


def sigmoid(x: np.ndarray) -> np.ndarray:
    x_clip = np.clip(x, -40.0, 40.0)
    return 1.0 / (1.0 + np.exp(-x_clip))


def expected_calibration_error(probs: np.ndarray, labels: np.ndarray, n_bins: int = 10) -> float:
    bins = np.linspace(0.0, 1.0, n_bins + 1)
    ece = 0.0
    n = max(1, len(labels))
    for lo, hi in zip(bins[:-1], bins[1:]):
        mask = (probs >= lo) & (probs < hi if hi < 1.0 else probs <= hi)
        if mask.sum() == 0:
            continue
        ece += (mask.sum() / float(n)) * abs(float(labels[mask].mean()) - float(probs[mask].mean()))
    return float(ece)


def load_resized_rgb_01(paths: List[str], size: int) -> np.ndarray:
    arrs = []
    for p in paths:
        with Image.open(p) as im:
            rgb = im.convert("RGB").resize((size, size), Image.Resampling.BILINEAR)
            arrs.append(np.asarray(rgb, dtype=np.float32) / 255.0)
    return np.stack(arrs, axis=0)


def generate_5frame_burst(paths: List[str], size: int, seed: int = 42) -> np.ndarray:
    """Generates 5 mildly jittered mobile-camera-like frames per sample `[N, 5, H, W, 3]`."""
    rng = np.random.default_rng(seed)
    bursts = np.empty((len(paths), 5, size, size, 3), dtype=np.float32)
    for idx, p in enumerate(paths):
        with Image.open(p) as im:
            rgb = im.convert("RGB")
            w, h = rgb.size
            # Frame 0: clean unjittered eval frame
            bursts[idx, 0] = np.asarray(rgb.resize((size, size), Image.Resampling.BILINEAR), dtype=np.float32) / 255.0
            for f in range(1, 5):
                # Micro-jitter in crop margins (0.94..1.0), horizontal flip 30%, brightness/contrast ±7%
                crop_frac = float(rng.uniform(0.92, 0.99))
                cw = max(16, int(w * crop_frac))
                ch = max(16, int(h * crop_frac))
                dx = int(rng.integers(0, max(1, w - cw + 1)))
                dy = int(rng.integers(0, max(1, h - ch + 1)))
                frame_im = rgb.crop((dx, dy, dx + cw, dy + ch)).resize((size, size), Image.Resampling.BILINEAR)
                if rng.random() < 0.3:
                    frame_im = frame_im.transpose(Image.Transpose.FLIP_LEFT_RIGHT)
                frame_im = ImageEnhance.Brightness(frame_im).enhance(float(rng.uniform(0.93, 1.07)))
                frame_im = ImageEnhance.Contrast(frame_im).enhance(float(rng.uniform(0.93, 1.07)))
                bursts[idx, f] = np.asarray(frame_im, dtype=np.float32) / 255.0
    return bursts


def infer_tflite(tflite_path: str, inputs: np.ndarray) -> tuple[np.ndarray, float, float]:
    interp = tf.lite.Interpreter(model_path=tflite_path, num_threads=4)
    interp.allocate_tensors()
    in_det = interp.get_input_details()[0]
    out_det = interp.get_output_details()[0]
    preds = []
    latencies_ms = []
    for i in range(len(inputs)):
        t0 = time.perf_counter()
        interp.set_tensor(in_det["index"], inputs[i : i + 1].astype(np.float32))
        interp.invoke()
        preds.append(float(interp.get_tensor(out_det["index"])[0][0]))
        latencies_ms.append((time.perf_counter() - t0) * 1000.0)
    arr = np.asarray(preds, dtype=np.float64)
    p50 = float(np.percentile(latencies_ms, 50)) if latencies_ms else 0.0
    p95 = float(np.percentile(latencies_ms, 95)) if latencies_ms else 0.0
    return arr, p50, p95


def classify_legacy_single(ages_years: np.ndarray) -> np.ndarray:
    out = np.full(len(ages_years), "UNCERTAIN", dtype=object)
    out[ages_years < 18.0] = "CHILD"
    out[ages_years >= 24.5] = "PERMITTED"
    return out


def classify_legacy_5frame(ages_burst: np.ndarray) -> np.ndarray:
    """Replicates existing `AgeBandClassifier.evaluateWindow` exact legacy age rules."""
    out = []
    for win in ages_burst:
        s = sorted(win.tolist())
        med = float(np.median(s))
        min_a, max_a = s[0], s[-1]
        spread = max_a - min_a
        q25 = s[len(s) // 4]
        mean_a = float(np.mean(s))
        std_a = float(np.std(s))
        child_cnt = sum(1 for a in s if a < 19.0)
        strong_child = sum(1 for a in s if a < 16.5)
        if (med < 18.0 and (child_cnt / len(s)) >= 0.70) or (strong_child * 5 >= len(s) * 3 and med < 19.5):
            out.append("CHILD")
        elif std_a > 4.0 or spread > 9.0 or child_cnt > 0:
            out.append("UNCERTAIN")
        elif med >= 24.5 and mean_a >= 24.0 and q25 >= 22.5 and min_a >= 20.5:
            out.append("PERMITTED")
        else:
            out.append("UNCERTAIN")
    return np.asarray(out, dtype=object)


def classify_calibrated_single(probs: np.ndarray, t_child: float, t_permitted: float) -> np.ndarray:
    out = np.full(len(probs), "UNCERTAIN", dtype=object)
    out[probs <= t_child] = "CHILD"
    out[probs >= t_permitted] = "PERMITTED"
    return out


def classify_calibrated_5frame(
    probs_burst: np.ndarray,
    t_child: float,
    t_permitted: float,
    max_prob_std: float = 0.14,
    max_prob_spread: float = 0.32,
) -> np.ndarray:
    """Mirrors Android probability-space 5-frame aggregation policy."""
    t_child_strong = max(0.12, t_child - 0.10)
    t_perm_frame_min = max(t_child + 0.08, t_permitted - 0.15)
    out = []
    for win in probs_burst:
        s = sorted(win.tolist())
        n = len(s)
        med = float(np.median(s))
        min_p, max_p = s[0], s[-1]
        spread = max_p - min_p
        q25 = s[n // 4]
        mean_p = float(np.mean(s))
        std_p = float(np.std(s))
        child_cnt = sum(1 for p in s if p <= t_child)
        strong_child_cnt = sum(1 for p in s if p <= t_child_strong)

        if (med <= t_child and child_cnt * 2 > n) or (strong_child_cnt * 5 >= n * 3 and med <= t_child + 0.06):
            out.append("CHILD")
        elif child_cnt > 0 or std_p > max_prob_std or spread > max_prob_spread:
            out.append("UNCERTAIN")
        elif med >= t_permitted and mean_p >= (t_permitted - 0.02) and q25 >= (t_permitted - 0.05) and min_p >= t_perm_frame_min:
            out.append("PERMITTED")
        else:
            out.append("UNCERTAIN")
    return np.asarray(out, dtype=object)


def wilson_ci_95(k: int, n: int, z: float = 1.959964) -> list[float]:
    if n <= 0:
        return [0.0, 0.0]
    p = k / float(n)
    denom = 1.0 + (z * z) / n
    center = (p + (z * z) / (2.0 * n)) / denom
    half = (z * np.sqrt((p * (1.0 - p) + (z * z) / (4.0 * n)) / n)) / denom
    return [round(float(max(0.0, center - half)), 4), round(float(min(1.0, center + half)), 4)]


def summarize_predictions(
    df: pd.DataFrame,
    preds: np.ndarray,
    conf_or_score: np.ndarray,
    dataset_name: str,
    model_label: str,
    probs_for_ece: np.ndarray | None = None,
) -> dict:
    sub = df.copy().reset_index(drop=True)
    sub["pred"] = preds
    sub["score"] = conf_or_score

    overall_child = sub[sub["label"] == 0]
    overall_perm = sub[sub["label"] == 1]

    c_far_k = int((overall_child["pred"] == "PERMITTED").sum())
    c_rec_k = int((overall_child["pred"] == "CHILD").sum())
    child_far = float(c_far_k / len(overall_child)) if len(overall_child) else 0.0
    child_recall = float(c_rec_k / len(overall_child)) if len(overall_child) else 0.0
    child_unc = float((overall_child["pred"] == "UNCERTAIN").mean()) if len(overall_child) else 0.0

    p_rec_k = int((overall_perm["pred"] == "PERMITTED").sum())
    perm_recall = float(p_rec_k / len(overall_perm)) if len(overall_perm) else 0.0
    perm_false_child = float((overall_perm["pred"] == "CHILD").mean()) if len(overall_perm) else 0.0
    perm_unc = float((overall_perm["pred"] == "UNCERTAIN").mean()) if len(overall_perm) else 0.0
    perm_frr_total = float((overall_perm["pred"] != "PERMITTED").mean()) if len(overall_perm) else 0.0

    pred_child_n = int((sub["pred"] == "CHILD").sum())
    pred_perm_n = int((sub["pred"] == "PERMITTED").sum())
    child_precision = (
        float((overall_child["pred"] == "CHILD").sum() / pred_child_n) if pred_child_n > 0 else 0.0
    )
    perm_precision = (
        float((overall_perm["pred"] == "PERMITTED").sum() / pred_perm_n) if pred_perm_n > 0 else 0.0
    )

    per_bucket: Dict[str, dict] = {}
    for b in AGE_BUCKETS:
        bdf = sub[sub["bucket"] == b]
        n = len(bdf)
        if n == 0:
            continue
        c_cnt = int((bdf["pred"] == "CHILD").sum())
        u_cnt = int((bdf["pred"] == "UNCERTAIN").sum())
        p_cnt = int((bdf["pred"] == "PERMITTED").sum())
        is_child_group = b in ("0-5", "6-10", "11-14")
        per_bucket[b] = {
            "n": n,
            "pred_CHILD": c_cnt,
            "pred_UNCERTAIN": u_cnt,
            "pred_PERMITTED": p_cnt,
            "child_FAR": round(p_cnt / n, 4) if is_child_group else None,
            "child_FAR_ci95": wilson_ci_95(p_cnt, n) if is_child_group else None,
            "child_recall": round(c_cnt / n, 4) if is_child_group else None,
            "permitted_recall": round(p_cnt / n, 4) if not is_child_group else None,
            "permitted_recall_ci95": wilson_ci_95(p_cnt, n) if not is_child_group else None,
            "permitted_false_child": round(c_cnt / n, 4) if not is_child_group else None,
            "uncertain_rate": round(u_cnt / n, 4),
            "score_mean": round(float(bdf["score"].mean()), 4),
            "score_std": round(float(bdf["score"].std(ddof=0)), 4),
            "score_p10": round(float(np.percentile(bdf["score"], 10)), 4),
            "score_p50": round(float(np.percentile(bdf["score"], 50)), 4),
            "score_p90": round(float(np.percentile(bdf["score"], 90)), 4),
        }

    cm = {
        "actual_CHILD_0_14": {
            "pred_CHILD": int((overall_child["pred"] == "CHILD").sum()),
            "pred_UNCERTAIN": int((overall_child["pred"] == "UNCERTAIN").sum()),
            "pred_PERMITTED": int((overall_child["pred"] == "PERMITTED").sum()),
        },
        "actual_PERMITTED_15_PLUS": {
            "pred_CHILD": int((overall_perm["pred"] == "CHILD").sum()),
            "pred_UNCERTAIN": int((overall_perm["pred"] == "UNCERTAIN").sum()),
            "pred_PERMITTED": int((overall_perm["pred"] == "PERMITTED").sum()),
        },
    }

    report = {
        "dataset": dataset_name,
        "model": model_label,
        "n_total": int(len(sub)),
        "n_child_0_14": int(len(overall_child)),
        "n_permitted_15_plus": int(len(overall_perm)),
        "child_FAR": round(child_far, 4),
        "child_FAR_ci95": wilson_ci_95(c_far_k, len(overall_child)),
        "child_recall": round(child_recall, 4),
        "child_precision": round(child_precision, 4),
        "child_uncertain_rate": round(child_unc, 4),
        "permitted_recall": round(perm_recall, 4),
        "permitted_recall_ci95": wilson_ci_95(p_rec_k, len(overall_perm)),
        "permitted_precision": round(perm_precision, 4),
        "permitted_FRR_non_permitted": round(perm_frr_total, 4),
        "permitted_false_child_rate": round(perm_false_child, 4),
        "permitted_uncertain_rate": round(perm_unc, 4),
        "ece": round(expected_calibration_error(probs_for_ece, sub["label"].to_numpy()), 4)
        if probs_for_ece is not None
        else None,
        "confusion_matrix": cm,
        "per_age_group": per_bucket,
    }
    return report


def print_report(r: dict, p50_ms: float, p95_ms: float) -> None:
    print(f"\n=== [{r['dataset']}] {r['model']} (N={r['n_total']}, CPU p50={p50_ms:.2f}ms, p95={p95_ms:.2f}ms) ===")
    print(
        f"Child (0-14) N={r['n_child_0_14']}: FAR(->PERMITTED)={r['child_FAR']*100:.2f}%, "
        f"Recall={r['child_recall']*100:.2f}%, Precision={r['child_precision']*100:.2f}%, "
        f"Uncertain={r['child_uncertain_rate']*100:.2f}%"
    )
    print(
        f"Permitted (15+) N={r['n_permitted_15_plus']}: Recall={r['permitted_recall']*100:.2f}%, "
        f"Precision={r['permitted_precision']*100:.2f}%, FRR={r['permitted_FRR_non_permitted']*100:.2f}%, "
        f"FalseChild={r['permitted_false_child_rate']*100:.2f}%"
        + (f", ECE={r['ece']:.4f}" if r.get("ece") is not None else "")
    )
    for b, stats in r["per_age_group"].items():
        metric_str = (
            f"Child FAR={stats['child_FAR']*100:5.2f}%"
            if b in ("0-5", "6-10", "11-14")
            else f"Perm Recall={stats['permitted_recall']*100:5.2f}%"
        )
        print(
            f"  {b:5s} (N={stats['n']:4d}): C={stats['pred_CHILD']:3d} U={stats['pred_UNCERTAIN']:3d} "
            f"P={stats['pred_PERMITTED']:3d} | {metric_str} | "
            f"Score(mean={stats['score_mean']:.3f}, p10/50/90={stats['score_p10']:.3f}/{stats['score_p50']:.3f}/{stats['score_p90']:.3f})"
        )


def evaluate_suite(
    eval_df: pd.DataFrame,
    dataset_name: str,
    legacy_tflite: str | None,
    candidate_cfgs: List[Tuple[str, str]],
) -> List[dict]:
    results = []
    paths = eval_df["crop_224_path"].tolist()

    if legacy_tflite and os.path.exists(legacy_tflite):
        b200 = generate_5frame_burst(paths, 200, seed=42)
        flat_raw, p50, p95 = infer_tflite(legacy_tflite, b200.reshape(-1, 200, 200, 3))
        ages_burst = (flat_raw * 116.0).reshape(len(paths), 5)
        # Single-frame (clean frame 0)
        rep1 = summarize_predictions(
            eval_df, classify_legacy_single(ages_burst[:, 0]), ages_burst[:, 0],
            dataset_name, "legacy_model_age_nonq.tflite [single-frame]"
        )
        rep1["host_cpu_latency_p50_ms"] = round(p50, 3)
        rep1["host_cpu_latency_p95_ms"] = round(p95, 3)
        print_report(rep1, p50, p95)
        results.append(rep1)
        # 5-frame aggregated
        rep5 = summarize_predictions(
            eval_df, classify_legacy_5frame(ages_burst), np.median(ages_burst, axis=1),
            dataset_name, "legacy_model_age_nonq.tflite [5-frame burst]"
        )
        rep5["host_cpu_latency_p50_ms"] = round(p50 * 5, 3)
        rep5["host_cpu_latency_p95_ms"] = round(p95 * 5, 3)
        print_report(rep5, p50, p95)
        results.append(rep5)

    b224 = generate_5frame_burst(paths, 224, seed=42)
    for tflite_path, cfg_path in candidate_cfgs:
        cfg = json.load(open(cfg_path, "r", encoding="utf-8"))
        flat_logits, p50, p95 = infer_tflite(tflite_path, b224.reshape(-1, 224, 224, 3))
        bias = float(cfg.get("logit_bias", 0.0))
        probs_burst = sigmoid((flat_logits + bias) / float(cfg["temperature"])).reshape(len(paths), 5)
        t_c, t_p = float(cfg["t_child"]), float(cfg["t_permitted"])

        rep1 = summarize_predictions(
            eval_df, classify_calibrated_single(probs_burst[:, 0], t_c, t_p), probs_burst[:, 0],
            dataset_name, f"{cfg['architecture']} [single-frame]", probs_for_ece=probs_burst[:, 0]
        )
        rep1["host_cpu_latency_p50_ms"] = round(p50, 3)
        rep1["host_cpu_latency_p95_ms"] = round(p95, 3)
        rep1["model_size_bytes"] = cfg.get("model_size_bytes")
        print_report(rep1, p50, p95)
        results.append(rep1)

        rep5 = summarize_predictions(
            eval_df, classify_calibrated_5frame(probs_burst, t_c, t_p), np.median(probs_burst, axis=1),
            dataset_name, f"{cfg['architecture']} [5-frame burst]", probs_for_ece=np.median(probs_burst, axis=1)
        )
        rep5["host_cpu_latency_p50_ms"] = round(p50 * 5, 3)
        rep5["host_cpu_latency_p95_ms"] = round(p95 * 5, 3)
        rep5["model_size_bytes"] = cfg.get("model_size_bytes")
        print_report(rep5, p50, p95)
        results.append(rep5)

    return results


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--splits-csv", default="")
    parser.add_argument("--fgnet-csv", default="")
    parser.add_argument("--legacy-tflite", default="")
    parser.add_argument("--models-dir", required=True)
    parser.add_argument("--out-json", required=True)
    args = parser.parse_args()

    candidate_cfgs = []
    if args.models_dir and os.path.isdir(args.models_dir):
        for fname in sorted(os.listdir(args.models_dir)):
            if fname.endswith("_config.json"):
                cfg_p = os.path.join(args.models_dir, fname)
                cfg = json.load(open(cfg_p, "r", encoding="utf-8"))
                tfl_p = os.path.join(args.models_dir, cfg["tflite_file"])
                if os.path.exists(tfl_p):
                    candidate_cfgs.append((tfl_p, cfg_p))

    all_reports = []
    if args.splits_csv and os.path.exists(args.splits_csv):
        sdf = pd.read_csv(args.splits_csv)
        test_df = sdf[sdf["split"] == "test"].reset_index(drop=True)
        if not test_df.empty:
            all_reports.extend(
                evaluate_suite(test_df, "Held-Out Person-Disjoint Test Split", args.legacy_tflite or None, candidate_cfgs)
            )
    if args.fgnet_csv and os.path.exists(args.fgnet_csv):
        fdf = pd.read_csv(args.fgnet_csv)
        fvalid = fdf[fdf["split"] == "external_fgnet_test"].reset_index(drop=True)
        if not fvalid.empty:
            all_reports.extend(
                evaluate_suite(fvalid, "External Unseen FG-NET (82 Subjects)", args.legacy_tflite or None, candidate_cfgs)
            )

    with open(args.out_json, "w", encoding="utf-8") as f:
        json.dump(all_reports, f, indent=2)
    print(f"\nWrote evaluation report JSON: {args.out_json}")


if __name__ == "__main__":
    main()
