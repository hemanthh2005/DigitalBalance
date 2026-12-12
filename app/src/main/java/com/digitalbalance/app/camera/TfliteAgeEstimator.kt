package com.digitalbalance.app.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * On-device TensorFlow Lite age estimation wrapper for `model_age_q.tflite` (MIT License).
 *
 * Input: [1, 200, 200, 3] RGB floats normalized to [0f, 1f].
 * Output: [1, 1] scalar normalized to (0, 1], scaled by 116f -> estimated age in years.
 *
 * Privacy guarantee:
 * - All cropped bitmaps live strictly in volatile RAM during single-frame inference and are
 *   immediately recycled. No face images or embeddings are ever saved or transmitted.
 */
class TfliteAgeEstimator(context: Context) {

    companion object {
        private const val MODEL_ASSET_NAME = "model_age_q.tflite"
        private const val INPUT_SIZE = 200
        private const val OUTPUT_SCALE_YEARS = 116f
    }

    private var interpreter: Interpreter? = null
    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(4 * INPUT_SIZE * INPUT_SIZE * 3).order(ByteOrder.nativeOrder())
    private val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)

    val isReady: Boolean
        get() = interpreter != null

    init {
        interpreter = loadModelInterpreter(context)
    }

    private fun loadModelInterpreter(context: Context): Interpreter? {
        return try {
            val assetFd = context.assets.openFd(MODEL_ASSET_NAME)
            FileInputStream(assetFd.fileDescriptor).use { fis ->
                val mappedByteBuffer = fis.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    assetFd.startOffset,
                    assetFd.declaredLength
                )
                val options = Interpreter.Options().apply {
                    setNumThreads(2)
                }
                Interpreter(mappedByteBuffer, options)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Estimates apparent age from a cropped face region within [uprightBitmap].
     * Does NOT retain references to [uprightBitmap].
     */
    fun estimateAge(uprightBitmap: Bitmap, faceBoundingBox: Rect): Float? {
        val activeInterpreter = interpreter ?: return null

        // Add 20% context margin around ML Kit bounding box, matching UTKFace alignment proportions
        val padX = (faceBoundingBox.width() * 0.20f).toInt()
        val padY = (faceBoundingBox.height() * 0.20f).toInt()
        val left = (faceBoundingBox.left - padX).coerceIn(0, uprightBitmap.width - 1)
        val top = (faceBoundingBox.top - padY).coerceIn(0, uprightBitmap.height - 1)
        val right = (faceBoundingBox.right + padX).coerceIn(left + 1, uprightBitmap.width)
        val bottom = (faceBoundingBox.bottom + padY).coerceIn(top + 1, uprightBitmap.height)

        val cropWidth = right - left
        val cropHeight = bottom - top
        if (cropWidth < 24 || cropHeight < 24) return null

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
            activeInterpreter.run(inputBuffer, output)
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
        try {
            interpreter?.close()
        } catch (_: Exception) {
        } finally {
            interpreter = null
        }
    }
}
