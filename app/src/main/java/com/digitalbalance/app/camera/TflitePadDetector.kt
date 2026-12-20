package com.digitalbalance.app.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sqrt

data class PadFrameInference(
    val liveScore: Float,
    val spoofScore: Float,
    val inferenceMs: Long
)

data class PadEvaluation(
    val isTerminal: Boolean,
    val status: PadLivenessResult,
    val confidence: Float,
    val sampleCount: Int,
    val progressFraction: Float,
    val reason: String
)

/**
 * Pure Kotlin multi-frame PAD aggregator separating neural anti-spoofing aggregation
 * from Android camera/bitmap plumbing for deterministic unit testing.
 *
 * Fail-closed rules:
 * - Never emits LIVE on a single frame (requires >= [requiredSamples] consistent frames)
 * - Immediately emits [PadLivenessResult.SPOOF_PRINT_OR_REPLAY] if any frame has clear spoof probability
 *   ([liveScore] < [SINGLE_FRAME_SPOOF_LIVE_FLOOR]) or multi-frame average stays below [SPOOF_AVG_LIVE_THRESHOLD]
 * - Emits [PadLivenessResult.UNCERTAIN] on timeout so uncertain inputs never auto-grant access
 */
class PadAggregator(
    private val requiredSamples: Int = DEFAULT_REQUIRED_SAMPLES,
    private val maxSamples: Int = DEFAULT_MAX_SAMPLES,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) {
    companion object {
        const val DEFAULT_REQUIRED_SAMPLES = 3
        const val DEFAULT_MAX_SAMPLES = 6
        const val DEFAULT_TIMEOUT_MS = 4_200L

        const val LIVE_MEDIAN_THRESHOLD = 0.72f
        const val LIVE_MIN_FRAME_THRESHOLD = 0.58f
        const val MAX_LIVE_STD_DEV = 0.18f

        const val SINGLE_FRAME_SPOOF_LIVE_FLOOR = 0.35f
        const val SPOOF_AVG_LIVE_THRESHOLD = 0.50f
    }

    private val liveScores = mutableListOf<Float>()
    private var startTimestampMs: Long = 0L

    fun reset() {
        liveScores.clear()
        startTimestampMs = 0L
    }

    fun addSampleAndEvaluate(liveScore: Float?, timestampMs: Long): PadEvaluation {
        if (startTimestampMs == 0L) {
            startTimestampMs = timestampMs
        }
        val elapsedMs = (timestampMs - startTimestampMs).coerceAtLeast(0L)

        if (liveScore == null || liveScore.isNaN() || liveScore.isInfinite()) {
            return if (elapsedMs >= timeoutMs) {
                PadEvaluation(
                    isTerminal = true,
                    status = PadLivenessResult.UNCERTAIN,
                    confidence = 0f,
                    sampleCount = liveScores.size,
                    progressFraction = 0f,
                    reason = "PAD frame inference unavailable within timeout."
                )
            } else {
                PadEvaluation(
                    isTerminal = false,
                    status = PadLivenessResult.UNCERTAIN,
                    confidence = 0f,
                    sampleCount = liveScores.size,
                    progressFraction = (liveScores.size / requiredSamples.toFloat()).coerceIn(0.05f, 0.9f),
                    reason = "Analyzing live presence..."
                )
            }
        }

        val clamped = liveScore.coerceIn(0f, 1f)
        liveScores.add(clamped)

        // Fail fast on high-confidence single-frame presentation attack
        if (clamped < SINGLE_FRAME_SPOOF_LIVE_FLOOR) {
            return PadEvaluation(
                isTerminal = true,
                status = PadLivenessResult.SPOOF_PRINT_OR_REPLAY,
                confidence = (1f - clamped).coerceIn(0f, 1f),
                sampleCount = liveScores.size,
                progressFraction = 0f,
                reason = "Presentation attack suspected (spoof cue detected)."
            )
        }

        val mean = liveScores.average().toFloat()
        if (liveScores.size >= 2 && mean < SPOOF_AVG_LIVE_THRESHOLD) {
            return PadEvaluation(
                isTerminal = true,
                status = PadLivenessResult.SPOOF_PRINT_OR_REPLAY,
                confidence = (1f - mean).coerceIn(0f, 1f),
                sampleCount = liveScores.size,
                progressFraction = 0f,
                reason = "Multi-frame PAD failed: photograph or screen replay suspected."
            )
        }

        if (liveScores.size >= requiredSamples) {
            val sorted = liveScores.sorted()
            val mid = sorted.size / 2
            val median = if (sorted.size % 2 == 0) {
                (sorted[mid - 1] + sorted[mid]) / 2f
            } else {
                sorted[mid]
            }
            val variance = liveScores.map { (it - mean) * (it - mean) }.average().toFloat()
            val stdDev = sqrt(variance)

            if (median >= LIVE_MEDIAN_THRESHOLD &&
                sorted.first() >= LIVE_MIN_FRAME_THRESHOLD &&
                stdDev <= MAX_LIVE_STD_DEV
            ) {
                return PadEvaluation(
                    isTerminal = true,
                    status = PadLivenessResult.LIVE,
                    confidence = median,
                    sampleCount = liveScores.size,
                    progressFraction = 1f,
                    reason = "Passive multi-scale PAD verified live person."
                )
            }

            if (liveScores.size >= maxSamples || elapsedMs >= timeoutMs) {
                val finalStatus = if (median < SPOOF_AVG_LIVE_THRESHOLD) {
                    PadLivenessResult.SPOOF_PRINT_OR_REPLAY
                } else {
                    PadLivenessResult.UNCERTAIN
                }
                val conf = if (finalStatus == PadLivenessResult.SPOOF_PRINT_OR_REPLAY) {
                    (1f - median).coerceIn(0f, 1f)
                } else {
                    median
                }
                return PadEvaluation(
                    isTerminal = true,
                    status = finalStatus,
                    confidence = conf,
                    sampleCount = liveScores.size,
                    progressFraction = 0f,
                    reason = if (finalStatus == PadLivenessResult.SPOOF_PRINT_OR_REPLAY) {
                        "Presentation attack detected across validation window."
                    } else {
                        "Unable to confirm live presence with sufficient confidence."
                    }
                )
            }
        }

        if (elapsedMs >= timeoutMs) {
            return PadEvaluation(
                isTerminal = true,
                status = PadLivenessResult.UNCERTAIN,
                confidence = mean,
                sampleCount = liveScores.size,
                progressFraction = 0f,
                reason = "Live verification timed out without confident PAD consensus."
            )
        }

        return PadEvaluation(
            isTerminal = false,
            status = PadLivenessResult.UNCERTAIN,
            confidence = mean,
            sampleCount = liveScores.size,
            progressFraction = (liveScores.size / requiredSamples.toFloat()).coerceIn(0.1f, 0.92f),
            reason = "Analyzing live presence (${liveScores.size}/$requiredSamples)..."
        )
    }
}

/**
 * Dual-scale on-device Presentation Attack Detection (PAD) wrapper using MiniVision
 * Silent-Face-Anti-Spoofing TFLite models (`spoof_model_scale_2_7.tflite` & `spoof_model_scale_4_0.tflite`,
 * Apache License 2.0).
 *
 * Exact preprocessing contract:
 * - Input shape: [1, 80, 80, 3] Float32
 * - Color order: BGR (B, G, R) with pixel values in [0.0f, 255.0f] (NO / 255f division)
 * - Outputs: [1, 3] logits -> softmax([spoof_0, live_1, spoof_2]) averaged across scales 2.7 and 4.0
 *
 * Privacy guarantee:
 * - All cropped bitmaps stay strictly in volatile RAM and are immediately recycled.
 */
class TflitePadDetector(context: Context) {

    companion object {
        private const val TAG = "VERIFICATION_PERF"
        private const val SCALE_1_ASSET = "spoof_model_scale_2_7.tflite"
        private const val SCALE_2_ASSET = "spoof_model_scale_4_0.tflite"
        private const val SCALE_1 = 2.7f
        private const val SCALE_2 = 4.0f
        private const val INPUT_DIM = 80
        private const val NUM_CLASSES = 3

        private val interpreterLock = Any()

        @Volatile
        private var sharedInterpreter1: Interpreter? = null

        @Volatile
        private var sharedInterpreter2: Interpreter? = null

        @Volatile
        var lastPadInitMs: Long = 0L
            private set

        fun warmUp(context: Context) {
            getOrCreateInterpreters(context.applicationContext)
        }

        private fun getOrCreateInterpreters(appContext: Context): Pair<Interpreter, Interpreter>? {
            val existing1 = sharedInterpreter1
            val existing2 = sharedInterpreter2
            if (existing1 != null && existing2 != null) {
                return existing1 to existing2
            }

            synchronized(interpreterLock) {
                val synced1 = sharedInterpreter1
                val synced2 = sharedInterpreter2
                if (synced1 != null && synced2 != null) {
                    return synced1 to synced2
                }

                val startMs = SystemClock.elapsedRealtime()
                val interp1 = loadAssetInterpreter(appContext, SCALE_1_ASSET)
                val interp2 = loadAssetInterpreter(appContext, SCALE_2_ASSET)
                lastPadInitMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                Log.d(
                    TAG,
                    "TFLite PAD init=${lastPadInitMs}ms ready=${interp1 != null && interp2 != null}"
                )
                if (interp1 != null && interp2 != null) {
                    sharedInterpreter1 = interp1
                    sharedInterpreter2 = interp2
                    return interp1 to interp2
                } else {
                    interp1?.close()
                    interp2?.close()
                    return null
                }
            }
        }

        private fun loadAssetInterpreter(appContext: Context, assetName: String): Interpreter? {
            return try {
                val assetFd = appContext.assets.openFd(assetName)
                FileInputStream(assetFd.fileDescriptor).use { fis ->
                    val mapped = fis.channel.map(
                        FileChannel.MapMode.READ_ONLY,
                        assetFd.startOffset,
                        assetFd.declaredLength
                    )
                    val options = Interpreter.Options().apply {
                        setNumThreads(4)
                    }
                    Interpreter(mapped, options)
                }
            } catch (_: Exception) {
                null
            }
        }

        internal fun softmax(logits: FloatArray): FloatArray {
            if (logits.isEmpty()) return FloatArray(0)
            var maxLogit = Float.NEGATIVE_INFINITY
            for (v in logits) {
                if (v > maxLogit) maxLogit = v
            }
            val exps = FloatArray(logits.size)
            var sum = 0f
            for (i in logits.indices) {
                val e = exp((logits[i] - maxLogit).toDouble()).toFloat()
                exps[i] = e
                sum += e
            }
            if (sum <= 0f || sum.isNaN() || sum.isInfinite()) {
                return FloatArray(logits.size) { 0f }
            }
            for (i in exps.indices) {
                exps[i] = exps[i] / sum
            }
            return exps
        }
    }

    private val appContext = context.applicationContext
    private val inputBuffer1: ByteBuffer =
        ByteBuffer.allocateDirect(4 * INPUT_DIM * INPUT_DIM * 3).order(ByteOrder.nativeOrder())
    private val inputBuffer2: ByteBuffer =
        ByteBuffer.allocateDirect(4 * INPUT_DIM * INPUT_DIM * 3).order(ByteOrder.nativeOrder())
    private val pixels = IntArray(INPUT_DIM * INPUT_DIM)

    val isReady: Boolean
        get() = getOrCreateInterpreters(appContext) != null

    init {
        getOrCreateInterpreters(appContext)
    }

    fun detectSpoof(uprightBitmap: Bitmap, faceBoundingBox: Rect): PadFrameInference? {
        val (interp1, interp2) = getOrCreateInterpreters(appContext) ?: return null
        val startMs = SystemClock.elapsedRealtime()

        val crop1 = cropScaledBox(uprightBitmap, faceBoundingBox, SCALE_1) ?: return null
        val crop2 = cropScaledBox(uprightBitmap, faceBoundingBox, SCALE_2)
        if (crop2 == null) {
            crop1.recycle()
            return null
        }

        var resized1: Bitmap? = null
        var resized2: Bitmap? = null
        return try {
            resized1 = Bitmap.createScaledBitmap(crop1, INPUT_DIM, INPUT_DIM, true)
            resized2 = Bitmap.createScaledBitmap(crop2, INPUT_DIM, INPUT_DIM, true)

            packBgrFloat255(resized1, inputBuffer1)
            packBgrFloat255(resized2, inputBuffer2)

            val out1 = Array(1) { FloatArray(NUM_CLASSES) }
            val out2 = Array(1) { FloatArray(NUM_CLASSES) }
            synchronized(interpreterLock) {
                interp1.run(inputBuffer1, out1)
                interp2.run(inputBuffer2, out2)
            }

            val soft1 = softmax(out1[0])
            val soft2 = softmax(out2[0])
            val liveProb = ((soft1.getOrElse(1) { 0f } + soft2.getOrElse(1) { 0f }) * 0.5f)
                .coerceIn(0f, 1f)
            val spoofProb = (1f - liveProb).coerceIn(0f, 1f)
            val durationMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)

            PadFrameInference(
                liveScore = liveProb,
                spoofScore = spoofProb,
                inferenceMs = durationMs
            )
        } catch (_: Exception) {
            null
        } finally {
            if (resized1 != null && resized1 !== crop1) resized1.recycle()
            if (resized2 != null && resized2 !== crop2) resized2.recycle()
            crop1.recycle()
            crop2.recycle()
        }
    }

    private fun packBgrFloat255(bitmap80: Bitmap, buffer: ByteBuffer) {
        bitmap80.getPixels(pixels, 0, INPUT_DIM, 0, 0, INPUT_DIM, INPUT_DIM)
        buffer.rewind()
        for (pixel in pixels) {
            val r = ((pixel shr 16) and 0xFF).toFloat()
            val g = ((pixel shr 8) and 0xFF).toFloat()
            val b = (pixel and 0xFF).toFloat()
            // MiniFASNet TFLite requires exact BGR channel ordering scaled [0..255]
            buffer.putFloat(b)
            buffer.putFloat(g)
            buffer.putFloat(r)
        }
        buffer.rewind()
    }

    private fun cropScaledBox(source: Bitmap, bbox: Rect, scale: Float): Bitmap? {
        val srcW = source.width
        val srcH = source.height
        val boxW = bbox.width().coerceAtLeast(1)
        val boxH = bbox.height().coerceAtLeast(1)
        if (boxW < 16 || boxH < 16 || srcW < 16 || srcH < 16) return null

        val effectiveScale = min(
            min((srcH - 1f) / boxH.toFloat(), (srcW - 1f) / boxW.toFloat()),
            scale
        )
        val centerX = bbox.left + boxW * 0.5f
        val centerY = bbox.top + boxH * 0.5f
        val newWidth = boxW * effectiveScale
        val newHeight = boxH * effectiveScale

        val left = (centerX - newWidth * 0.5f).toInt().coerceIn(0, srcW - 1)
        val top = (centerY - newHeight * 0.5f).toInt().coerceIn(0, srcH - 1)
        val right = (centerX + newWidth * 0.5f).toInt().coerceIn(left + 1, srcW)
        val bottom = (centerY + newHeight * 0.5f).toInt().coerceIn(top + 1, srcH)

        val w = right - left
        val h = bottom - top
        if (w < 8 || h < 8) return null
        return try {
            Bitmap.createBitmap(source, left, top, w, h)
        } catch (_: Exception) {
            null
        }
    }
}
