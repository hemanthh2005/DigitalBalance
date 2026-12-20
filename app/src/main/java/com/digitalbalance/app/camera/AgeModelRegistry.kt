package com.digitalbalance.app.camera

import kotlin.math.exp

/**
 * Selectable on-device age-band model configurations supporting safe rollback.
 */
enum class AgeModelMode {
    CALIBRATED_MOBILENET_V3_SMALL_V1,
    LEGACY_UTKFACE_REGRESSION_BACKUP
}

enum class AgeModelOutputKind {
    /** Raw logit mapped through temperature-scaled sigmoid -> calibrated P(15+ permitted). */
    CALIBRATED_PERMITTED_LOGIT,
    /** Legacy normalized scalar multiplied by 116.0f -> continuous estimated years. */
    LEGACY_SCALED_YEARS
}

data class AgeModelSpec(
    val mode: AgeModelMode,
    val assetFileName: String,
    val sha256: String,
    val architecture: String,
    val trainingVersion: String,
    val inputSize: Int,
    val colorOrder: String,
    val inputNormalization: String,
    val outputShape: String,
    val preprocessingVersion: String,
    val outputKind: AgeModelOutputKind,
    val temperature: Float,
    val logitBias: Float,
    val tChild: Float,
    val tPermitted: Float,
    val tChildStrong: Float,
    val tPermittedFrameMin: Float,
    val maxProbStdDev: Float,
    val maxProbSpread: Float,
    val legacyOutputScaleYears: Float
)

/**
 * Central specification and rollback registry for on-device age-band TFLite models.
 *
 * Switching [activeMode] to [AgeModelMode.LEGACY_UTKFACE_REGRESSION_BACKUP] restores
 * `model_age_nonq.tflite` (`[1, 200, 200, 3]`) without touching UI, camera, PAD, or PIN code.
 */
object AgeModelRegistry {

    val MOBILENET_V3_SMALL_V1_SPEC = AgeModelSpec(
        mode = AgeModelMode.CALIBRATED_MOBILENET_V3_SMALL_V1,
        assetFileName = "mobilenet_v3_small_age_band_v1.tflite",
        sha256 = "530d30da5962039bd6ba1f2e933d7a3990407271d78cfacc21f5fd15fda08ccb",
        architecture = "MobileNetV3-Small (alpha=1.0, binary child-vs-15+ logit head)",
        trainingVersion = "lagenda_ccby2_pure_v1",
        inputSize = 224,
        colorOrder = "RGB",
        inputNormalization = "float32 [0.0f, 1.0f] (in-graph Rescaling(2.0, -1.0))",
        outputShape = "float32[1, 1] raw_permitted_logit",
        preprocessingVersion = "square_1.18x_forehead_-0.06_bilinear_v1",
        outputKind = AgeModelOutputKind.CALIBRATED_PERMITTED_LOGIT,
        temperature = 1.1903699f,
        logitBias = 0.0f,
        tChild = 0.28f,
        tPermitted = 0.64f,
        tChildStrong = 0.18f,
        tPermittedFrameMin = 0.49f,
        maxProbStdDev = 0.14f,
        maxProbSpread = 0.32f,
        legacyOutputScaleYears = 0f
    )

    val LEGACY_UTKFACE_BACKUP_SPEC = AgeModelSpec(
        mode = AgeModelMode.LEGACY_UTKFACE_REGRESSION_BACKUP,
        assetFileName = "model_age_nonq.tflite",
        sha256 = "870609353f25a3f6af4f1b815ac4c09a4a086e2a2f5c1109e28286bb6d410efe",
        architecture = "UTKFace custom 6-layer regression CNN (rollback backup)",
        trainingVersion = "utkface_nonq_legacy",
        inputSize = 200,
        colorOrder = "RGB",
        inputNormalization = "float32 [0.0f, 1.0f]",
        outputShape = "float32[1, 1] normalized_age_years_div_116",
        preprocessingVersion = "square_1.18x_forehead_-0.06_bilinear_v1",
        outputKind = AgeModelOutputKind.LEGACY_SCALED_YEARS,
        temperature = 1.0f,
        logitBias = 0.0f,
        tChild = 0.28f,
        tPermitted = 0.64f,
        tChildStrong = 0.18f,
        tPermittedFrameMin = 0.49f,
        maxProbStdDev = 0.14f,
        maxProbSpread = 0.32f,
        legacyOutputScaleYears = 116.0f
    )

    @Volatile
    var activeMode: AgeModelMode = AgeModelMode.CALIBRATED_MOBILENET_V3_SMALL_V1

    fun activeSpec(): AgeModelSpec = specFor(activeMode)

    fun specFor(mode: AgeModelMode): AgeModelSpec = when (mode) {
        AgeModelMode.CALIBRATED_MOBILENET_V3_SMALL_V1 -> MOBILENET_V3_SMALL_V1_SPEC
        AgeModelMode.LEGACY_UTKFACE_REGRESSION_BACKUP -> LEGACY_UTKFACE_BACKUP_SPEC
    }

    /**
     * Converts raw binary model logit to calibrated probability of belonging to the 15+
     * permitted age band (`1.0 / (1.0 + exp(-(logit + bias) / temperature))`).
     */
    fun logitToCalibratedPermittedProb(rawLogit: Float, spec: AgeModelSpec = MOBILENET_V3_SMALL_V1_SPEC): Float? {
        if (rawLogit.isNaN() || rawLogit.isInfinite()) return null
        val temp = spec.temperature.coerceAtLeast(1e-4f)
        val scaled = ((rawLogit + spec.logitBias) / temp).coerceIn(-40f, 40f)
        return 1f / (1f + exp(-scaled))
    }
}
