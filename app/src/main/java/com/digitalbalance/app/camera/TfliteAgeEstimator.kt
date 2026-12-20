package com.digitalbalance.app.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * Pure integer rectangle for unit-testing square face alignment without Android Rect dependency.
 */
data class CropBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

/**
 * Non-PII per-frame diagnostic metrics emitted by [TfliteAgeEstimator.estimateAgeWithDiagnostics].
 */
data class AgeFrameDiagnostic(
    val rawOutput: Float?,
    val calibratedPermittedProb: Float? = null,
    val predictedAgeYears: Float? = null,
    val modelAssetName: String = "",
    val inputSize: Int = 224,
    val cropWidth: Int,
    val cropHeight: Int,
    val cropAspectRatio: Float,
    val inputMin: Float,
    val inputMax: Float,
    val meanR: Float,
    val meanG: Float,
    val meanB: Float,
    val meanLuma: Float,
    val qualityRejectionReason: String?,
    val inferenceMs: Long
) {
    val isModelError: Boolean
        get() = qualityRejectionReason == "INTERPRETER_UNAVAILABLE" ||
            qualityRejectionReason == "INVALID_TFLITE_OUTPUT" ||
            qualityRejectionReason == "INFERENCE_EXCEPTION"
}

/**
 * On-device TensorFlow Lite age-band classifier wrapper supporting rollback via [AgeModelRegistry].
 *
 * Active calibrated model (`mobilenet_v3_small_age_band_v1.tflite`, LAGENDA CC BY 2.0):
 * - Input tensor: `float32[1, 224, 224, 3]` RGB normalized to `[0.0f, 1.0f]` (`pixel / 255.0f`)
 * - Crop alignment: Aspect-preserving 1:1 square aligned portrait (`1.18x`, `-6%` forehead shift)
 * - Output tensor: `float32[1, 1]` raw binary logit calibrated via `sigmoid((logit + bias) / T)`
 *
 * Privacy guarantee:
 * - All cropped bitmaps live strictly in volatile RAM during single-frame inference and are
 *   immediately recycled. No face images or embeddings are ever saved or transmitted.
 */
class TfliteAgeEstimator(
    context: Context,
    private val modelSpecProvider: () -> AgeModelSpec = { AgeModelRegistry.activeSpec() }
) {

    companion object {
        private const val TAG = "VERIFICATION_PERF"
        const val INPUT_SIZE = 224
        const val OUTPUT_SCALE_YEARS = 116f

        private const val SQUARE_EXPANSION = 1.18f
        private const val FOREHEAD_SHIFT_RATIO = 0.06f
        const val MIN_MEAN_LUMA = 0.14f
        const val MAX_MEAN_LUMA = 0.90f
        const val MIN_DYNAMIC_RANGE = 0.15f

        private val interpreterLock = Any()

        @Volatile
        private var sharedInterpreter: Interpreter? = null

        @Volatile
        private var loadedAssetName: String? = null

        @Volatile
        var lastModelInitMs: Long = 0L
            private set

        fun warmUp(context: Context) {
            val appCtx = context.applicationContext
            getOrCreateInterpreter(appCtx, AgeModelRegistry.activeSpec())
        }

        /**
         * Computes a 1:1 aspect-preserving square crop centered around the face and slightly
         * shifted upward toward the forehead/hairline to match the aligned portrait framing
         * used during model training and evaluation.
         */
        fun computeUtkFaceAlignedSquareCrop(
            boxLeft: Int,
            boxTop: Int,
            boxRight: Int,
            boxBottom: Int,
            imageWidth: Int,
            imageHeight: Int
        ): CropBox? {
            if (imageWidth < 24 || imageHeight < 24) return null
            val boxW = (boxRight - boxLeft).coerceAtLeast(1)
            val boxH = (boxBottom - boxTop).coerceAtLeast(1)
            if (boxW < 16 || boxH < 16) return null

            val maxSquareSide = min(imageWidth, imageHeight)
            val side = (max(boxW, boxH) * SQUARE_EXPANSION)
                .toInt()
                .coerceIn(24, maxSquareSide)

            val centerX = boxLeft + boxW * 0.5f
            val centerY = boxTop + boxH * 0.5f - (boxH * FOREHEAD_SHIFT_RATIO)

            var left = (centerX - side * 0.5f).toInt()
            var top = (centerY - side * 0.5f).toInt()

            if (left < 0) left = 0
            if (top < 0) top = 0
            if (left + side > imageWidth) left = (imageWidth - side).coerceAtLeast(0)
            if (top + side > imageHeight) top = (imageHeight - side).coerceAtLeast(0)

            val right = (left + side).coerceAtMost(imageWidth)
            val bottom = (top + side).coerceAtMost(imageHeight)
            if ((right - left) < 24 || (bottom - top) < 24) return null
            return CropBox(left = left, top = top, right = right, bottom = bottom)
        }

        private fun getOrCreateInterpreter(appContext: Context, spec: AgeModelSpec): Interpreter? {
            sharedInterpreter?.let { existing ->
                if (loadedAssetName == spec.assetFileName) return existing
            }
            synchronized(interpreterLock) {
                sharedInterpreter?.let { existing ->
                    if (loadedAssetName == spec.assetFileName) return existing
                    try {
                        existing.close()
                    } catch (_: Exception) {
                    }
                    sharedInterpreter = null
                    loadedAssetName = null
                }

                val startMs = SystemClock.elapsedRealtime()
                val loaded = try {
                    val assetFd = appContext.assets.openFd(spec.assetFileName)
                    FileInputStream(assetFd.fileDescriptor).use { fis ->
                        val mappedByteBuffer = fis.channel.map(
                            FileChannel.MapMode.READ_ONLY,
                            assetFd.startOffset,
                            assetFd.declaredLength
                        )
                        val options = Interpreter.Options().apply {
                            setNumThreads(4)
                        }
                        val interpreter = Interpreter(mappedByteBuffer, options)
                        val inShape = interpreter.getInputTensor(0).shape()
                        val outShape = interpreter.getOutputTensor(0).shape()
                        val expectedIn = intArrayOf(1, spec.inputSize, spec.inputSize, 3)
                        val expectedOut = intArrayOf(1, 1)
                        if (!inShape.contentEquals(expectedIn) || !outShape.contentEquals(expectedOut)) {
                            interpreter.close()
                            null
                        } else {
                            interpreter
                        }
                    }
                } catch (_: Exception) {
                    null
                }
                lastModelInitMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                Log.d(
                    TAG,
                    "TFLite age model asset=${spec.assetFileName} init=${lastModelInitMs}ms ready=${loaded != null}"
                )
                if (loaded != null) {
                    sharedInterpreter = loaded
                    loadedAssetName = spec.assetFileName
                }
                return loaded
            }
        }
    }

    private val appContext = context.applicationContext

    @Volatile
    private var bufferSizeDim: Int = 0
    private var inputBuffer: ByteBuffer? = null
    private var pixels: IntArray = IntArray(0)

    @Volatile
    var lastInferenceMs: Long = 0L
        private set

    val isReady: Boolean
        get() = getOrCreateInterpreter(appContext, modelSpecProvider()) != null

    init {
        getOrCreateInterpreter(appContext, modelSpecProvider())
    }

    private fun ensureScratchBuffers(inputSize: Int): ByteBuffer {
        if (inputSize != bufferSizeDim || inputBuffer == null) {
            inputBuffer = ByteBuffer.allocateDirect(4 * inputSize * inputSize * 3).order(ByteOrder.nativeOrder())
            pixels = IntArray(inputSize * inputSize)
            bufferSizeDim = inputSize
        }
        return inputBuffer!!
    }

    fun estimateAge(uprightBitmap: Bitmap, faceBoundingBox: Rect): Float? {
        return estimateAgeWithDiagnostics(uprightBitmap, faceBoundingBox).predictedAgeYears
    }

    /**
     * Performs 1:1 aligned square face crop + lighting/contrast gate + TFLite FP32 inference,
     * returning scalar non-PII diagnostics (including calibrated P(15+) for the active model
     * or estimated years when rolled back to the legacy model).
     */
    fun estimateAgeWithDiagnostics(
        uprightBitmap: Bitmap,
        faceBoundingBox: Rect
    ): AgeFrameDiagnostic {
        val spec = modelSpecProvider()
        val inputSize = spec.inputSize

        val crop = computeUtkFaceAlignedSquareCrop(
            boxLeft = faceBoundingBox.left,
            boxTop = faceBoundingBox.top,
            boxRight = faceBoundingBox.right,
            boxBottom = faceBoundingBox.bottom,
            imageWidth = uprightBitmap.width,
            imageHeight = uprightBitmap.height
        ) ?: return AgeFrameDiagnostic(
            rawOutput = null,
            modelAssetName = spec.assetFileName,
            inputSize = inputSize,
            cropWidth = 0,
            cropHeight = 0,
            cropAspectRatio = 0f,
            inputMin = 0f,
            inputMax = 0f,
            meanR = 0f,
            meanG = 0f,
            meanB = 0f,
            meanLuma = 0f,
            qualityRejectionReason = "CROP_TOO_SMALL",
            inferenceMs = 0L
        )

        val cropW = crop.width
        val cropH = crop.height
        val aspect = cropW.toFloat() / cropH.coerceAtLeast(1).toFloat()

        val activeInterpreter = getOrCreateInterpreter(appContext, spec) ?: return AgeFrameDiagnostic(
            rawOutput = null,
            modelAssetName = spec.assetFileName,
            inputSize = inputSize,
            cropWidth = cropW,
            cropHeight = cropH,
            cropAspectRatio = aspect,
            inputMin = 0f,
            inputMax = 0f,
            meanR = 0f,
            meanG = 0f,
            meanB = 0f,
            meanLuma = 0f,
            qualityRejectionReason = "INTERPRETER_UNAVAILABLE",
            inferenceMs = 0L
        )

        val inferStartMs = SystemClock.elapsedRealtime()
        var cropped: Bitmap? = null
        var resized: Bitmap? = null
        return try {
            cropped = Bitmap.createBitmap(uprightBitmap, crop.left, crop.top, cropW, cropH)
            resized = Bitmap.createScaledBitmap(cropped, inputSize, inputSize, true)

            val buffer = ensureScratchBuffers(inputSize)
            resized.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
            buffer.rewind()

            var minVal = Float.POSITIVE_INFINITY
            var maxVal = Float.NEGATIVE_INFINITY
            var sumR = 0.0
            var sumG = 0.0
            var sumB = 0.0

            for (pixel in pixels) {
                val r = ((pixel shr 16) and 0xFF) / 255.0f
                val g = ((pixel shr 8) and 0xFF) / 255.0f
                val b = (pixel and 0xFF) / 255.0f

                if (r < minVal) minVal = r
                if (g < minVal) minVal = g
                if (b < minVal) minVal = b
                if (r > maxVal) maxVal = r
                if (g > maxVal) maxVal = g
                if (b > maxVal) maxVal = b

                sumR += r
                sumG += g
                sumB += b

                buffer.putFloat(r)
                buffer.putFloat(g)
                buffer.putFloat(b)
            }
            buffer.rewind()

            val n = pixels.size.toDouble()
            val meanR = (sumR / n).toFloat()
            val meanG = (sumG / n).toFloat()
            val meanB = (sumB / n).toFloat()
            val meanLuma = 0.299f * meanR + 0.587f * meanG + 0.114f * meanB
            val dynamicRange = (maxVal - minVal).coerceAtLeast(0f)

            val qualityIssue = when {
                meanLuma < MIN_MEAN_LUMA -> "LOW_LIGHT_TOO_DARK"
                meanLuma > MAX_MEAN_LUMA -> "OVEREXPOSED_WASHED_OUT"
                dynamicRange < MIN_DYNAMIC_RANGE -> "LOW_CONTRAST_FLAT"
                else -> null
            }
            if (qualityIssue != null) {
                return AgeFrameDiagnostic(
                    rawOutput = null,
                    modelAssetName = spec.assetFileName,
                    inputSize = inputSize,
                    cropWidth = cropW,
                    cropHeight = cropH,
                    cropAspectRatio = aspect,
                    inputMin = minVal,
                    inputMax = maxVal,
                    meanR = meanR,
                    meanG = meanG,
                    meanB = meanB,
                    meanLuma = meanLuma,
                    qualityRejectionReason = qualityIssue,
                    inferenceMs = 0L
                )
            }

            val output = Array(1) { FloatArray(1) }
            synchronized(interpreterLock) {
                activeInterpreter.run(buffer, output)
            }
            val durationMs = (SystemClock.elapsedRealtime() - inferStartMs).coerceAtLeast(0L)
            lastInferenceMs = durationMs

            val rawScalar = output[0][0]
            if (rawScalar.isNaN() || rawScalar.isInfinite()) {
                return AgeFrameDiagnostic(
                    rawOutput = null,
                    modelAssetName = spec.assetFileName,
                    inputSize = inputSize,
                    cropWidth = cropW,
                    cropHeight = cropH,
                    cropAspectRatio = aspect,
                    inputMin = minVal,
                    inputMax = maxVal,
                    meanR = meanR,
                    meanG = meanG,
                    meanB = meanB,
                    meanLuma = meanLuma,
                    qualityRejectionReason = "INVALID_TFLITE_OUTPUT",
                    inferenceMs = durationMs
                )
            }

            val calibratedProb = if (spec.outputKind == AgeModelOutputKind.CALIBRATED_PERMITTED_LOGIT) {
                AgeModelRegistry.logitToCalibratedPermittedProb(rawScalar, spec)
            } else {
                null
            }
            val legacyYears = if (spec.outputKind == AgeModelOutputKind.LEGACY_SCALED_YEARS) {
                rawScalar * spec.legacyOutputScaleYears
            } else {
                null
            }

            AgeFrameDiagnostic(
                rawOutput = rawScalar,
                calibratedPermittedProb = calibratedProb,
                predictedAgeYears = legacyYears,
                modelAssetName = spec.assetFileName,
                inputSize = inputSize,
                cropWidth = cropW,
                cropHeight = cropH,
                cropAspectRatio = aspect,
                inputMin = minVal,
                inputMax = maxVal,
                meanR = meanR,
                meanG = meanG,
                meanB = meanB,
                meanLuma = meanLuma,
                qualityRejectionReason = null,
                inferenceMs = durationMs
            )
        } catch (_: Exception) {
            AgeFrameDiagnostic(
                rawOutput = null,
                modelAssetName = spec.assetFileName,
                inputSize = inputSize,
                cropWidth = cropW,
                cropHeight = cropH,
                cropAspectRatio = aspect,
                inputMin = 0f,
                inputMax = 0f,
                meanR = 0f,
                meanG = 0f,
                meanB = 0f,
                meanLuma = 0f,
                qualityRejectionReason = "INFERENCE_EXCEPTION",
                inferenceMs = 0L
            )
        } finally {
            if (resized != null && resized !== cropped) resized.recycle()
            cropped?.recycle()
        }
    }

    fun rotateBitmapIfNeeded(source: Bitmap, rotationDegrees: Int): Bitmap {
        if (rotationDegrees == 0) return source
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    fun close() {
        // Shared process-wide interpreter stays warm across overlay launches; no-op here.
    }
}
