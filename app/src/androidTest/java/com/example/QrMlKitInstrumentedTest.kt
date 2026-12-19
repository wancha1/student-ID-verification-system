package com.example

import android.graphics.Bitmap
import android.media.Image
import android.media.ImageReader
import android.media.ImageWriter
import android.graphics.ImageFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.camera.inputImageFromCameraFrame
import com.example.util.QrCodeGenerator
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Exercises the production QR generator and the same YUV_420_888 camera-frame
 * conversion used by QrBarcodeAnalyzer. This is a deterministic camera-frame
 * pipeline test, not a physical camera/focus/exposure test.
 */
@RunWith(AndroidJUnit4::class)
class QrMlKitInstrumentedTest {

    private val payload =
        "LTC:V2:0123456789abcdef:TEST-CARD-000001:2026-01-01:2026-12-31:ZXhhbXBsZS1zaWduYXR1cmU"

    @Test
    fun mlKitDecodesProductionQrBitmapWithoutLogo() {
        assertProductionQrBitmapDecodes(addLtcLogo = false)
    }

    @Test
    fun mlKitDecodesProductionQrBitmapWithCardLogo() {
        assertProductionQrBitmapDecodes(addLtcLogo = true)
    }

    @Test
    fun mlKitDecodesCameraYuvFramesAcrossSupportedRotations() {
        val bitmap = QrCodeGenerator.generateQrBitmap(
            content = payload,
            size = 500,
            addLtcLogo = false
        ) ?: throw AssertionError("Production QR generator returned no bitmap")

        val scanner = newQrScanner()
        val reader = ImageReader.newInstance(
            bitmap.width,
            bitmap.height,
            ImageFormat.YUV_420_888,
            2
        )
        val writer = ImageWriter.newInstance(reader.surface, 2)

        try {
            listOf(0, 90, 180, 270).forEach { rotation ->
                val cameraFrame = bitmapToYuvCameraFrame(bitmap, writer, reader)
                try {
                    val decoded = decode(
                        scanner,
                        inputImageFromCameraFrame(cameraFrame, rotation)
                    )
                    assertEquals(
                        "Camera YUV frame must decode the exact payload at rotation $rotation",
                        payload,
                        decoded
                    )
                } finally {
                    cameraFrame.close()
                }
            }
        } finally {
            writer.close()
            reader.close()
            scanner.close()
            bitmap.recycle()
        }
    }

    private fun assertProductionQrBitmapDecodes(addLtcLogo: Boolean) {
        val bitmap = QrCodeGenerator.generateQrBitmap(
            content = payload,
            size = 500,
            addLtcLogo = addLtcLogo
        ) ?: throw AssertionError("Production QR generator returned no bitmap")

        val scanner = newQrScanner()
        try {
            assertEquals(
                "ML Kit must recover the exact signed-card payload",
                payload,
                decode(scanner, InputImage.fromBitmap(bitmap, 0))
            )
        } finally {
            scanner.close()
            bitmap.recycle()
        }
    }

    private fun newQrScanner() = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
    )

    private fun decode(
        scanner: com.google.mlkit.vision.barcode.BarcodeScanner,
        image: InputImage
    ): String {
        val completed = CountDownLatch(1)
        val decoded = AtomicReference<String?>(null)
        val failure = AtomicReference<Exception?>(null)

        scanner.process(image)
            .addOnSuccessListener { barcodes ->
                decoded.set(
                    barcodes.firstOrNull { it.format == Barcode.FORMAT_QR_CODE }?.rawValue
                )
            }
            .addOnFailureListener { failure.set(it) }
            .addOnCompleteListener { completed.countDown() }

        assertTrue(
            "ML Kit must finish decoding within 20 seconds",
            completed.await(20, TimeUnit.SECONDS)
        )
        failure.get()?.let { throw AssertionError("ML Kit QR decoding failed", it) }
        return decoded.get()
            ?: throw AssertionError("ML Kit did not detect a QR code in the supplied image")
    }

    /**
     * Copies a generated QR bitmap into a real YUV_420_888 ImageWriter frame.
     * The resulting android.media.Image follows the same InputImage.fromMediaImage
     * route as frames delivered by CameraX.
     */
    private fun bitmapToYuvCameraFrame(
        bitmap: Bitmap,
        writer: ImageWriter,
        reader: ImageReader
    ): Image {
        val width = bitmap.width
        val height = bitmap.height
        require(width % 2 == 0 && height % 2 == 0) {
            "YUV_420_888 frame dimensions must be even"
        }

        val input = writer.dequeueInputImage()
        try {
            require(input.format == ImageFormat.YUV_420_888) {
                "Expected YUV_420_888 input, got ${input.format}"
            }
            val planes = input.planes
            val yPlane = planes[0]
            val uPlane = planes[1]
            val vPlane = planes[2]
            val yBuffer = yPlane.buffer
            val uBuffer = uPlane.buffer
            val vBuffer = vPlane.buffer

            for (row in 0 until height) {
                for (column in 0 until width) {
                    val color = bitmap.getPixel(column, row)
                    val red = android.graphics.Color.red(color)
                    val green = android.graphics.Color.green(color)
                    val blue = android.graphics.Color.blue(color)
                    val y = ((0.299 * red) + (0.587 * green) + (0.114 * blue))
                        .toInt().coerceIn(0, 255)
                    yBuffer.put(
                        row * yPlane.rowStride + column * yPlane.pixelStride,
                        y.toByte()
                    )
                }
            }

            for (row in 0 until height step 2) {
                for (column in 0 until width step 2) {
                    var red = 0
                    var green = 0
                    var blue = 0
                    repeat(4) { index ->
                        val color = bitmap.getPixel(
                            column + (index % 2),
                            row + (index / 2)
                        )
                        red += android.graphics.Color.red(color)
                        green += android.graphics.Color.green(color)
                        blue += android.graphics.Color.blue(color)
                    }
                    red /= 4
                    green /= 4
                    blue /= 4
                    val u = ((-0.169 * red) - (0.331 * green) + (0.5 * blue) + 128)
                        .toInt().coerceIn(0, 255)
                    val v = ((0.5 * red) - (0.419 * green) - (0.081 * blue) + 128)
                        .toInt().coerceIn(0, 255)
                    val chromaRow = row / 2
                    val chromaColumn = column / 2
                    uBuffer.put(
                        chromaRow * uPlane.rowStride + chromaColumn * uPlane.pixelStride,
                        u.toByte()
                    )
                    vBuffer.put(
                        chromaRow * vPlane.rowStride + chromaColumn * vPlane.pixelStride,
                        v.toByte()
                    )
                }
            }

            writer.queueInputImage(input)
        } catch (error: Throwable) {
            input.close()
            throw error
        }

        return reader.acquireNextImage()
            ?: throw AssertionError("ImageReader did not receive the queued camera frame")
    }
}
