package com.example

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.util.QrCodeGenerator
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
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
 * Exercises the same ML Kit QR decoder used by the CameraX scanner against
 * production QR bitmaps, including the 280px image used by physical card printing.
 *
 * The production print path deliberately omits a center logo to avoid obscuring
 * signed credential modules. This validates image decoding, not camera focus,
 * exposure, permissions, printed-card quality, or a physical-device scan.
 */
@RunWith(AndroidJUnit4::class)
class QrMlKitInstrumentedTest {

    private val payload =
        "LTC:V2:0123456789abcdef:TEST-CARD-000001:2026-01-01:2026-12-31:ZXhhbXBsZS1zaWduYXR1cmU"

    @Test
    fun mlKitDecodesProductionQrBitmapWithoutLogo() {
        assertProductionQrDecodes(size = 500)
    }

    @Test
    fun mlKitDecodesProductionQrBitmapAtPrintedCardResolution() {
        assertProductionQrDecodes(size = 280)
    }

    private fun assertProductionQrDecodes(size: Int) {
        val bitmap = QrCodeGenerator.generateQrBitmap(
            content = payload,
            size = size,
            addLtcLogo = false
        )
        assertNotNull("Production QR generator must return a bitmap", bitmap)

        val scanner = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build()
        )
        try {
            val completed = CountDownLatch(1)
            val decoded = AtomicReference<List<Barcode>?>(null)
            val failure = AtomicReference<Exception?>(null)

            scanner.process(InputImage.fromBitmap(bitmap!!, 0))
                .addOnSuccessListener { decoded.set(it) }
                .addOnFailureListener { failure.set(it) }
                .addOnCompleteListener { completed.countDown() }

            assertTrue(
                "ML Kit must finish decoding the generated $size px QR within 20 seconds",
                completed.await(20, TimeUnit.SECONDS)
            )
            failure.get()?.let { throw AssertionError("ML Kit QR decoding failed", it) }

            val qr = decoded.get().orEmpty().firstOrNull {
                it.format == Barcode.FORMAT_QR_CODE
            }
            assertNotNull("ML Kit must detect a QR barcode at $size px", qr)
            assertEquals("ML Kit must recover the exact signed-card payload", payload, qr?.rawValue)
        } finally {
            scanner.close()
            bitmap?.recycle()
        }
    }
}
