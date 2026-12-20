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

/**
 * On-device TensorFlow Lite age estimation wrapper for `model_age_nonq.tflite` (MIT License).
 *
 * Input: [1, 200, 200, 3] RGB floats normalized to [0f, 1f].
 * Output: [1, 1] scalar normalized to (0, 1], scaled by 116f -> estimated age in years.
 *
 * Crop contract:
 * - Tight UTKFace-aligned crop matching upstream `Age-Gender_Estimation_TF-Android`
 *   (no +20% margin expansion that previously shrunk pediatric faces out of distribution).
 *
 * Privacy guarantee:
 * - All cropped bitmaps live strictly in volatile RAM during single-frame inference and are
 *   immediately recycled. No face images or embeddings are ever saved or transmitted.
 */
class TfliteAgeEstimator(context: Context) {

    companion object {
        private const val TAG = "VERIFICATION_PERF"
        private const val MODEL_ASSET_NAME = "model_age_nonq.tflite"
        private const val INPUT_SIZE = 200
        private const val OUTPUT_SCALE_YEARS = 116f

        private val interpreterLock = Any()

        @Volatile
        private var sharedInterpreter: Interpreter? = null

        @Volatile
        var lastModelInitMs: Long = 0L
            private set

        /**
         * Pre-loads the TFLite age model interpreter once per process so protected-app launch
         * verification does not incur cold model-loading latency.
         */
        fun warmUp(context: Context) {
            getOrCreateInterpreter(context.applicationContext)
        }

        private fun getOrCreateInterpreter(appContext: Context): Interpreter? {
            sharedInterpreter?.let { return it }
            synchronized(interpreterLock) {
                sharedInterpreter?.let { return it }
                val startMs = SystemClock.elapsedRealtime()
                val loaded = try {
                    val assetFd = appContext.assets.openFd(MODEL_ASSET_NAME)
                    FileInputStream(assetFd.fileDescriptor).use { fis ->
                        val mappedByteBuffer = fis.channel.map(
                            FileChannel.MapMode.READ_ONLY,
                            assetFd.startOffset,
                            assetFd.declaredLength
                        )
                        val options = Interpreter.Options().apply {
                            setNumThreads(4)
                        }
                        Interpreter(mappedByteBuffer, options)
                    }
                } catch (_: Exception) {
                    null
                }
                lastModelInitMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                Log.d(TAG, "TFLite age model init=${lastModelInitMs}ms ready=${loaded != null}")
                sharedInterpreter = loaded
                return loaded
            }
        }
    }

    private val appContext = context.applicationContext
    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(4 * INPUT_SIZE * INPUT_SIZE * 3).order(ByteOrder.nativeOrder())
    private val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)

    @Volatile
    var lastInferenceMs: Long = 0L
        private set

    val isReady: Boolean
        get() = getOrCreateInterpreter(appContext) != null

    init {
        getOrCreateInterpreter(appContext)
    }

    /**
     * Estimates apparent age from a tightly cropped face region within [uprightBitmap].
     * Does NOT retain references to [uprightBitmap].
     */
    fun estimateAge(uprightBitmap: Bitmap, faceBoundingBox: Rect): Float? {
        val activeInterpreter = getOrCreateInterpreter(appContext) ?: return null

        // Tight UTKFace-aligned bounding box (matching upstream reference preprocessing)
        val left = faceBoundingBox.left.coerceIn(0, uprightBitmap.width - 1)
        val top = faceBoundingBox.top.coerceIn(0, uprightBitmap.height - 1)
        val right = faceBoundingBox.right.coerceIn(left + 1, uprightBitmap.width)
        val bottom = faceBoundingBox.bottom.coerceIn(top + 1, uprightBitmap.height)

        val cropWidth = right - left
        val cropHeight = bottom - top
        if (cropWidth < 24 || cropHeight < 24) return null

        val inferStartMs = SystemClock.elapsedRealtime()
        var cropped: Bitmap? = null
        var resized: Bitmap? = null
        return try {
            cropped = Bitmap.createBitmap(uprightBitmap, left, top, cropWidth, cropHeight)
            resized = Bitmap.createScaledBitmap(cropped, INPUT_SIZE, INPUT_SIZE, true)

            resized.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
            inputBuffer.rewind()
            for (pixel in pixels) {
                val r = ((pixel shr 16) and 0xFF) / 255.0f
                val g = ((pixel shr 8) and 0xFF) / 255.0f
                val b = (pixel and 0xFF) / 255.0f
                inputBuffer.putFloat(r)
                inputBuffer.putFloat(g)
                inputBuffer.putFloat(b)
            }
            inputBuffer.rewind()

            val output = Array(1) { FloatArray(1) }
            synchronized(interpreterLock) {
                activeInterpreter.run(inputBuffer, output)
            }
            lastInferenceMs = (SystemClock.elapsedRealtime() - inferStartMs).coerceAtLeast(0L)
            val estimatedAge = output[0][0] * OUTPUT_SCALE_YEARS
            if (estimatedAge.isNaN() || estimatedAge.isInfinite()) null else estimatedAge
        } catch (_: Exception) {
            null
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
