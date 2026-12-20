package io.nekohasekai.sagernet.ui

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.Result
import com.google.zxing.common.HybridBinarizer

/**
 * CameraX ImageAnalysis.Analyzer with dual-decode (normal + inverted).
 * Handles row stride padding. Based on BarcodeScanner approach.
 */
class DualDecodeAnalyzer(
    private val onResult: (Result) -> Unit
) : ImageAnalysis.Analyzer {

    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.TRY_HARDER to true,
                DecodeHintType.CHARACTER_SET to "UTF-8",
                DecodeHintType.POSSIBLE_FORMATS to listOf(
                    BarcodeFormat.QR_CODE,
                    BarcodeFormat.DATA_MATRIX,
                    BarcodeFormat.AZTEC,
                )
            )
        )
    }

    override fun analyze(imageProxy: ImageProxy) {
        try {
            val plane = imageProxy.planes[0]
            val width = imageProxy.width
            val height = imageProxy.height
            val rowStride = plane.rowStride

            val data = if (rowStride == width) {
                val buffer = plane.buffer
                buffer.rewind()
                ByteArray(buffer.remaining()).also { buffer.get(it) }
            } else {
                val buffer = plane.buffer
                buffer.rewind()
                val rowData = ByteArray(rowStride)
                val out = ByteArray(width * height)
                for (row in 0 until height) {
                    buffer.get(rowData, 0, minOf(rowStride, buffer.remaining()))
                    System.arraycopy(rowData, 0, out, row * width, width)
                }
                out
            }

            val source = PlanarYUVLuminanceSource(
                data, width, height, 0, 0, width, height, false
            )

            val result = tryDecode(source) ?: tryDecode(source.invert())
            if (result != null) {
                onResult(result)
            }
        } catch (_: Exception) {
        } finally {
            imageProxy.close()
        }
    }

    private fun tryDecode(source: LuminanceSource): Result? {
        return try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source)))
        } catch (_: Exception) {
            null
        } finally {
            reader.reset()
        }
    }
}
