"""Train, calibrate, export, and verify TFLite age-band classifiers.

Supports comparing `mobilenet_v3_small` vs `efficientnet_b0` on a strictly
person-disjoint `dataset_splits.csv` (CHILD = 0-14, PERMITTED = 15+).

Improvements over single-head weighted BCE:
- Multi-task training head: binary CHILD-vs-PERMITTED logit + auxiliary
  continuous normalized-age Huber head (`age / 65.0`, weight 0.35) encouraging
  monotone age representation; auxiliary head is dropped cleanly on TFLite export.
- AdamW regularization (`weight_decay=2e-4`) and higher head dropout (`0.35`)
  to prevent overfitting on modest-sized pediatric splits.
- Balanced age-bucket weighting across 0-5, 6-10, 11-14, 15-17, 18-25, 26+ with
  asymmetric penalty on child false-acceptance risk.
- Post-hoc 2-parameter Platt scaling (`p = sigmoid((logit + bias) / T)`) fitted on
  Validation NLL to eliminate weighted-loss logit shift and minimize ECE, followed
  by Child-FAR-constrained `(t_child, t_permitted)` threshold calibration.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from typing import Dict, Tuple

import numpy as np
import pandas as pd
from scipy.optimize import minimize

os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "2")
import tensorflow as tf
from tensorflow import keras
from tensorflow.keras import layers

from preprocessing import AGE_BUCKETS


def compute_binary_weights(df: pd.DataFrame, child_fp_multiplier: float = 1.6) -> np.ndarray:
    """Balances age buckets across 0-5..26+ with conservative weight on child examples."""
    counts = df["bucket"].value_counts().to_dict()
    max_cnt = max(counts.values())
    raw_weights = np.zeros(len(df), dtype=np.float32)
    for i, row in enumerate(df.itertuples(index=False)):
        b_cnt = max(1, counts.get(row.bucket, 1))
        w = (max_cnt / float(b_cnt)) ** 0.50
        if int(row.label) == 0:
            w *= child_fp_multiplier
            if row.bucket in ("6-10", "11-14"):
                w *= 1.15
        raw_weights[i] = w
    raw_weights /= max(1e-6, float(raw_weights.mean()))
    return raw_weights


def build_classifier(arch: str, input_size: int = 224, dropout: float = 0.35) -> tuple[keras.Model, keras.Model]:
    """Returns `(train_model, export_model)`.

    - `train_model` outputs `{"age_logit": [B, 1], "aux_age": [B, 1]}` for multi-task training.
    - `export_model` outputs ONLY `[B, 1]` `age_logit` taking FP32 RGB in `[0.0, 1.0]`.
    """
    inputs = keras.Input(shape=(input_size, input_size, 3), dtype=tf.float32, name="rgb_01")

    if arch == "mobilenet_v3_small":
        x = layers.Rescaling(scale=2.0, offset=-1.0, name="scale_01_to_m1p1")(inputs)
        backbone = keras.applications.MobileNetV3Small(
            input_shape=(input_size, input_size, 3),
            alpha=1.0,
            include_top=False,
            include_preprocessing=False,
            weights="imagenet",
        )
        fine_tune_from = 65
    elif arch == "efficientnet_b0":
        x = layers.Rescaling(scale=255.0, offset=0.0, name="scale_01_to_255")(inputs)
        backbone = keras.applications.EfficientNetB0(
            input_shape=(input_size, input_size, 3),
            include_top=False,
            weights="imagenet",
        )
        fine_tune_from = 140
    else:
        raise ValueError(f"Unsupported architecture: {arch}")

    backbone.trainable = False
    feats = backbone(x, training=False)
    pooled = layers.GlobalAveragePooling2D(name="gap")(feats)
    dropped1 = layers.Dropout(dropout, name="head_dropout_1")(pooled)
    proj = layers.Dense(128, activation="relu", name="age_proj")(dropped1)
    dropped2 = layers.Dropout(dropout * 0.7, name="head_dropout_2")(proj)
    logits = layers.Dense(1, activation=None, name="age_logit")(dropped2)
    aux_age = layers.Dense(1, activation="sigmoid", name="aux_age")(dropped2)

    train_model = keras.Model(
        inputs=inputs,
        outputs={"age_logit": logits, "aux_age": aux_age},
        name=f"digitalbalance_{arch}_train",
    )
    export_model = keras.Model(inputs=inputs, outputs=logits, name=f"digitalbalance_{arch}")
    train_model._backbone_ref = backbone  # type: ignore[attr-defined]
    train_model._fine_tune_from = fine_tune_from  # type: ignore[attr-defined]
    return train_model, export_model


def focal_bce_from_logits(gamma: float = 1.5):
    def loss_fn(y_true: tf.Tensor, logits: tf.Tensor) -> tf.Tensor:
        y_true = tf.cast(y_true, tf.float32)
        logits = tf.cast(logits, tf.float32)
        bce = tf.nn.sigmoid_cross_entropy_with_logits(labels=y_true, logits=logits)
        probs = tf.sigmoid(logits)
        p_t = y_true * probs + (1.0 - y_true) * (1.0 - probs)
        modulating = tf.pow(tf.clip_by_value(1.0 - p_t, 1e-6, 1.0), gamma)
        return tf.squeeze(modulating * bce, axis=-1)
    return loss_fn


def make_tf_dataset(
    df: pd.DataFrame,
    is_train: bool,
    batch_size: int = 32,
    input_size: int = 224,
    weights: np.ndarray | None = None,
) -> tf.data.Dataset:
    paths = (
        df["train_ctx_256_path"].where(df["train_ctx_256_path"].str.len() > 0, df["crop_224_path"]).tolist()
        if is_train
        else df["crop_224_path"].tolist()
    )
    labels = df["label"].to_numpy(dtype=np.float32)[:, None]
    norm_ages = np.clip(df["age"].to_numpy(dtype=np.float32) / 65.0, 0.0, 1.0)[:, None]
    if weights is None:
        weights = np.ones(len(df), dtype=np.float32)

    ds = tf.data.Dataset.from_tensor_slices((paths, labels, norm_ages, weights))
    if is_train:
        ds = ds.shuffle(buffer_size=max(256, len(df)), seed=42, reshuffle_each_iteration=True)

    def _load_and_aug(path, label, aux_age, weight):
        raw = tf.io.read_file(path)
        img = tf.image.decode_png(raw, channels=3)
        img = tf.image.convert_image_dtype(img, tf.float32)  # [0, 1]

        if is_train:
            scale_frac = tf.random.uniform([], minval=0.80, maxval=0.98)
            crop_dim = tf.cast(tf.round(scale_frac * tf.cast(tf.shape(img)[0], tf.float32)), tf.int32)
            crop_dim = tf.maximum(crop_dim, 64)
            img = tf.image.random_crop(img, size=[crop_dim, crop_dim, 3])
            img = tf.image.resize(img, [input_size, input_size], method="bilinear")
            img = tf.image.random_flip_left_right(img)
            img = tf.image.random_brightness(img, max_delta=0.12)
            img = tf.image.random_contrast(img, lower=0.76, upper=1.30)
            img = tf.image.random_saturation(img, lower=0.60, upper=1.38)
            if tf.random.uniform([]) < 0.10:
                gray = tf.image.rgb_to_grayscale(img)
                img = tf.image.grayscale_to_rgb(gray)
            img = tf.clip_by_value(img, 0.0, 1.0)
        else:
            img = tf.image.resize(img, [input_size, input_size], method="bilinear")
            img = tf.clip_by_value(img, 0.0, 1.0)
        targets = {"age_logit": label, "aux_age": aux_age}
        sw = {"age_logit": weight, "aux_age": tf.ones_like(weight)}
        return img, targets, sw

    ds = ds.map(_load_and_aug, num_parallel_calls=tf.data.AUTOTUNE)
    ds = ds.batch(batch_size).prefetch(tf.data.AUTOTUNE)
    return ds


def sigmoid_np(x: np.ndarray) -> np.ndarray:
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


def fit_platt_and_thresholds(
    val_logits: np.ndarray, val_labels: np.ndarray, val_ages: np.ndarray
) -> Dict[str, float]:
    """Fits 2-parameter Platt scaling `p = sigmoid((z + logit_bias) / temperature)` on NLL
    and calibrates `(t_child, t_permitted)` prioritizing low Child FAR with practical 18+ recall.
    """
    y = val_labels.astype(np.float64)
    z = val_logits.astype(np.float64)

    def platt_nll(params: np.ndarray) -> float:
        a, b = params[0], params[1]
        p = np.clip(sigmoid_np(a * z + b), 1e-6, 1.0 - 1e-6)
        return -float(np.mean(y * np.log(p) + (1.0 - y) * np.log(1.0 - p)))

    res = minimize(
        platt_nll,
        x0=np.array([1.0, 0.0]),
        bounds=[(0.2, 5.0), (-4.0, 4.0)],
        method="L-BFGS-B",
    )
    a_opt = float(res.x[0])
    b_opt = float(res.x[1])
    temperature = 1.0 / max(1e-4, a_opt)
    logit_bias = b_opt / max(1e-4, a_opt)

    raw_probs = sigmoid_np(z)
    cal_probs = sigmoid_np((z + logit_bias) / temperature)
    ece_before = expected_calibration_error(raw_probs, y)
    ece_after = expected_calibration_error(cal_probs, y)

    child_mask = val_ages <= 14
    adult18_mask = val_ages >= 18
    teen_mask = (val_ages >= 15) & (val_ages <= 17)

    best_cfg = None
    best_score = -1e9
    for t_perm in np.arange(0.56, 0.81, 0.02):
        child_far = float((cal_probs[child_mask] >= t_perm).mean()) if child_mask.any() else 0.0
        adult18_recall = float((cal_probs[adult18_mask] >= t_perm).mean()) if adult18_mask.any() else 0.0
        teen_recall = float((cal_probs[teen_mask] >= t_perm).mean()) if teen_mask.any() else 0.0
        for t_child in np.arange(0.24, min(0.47, t_perm - 0.14), 0.02):
            child_recall = float((cal_probs[child_mask] <= t_child).mean()) if child_mask.any() else 0.0
            adult_false_child = float((cal_probs[adult18_mask] <= t_child).mean()) if adult18_mask.any() else 0.0
            score = (
                2.0 * child_recall
                + 2.6 * adult18_recall
                + 0.4 * teen_recall
                - 14.0 * max(0.0, child_far - 0.035)
                - 5.0 * child_far
                - 8.0 * adult_false_child
            )
            if score > best_score:
                best_score = score
                best_cfg = {
                    "temperature": temperature,
                    "logit_bias": logit_bias,
                    "t_child": float(round(t_child, 3)),
                    "t_permitted": float(round(t_perm, 3)),
                    "val_ece_before": float(ece_before),
                    "val_ece_after": float(ece_after),
                    "val_child_far": child_far,
                    "val_child_recall": child_recall,
                    "val_adult18_recall": adult18_recall,
                    "val_adult18_false_child": adult_false_child,
                }
    assert best_cfg is not None
    return best_cfg


def convert_to_tflite_and_verify(
    export_model: keras.Model, sample_inputs: np.ndarray, keras_logits: np.ndarray, tflite_out: str
) -> Tuple[float, list]:
    """Exports pure FP32 TFLite FlatBuffer via frozen concrete function and verifies parity & ops."""
    from tensorflow.python.framework.convert_to_constants import convert_variables_to_constants_v2

    @tf.function(
        input_signature=[
            tf.TensorSpec(shape=[1, sample_inputs.shape[1], sample_inputs.shape[2], 3], dtype=tf.float32, name="rgb_01")
        ]
    )
    def serve(images):
        return export_model(images, training=False)

    frozen_func = convert_variables_to_constants_v2(serve.get_concrete_function())
    converter = tf.lite.TFLiteConverter.from_concrete_functions([frozen_func], frozen_func)
    converter.optimizations = []
    tflite_bytes = converter.convert()

    os.makedirs(os.path.dirname(tflite_out), exist_ok=True)
    with open(tflite_out, "wb") as f:
        f.write(tflite_bytes)

    interp = tf.lite.Interpreter(model_content=tflite_bytes)
    interp.allocate_tensors()
    in_det = interp.get_input_details()[0]
    out_det = interp.get_output_details()[0]

    tflite_preds = []
    for i in range(len(sample_inputs)):
        interp.set_tensor(in_det["index"], sample_inputs[i : i + 1].astype(np.float32))
        interp.invoke()
        tflite_preds.append(float(interp.get_tensor(out_det["index"])[0][0]))
    tflite_preds_arr = np.asarray(tflite_preds, dtype=np.float32)
    max_diff = float(np.max(np.abs(keras_logits.flatten() - tflite_preds_arr)))

    try:
        ops_raw = interp._get_ops_details()
        ops = sorted({str(op.get("op_name", "")) for op in ops_raw})
    except Exception:
        ops = []
    return max_diff, ops


def train_architecture(
    arch: str,
    df: pd.DataFrame,
    out_dir: str,
    epochs_head: int = 7,
    epochs_finetune: int = 14,
    batch_size: int = 32,
) -> dict:
    print(f"\n================ TRAINING {arch} (Multi-Task + AdamW + Platt) ================")
    train_df = df[df["split"] == "train"].reset_index(drop=True)
    val_df = df[df["split"] == "val"].reset_index(drop=True)

    train_w = compute_binary_weights(train_df, child_fp_multiplier=1.6)
    train_ds = make_tf_dataset(train_df, is_train=True, batch_size=batch_size, weights=train_w)
    val_ds = make_tf_dataset(val_df, is_train=False, batch_size=batch_size)

    train_model, export_model = build_classifier(arch)
    losses = {
        "age_logit": focal_bce_from_logits(gamma=1.5),
        "aux_age": keras.losses.Huber(delta=0.10),
    }
    loss_weights = {"age_logit": 1.0, "aux_age": 0.35}
    metrics = {"age_logit": [keras.metrics.AUC(from_logits=True, name="auc")]}

    # Phase 1: Train dual head on frozen ImageNet backbone
    train_model.compile(
        optimizer=keras.optimizers.AdamW(learning_rate=1e-3, weight_decay=2e-4),
        loss=losses,
        loss_weights=loss_weights,
        metrics=metrics,
    )
    h1 = train_model.fit(train_ds, validation_data=val_ds, epochs=epochs_head, shuffle=False, verbose=2)

    # Phase 2: Unfreeze upper backbone layers cleanly with cosine decay
    backbone = train_model._backbone_ref  # type: ignore[attr-defined]
    ft_from = train_model._fine_tune_from  # type: ignore[attr-defined]
    backbone.trainable = True
    for idx, layer in enumerate(backbone.layers):
        if idx < ft_from or isinstance(layer, layers.BatchNormalization):
            layer.trainable = False
        else:
            layer.trainable = True

    steps = max(1, len(train_df) // batch_size) * epochs_finetune
    lr_schedule = keras.optimizers.schedules.CosineDecay(
        initial_learning_rate=9e-5, decay_steps=max(10, steps), alpha=0.05
    )
    train_model.compile(
        optimizer=keras.optimizers.AdamW(learning_rate=lr_schedule, weight_decay=2e-4),
        loss=losses,
        loss_weights=loss_weights,
        metrics=metrics,
    )
    ckpt_path = os.path.join(out_dir, f"{arch}_best.weights.h5")
    callbacks = [
        keras.callbacks.ModelCheckpoint(
            ckpt_path,
            monitor="val_age_logit_auc",
            mode="max",
            save_best_only=True,
            save_weights_only=True,
            verbose=1,
        ),
        keras.callbacks.EarlyStopping(
            monitor="val_age_logit_auc",
            mode="max",
            patience=5,
            restore_best_weights=True,
        ),
    ]
    h2 = train_model.fit(
        train_ds, validation_data=val_ds, epochs=epochs_finetune, callbacks=callbacks, shuffle=False, verbose=2
    )

    if os.path.exists(ckpt_path):
        train_model.load_weights(ckpt_path)

    # Evaluate ONLY export_model (drops aux_age cleanly) on Val set for Platt calibration
    val_imgs = [x_b.numpy() for x_b, _, _ in val_ds]
    val_x = np.concatenate(val_imgs, axis=0)
    val_logits = export_model.predict(val_x, batch_size=batch_size, verbose=0).flatten()
    cal_cfg = fit_platt_and_thresholds(
        val_logits=val_logits,
        val_labels=val_df["label"].to_numpy(dtype=np.int32),
        val_ages=val_df["age"].to_numpy(dtype=np.int32),
    )

    tflite_path = os.path.join(out_dir, f"{arch}_age_band.tflite")
    n_parity = min(24, len(val_x))
    max_diff, tflite_ops = convert_to_tflite_and_verify(
        export_model, val_x[:n_parity], val_logits[:n_parity], tflite_path
    )
    assert max_diff < 5e-4, f"Keras <-> TFLite parity check failed: max_diff={max_diff}"

    sha = hashlib.sha256(open(tflite_path, "rb").read()).hexdigest()
    meta = {
        "architecture": arch,
        "input_shape": [1, 224, 224, 3],
        "input_range": [0.0, 1.0],
        "color_order": "RGB",
        "output_shape": [1, 1],
        "output_type": "raw_permitted_logit",
        "tflite_file": os.path.basename(tflite_path),
        "model_size_bytes": os.path.getsize(tflite_path),
        "sha256": sha,
        "keras_tflite_max_abs_diff": max_diff,
        "tflite_ops": tflite_ops,
        "epochs_head": len(h1.history["loss"]),
        "epochs_finetune": len(h2.history["loss"]),
        **cal_cfg,
    }
    with open(os.path.join(out_dir, f"{arch}_config.json"), "w", encoding="utf-8") as f:
        json.dump(meta, f, indent=2)
    print(f"Saved {tflite_path} ({meta['model_size_bytes']/1e6:.2f} MB) | parity max_diff={max_diff:.2e}")
    print("Calibration summary:", json.dumps(cal_cfg, indent=2))
    return meta


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--splits-csv", required=True)
    parser.add_argument("--out-dir", required=True)
    parser.add_argument("--archs", nargs="+", default=["mobilenet_v3_small", "efficientnet_b0"])
    parser.add_argument("--epochs-head", type=int, default=7)
    parser.add_argument("--epochs-ft", type=int, default=14)
    parser.add_argument("--batch-size", type=int, default=32)
    args = parser.parse_args()

    tf.keras.utils.set_random_seed(42)
    df = pd.read_csv(args.splits_csv)
    os.makedirs(args.out_dir, exist_ok=True)

    summaries = [
        train_architecture(
            arch=arch,
            df=df,
            out_dir=args.out_dir,
            epochs_head=args.epochs_head,
            epochs_finetune=args.epochs_ft,
            batch_size=args.batch_size,
        )
        for arch in args.archs
    ]
    with open(os.path.join(args.out_dir, "training_comparison.json"), "w", encoding="utf-8") as f:
        json.dump(summaries, f, indent=2)


if __name__ == "__main__":
    main()
