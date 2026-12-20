# DigitalBalance Age-Band Classifier Pipeline (`0–14 CHILD` vs `15+ PERMITTED`)

Reproducible training, calibration, TFLite conversion, and person-disjoint evaluation pipeline replacing the legacy UTKFace continuous-age regression CNN (`model_age_nonq.tflite`).

## Pipeline Modules
- `preprocessing.py` — Exact Python mirror of Android `TfliteAgeEstimator.computeUtkFaceAlignedSquareCrop` (`1.18x` square expansion, `-6%` forehead shift, RGB `[0.0, 1.0]`, luma/contrast gate), `dHash`, and `UnionFind`.
- `dataset_builder.py` — Loads approved datasets (`LAGENDA CC BY 2.0`, `AgeDB CC BY-NC 4.0`, and held-out external `FG-NET CC BY-NC 4.0`), builds aligned crops, clusters identities with photo grouping + `dHash` + YuNet-aligned `SFace` embeddings (`cos >= 0.60`), and splits with `StratifiedGroupKFold` (`0` identity overlap).
- `train_and_export.py` — Trains `MobileNetV3-Small` and `EfficientNet-B0`, runs focal weighted BCE training, calibrates logits on Validation NLL, selects Child-FAR-constrained `(t_child, t_permitted)` thresholds, exports FP32 `.tflite` via frozen `ConcreteFunction`, verifies numerical parity (`< 5e-4`), and records FlatBuffer ops.
- `evaluate_models.py` — Side-by-side single-frame and 5-frame camera-burst benchmark harness across `0–5`, `6–10`, `11–14`, `15–17`, `18–25`, and `26+` with Child FAR, Permitted Recall, Confusion Matrices, 95% Wilson CIs, ECE, and CPU latency.
- `test_pipeline.py` — `pytest` unit tests covering boundary mapping (`0–14` vs `15+`), Android crop geometry parity, quality gates, and identity-disjoint split enforcement.

## Candidate Selection Summary (Pre-Post-Exam Expansion)
1. **Selected Android Model (`mobilenet_v3_small_age_band_v1.tflite`, `3.74 MB`)**:
   - Pure `LAGENDA` (`CC BY 2.0`) `MobileNetV3-Small` (`T=1.1904`, `t_child=0.28`, `t_permitted=0.64`).
   - Held-out `LAGENDA Test (N=318, 222 clusters)` 5-frame burst: **`2.52%` Child FAR** (`0–5`: `0.00%`, `6–10`: `3.33%`, `11–14`: `3.85%`), **`69.18%` Child Recall**, **`37.74%` Permitted Recall** (`51.57%` Uncertain -> PIN fallback).
   - External unseen `FG-NET (N=1,002, 82 subjects)` 5-frame burst: **`6.97%` Child FAR** (`0–5`: `0.43%`, `6–10`: `4.49%`, `11–14`: `21.64%`), **`59.82%` Child Recall**, **`59.74%` Permitted Recall**.
   - Contrast vs Legacy `model_age_nonq.tflite`: legacy 5-frame Child FAR was **`35.22%`** on `LAGENDA` (`48.33%` on `6–10`) and **`20.37%`** on `FG-NET` (`22.47%` on `6–10`).
2. **Preserved Post-Exam Research Work (In Conversation Scratch)**:
   - Additional `LAGENDA-V2` downloaded dataset (`2,830` faces, `0` identity overlap verified against `N=318` test set, checkpoint `mobilenet_v3_small_best.weights.h5` reached `val_age_logit_auc = 0.8906`) is preserved cleanly so full LAGENDA-V2 training/re-calibration can resume cleanly after exams.
